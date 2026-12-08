package gkx.app.admin

import gkx.crypto.SignedMessages
import gkx.crypto.Signer
import gkx.domain.MemberRole
import gkx.platform.Clock
import gkx.sync.ApiError
import gkx.sync.ApiResult
import gkx.sync.RestoreDeclaration
import gkx.sync.SyncEngine
import gkx.sync.SyncReport
import gkx.sync.SyncStore

/** 宣言の画面に出す確認項目の種類(付録 B.3a「復元点より後の管理操作」。M1 は自動で再実行しない)。 */
enum class RestoreCheckKind {
    /** バックアップより後に無効化した端末が有効に戻っている。無効化し直す。 */
    REVOKED_DEVICES,

    /** バックアップより後のマスターパスワードの変更が戻っている。本人が変更し直す。 */
    PASSWORD_CHANGES,

    /** バックアップより後の復旧コードの作り直しが戻っている(古いキットの復旧コードが有効)。本人が作り直す。 */
    RECOVERY_CODE_CHANGES,

    /** 復元点より後に参加したメンバーはサーバーに居ない。招待からやり直す。 */
    MEMBERS_JOINED_AFTER,

    /** 復元点より後に登録した端末は `401 unknown_device` になる。新端末登録をやり直す。 */
    DEVICES_ENROLLED_AFTER,
}

/** 確認項目の 1 件。[title] / [detail] は表示用の文言(秘密を含まない)。 */
class RestoreCheckItem(val kind: RestoreCheckKind, val title: String, val detail: String)

/**
 * 失われる範囲(付録 B.3a「画面には、失われる範囲(自分のカーソルと head_seq の差)」)。
 * @param sameLineage この端末が居た系統のバックアップか(`base_restore_id` が自分の `restore_id` と同じ)。
 *   false なら別の系統に戻された(全部を取り直す)。端末の保存値が未設定なら null。
 */
class RestoreLoss(val localCursor: Long, val headSeq: Long, val sameLineage: Boolean?) {
    /** 復元点より後にこの端末が見ていたサーバーの変更の数(seq の差)。同じ系統のときだけ分かる。 */
    val changesAfterRestorePoint: Long? get() = if (sameLineage == true) maxOf(0L, localCursor - headSeq) else null
}

/**
 * 宣言の下書き(管理者の確認用)。[confirmCode] を `gilkaxad restore` の出力と見比べてもらう(4 文字 × 4、ハイフン区切り)。
 * [checklist] を見せてから [RestoreAdmin.declare] を呼ぶ。[devices] / [members] は「無効化のやり直し」の確認に使う現在の一覧。
 */
class RestoreDeclarationDraft(
    val serverId: String,
    val restoreEpoch: Long,
    val restoreId: String,
    val baseRestoreId: String,
    val headSeq: Long,
    val restoredAt: Long?,
    /** 現在の `restore_id` の宣言がすでに登録済み(登録し直すと置き換える)。 */
    val alreadyDeclared: Boolean,
    val confirmCode: String,
    val loss: RestoreLoss,
    val checklist: List<RestoreCheckItem>,
    val devices: List<AdminDevice>,
    val members: List<AdminMember>,
) {
    override fun toString(): String = "RestoreDeclarationDraft(restoreEpoch=$restoreEpoch, restoreId=$restoreId, headSeq=$headSeq, code=$confirmCode)"
}

/** 宣言の登録の結果。[sync] は登録直後の自分の端末の同期(受け入れて巻き戻す)の結果。同期を渡していなければ null。 */
class RestoreDeclared(val declaration: RestoreDeclaration, val sync: SyncReport?)

/**
 * 管理者の「復元の宣言」(付録 B.3a)。管理者のみ: クライアント側で [selfRole] を見て、サーバーも 403 `not_admin` を返す(両方で守る)。
 *
 * 手順: [prepare] で `GET /v1/admin/status` の `restore` から確認コードを計算して表示 → 管理者が `gilkaxad restore` の出力と
 * 見比べて一致を確かめる(確認項目も読む)→ [declare] に確かめた確認コードを渡す → 署名の直前に状態を取り直し、
 * 確認コードが一致したときだけ管理者署名鍵で署名して `POST /v1/admin/restore-declaration` → 自分の端末も同期して受け入れる。
 * `declared_at = max(端末の時計, 受け入れ済みの宣言時刻 + 1)`。
 *
 * @param adminSignSeed 管理者署名鍵の種(32 バイト)。呼び出し側の所有で、ここではゼロ化しない。無ければ宣言できない。
 * @param pinnedServerId 端末が固定した `server_id`。管理画面の値と違えば宣言しない。
 * @param store 自分の端末の同期の保存値(カーソル・受け入れ済みの宣言時刻)。
 * @param engine 自分の端末の同期。渡せば登録の直後に 1 回同期して受け入れる。
 */
class RestoreAdmin(
    private val api: AdminApi,
    private val selfRole: MemberRole,
    private val adminSignSeed: ByteArray?,
    private val pinnedServerId: String,
    private val store: SyncStore,
    private val clock: Clock,
    private val engine: SyncEngine? = null,
) {
    /** 確認コードと確認項目を用意する。復元していないサーバーは [AdminError.NotRestored]。 */
    suspend fun prepare(): AdminResult<RestoreDeclarationDraft> {
        guard()?.let { return it }
        if (adminSignSeed == null) return adminErr(AdminError.AdminKeyUnavailable)
        val st = when (val r = api.status()) {
            is ApiResult.Ok -> r.value
            is ApiResult.Failure -> return adminErr(r.error.toAdmin())
        }
        return draftFrom(st)
    }

    /**
     * 宣言に署名して登録する。[confirmedCode] は管理者がサーバーの出力と見比べて一致を確かめた確認コード
     * (大文字小文字・ハイフン・空白の違い、Crockford Base32 の読み替え O→0 / I・L→1 は無視する)。
     * [checklistAcknowledged] は確認項目を読んだこと(false なら署名しない)。
     * 確認コードが違えば [AdminError.ConfirmCodeMismatch]、下書きの後にサーバーの値が変わっていれば [AdminError.RestoreMismatch]
     * (どちらも署名しない)。
     */
    suspend fun declare(draft: RestoreDeclarationDraft, confirmedCode: String, checklistAcknowledged: Boolean): AdminResult<RestoreDeclared> {
        guard()?.let { return it }
        val seed = adminSignSeed ?: return adminErr(AdminError.AdminKeyUnavailable)
        if (!checklistAcknowledged) return adminErr(AdminError.InvalidInput("checklist"))
        if (normalize(confirmedCode) != normalize(draft.confirmCode)) return adminErr(AdminError.ConfirmCodeMismatch)
        // 署名の直前に取り直す(確認コードを見比べた後に DB が差し替えられていないか)
        val fresh = when (val r = api.status()) {
            is ApiResult.Ok -> r.value
            is ApiResult.Failure -> return adminErr(r.error.toAdmin())
        }
        val now = when (val d = draftFrom(fresh)) {
            is AdminResult.Err -> return d
            is AdminResult.Ok -> d.value
        }
        if (now.restoreId != draft.restoreId || now.baseRestoreId != draft.baseRestoreId || now.headSeq != draft.headSeq ||
            now.confirmCode != draft.confirmCode
        ) {
            return adminErr(AdminError.RestoreMismatch)
        }
        val floor = store.restoreState().declaredAtFloor ?: 0L
        val declaredAt = maxOf(clock.nowEpochMillis() / 1000, floor + 1)
        val sig = Signer.signWithSeed(
            SignedMessages.restoreDeclaration(now.serverId, now.restoreId, now.baseRestoreId, now.headSeq, declaredAt),
            seed,
        )
        val saved = when (val r = api.postRestoreDeclaration(now.serverId, now.restoreId, now.baseRestoreId, now.headSeq, declaredAt, sig)) {
            is ApiResult.Ok -> r.value
            is ApiResult.Failure -> return adminErr(
                when (val e = r.error) {
                    is ApiError.BadRequest -> when (e.code) {
                        "restore_mismatch" -> AdminError.RestoreMismatch
                        "not_restored" -> AdminError.NotRestored
                        else -> e.toAdmin()
                    }
                    else -> e.toAdmin()
                },
            )
        }
        if (saved.restoreId != now.restoreId || saved.headSeq != now.headSeq || saved.declaredAt != declaredAt || !saved.sig.contentEquals(sig)) {
            return adminErr(AdminError.Api(ApiError.MalformedResponse("宣言の応答が送信値と一致しない")))
        }
        return AdminResult.Ok(RestoreDeclared(saved, engine?.syncOnce()))
    }

    private fun draftFrom(st: AdminStatusInfo): AdminResult<RestoreDeclarationDraft> {
        if (st.serverId != pinnedServerId) return adminErr(AdminError.ServerIdMismatch)
        val r = st.restore ?: return adminErr(AdminError.Api(ApiError.MalformedResponse("admin status に restore が無い")))
        if (r.restoreEpoch == 0L) return adminErr(AdminError.NotRestored)
        val base = r.baseRestoreId
        val head = r.headSeq
        if (base == null || head == null) return adminErr(AdminError.Api(ApiError.MalformedResponse("restore の base_restore_id / head_seq が無い")))
        val code = try {
            SignedMessages.restoreConfirmCode(st.serverId, r.restoreId, base, head)
        } catch (e: IllegalArgumentException) {
            return adminErr(AdminError.Api(ApiError.MalformedResponse("restore の値が正規形でない")))
        }
        val local = store.restoreState().restoreId
        val loss = RestoreLoss(store.cursor(), head, local?.let { it == base })
        return AdminResult.Ok(
            RestoreDeclarationDraft(
                st.serverId, r.restoreEpoch, r.restoreId, base, head, r.restoredAt, r.declared, code, loss,
                RestoreChecklist.items(), st.devices, st.members,
            ),
        )
    }

    private fun guard(): AdminResult.Err? = if (selfRole == MemberRole.ADMIN) null else adminErr(AdminError.NotAdmin)

    internal companion object {
        /** 比較用の正規化(大文字・区切りと空白を除く・Crockford Base32 の読み替え)。 */
        fun normalize(code: String): String = buildString {
            for (ch in code.uppercase()) {
                when (ch) {
                    '-', ' ', '\t', '\n', '\r' -> Unit
                    'O' -> append('0')
                    'I', 'L' -> append('1')
                    else -> append(ch)
                }
            }
        }
    }
}

/** 宣言の画面の確認項目(人間の決定: M1 は手動でやり直す。ARCH 付録 B.3a / 付録 D T-18)。 */
object RestoreChecklist {
    fun items(): List<RestoreCheckItem> = listOf(
        RestoreCheckItem(
            RestoreCheckKind.REVOKED_DEVICES,
            "無効化した端末",
            "バックアップより後に無効化した端末は、復元で有効に戻っています。「家族と端末」を確認し、無効化し直してください。",
        ),
        RestoreCheckItem(
            RestoreCheckKind.PASSWORD_CHANGES,
            "マスターパスワードの変更",
            "バックアップより後に変更したマスターパスワードは、サーバー上は古いものに戻っています。登録済みの端末はそのまま使えますが、" +
                "新しい端末の登録には古いパスワードが要ります。変更した本人に、もう一度変更するよう伝えてください。",
        ),
        RestoreCheckItem(
            RestoreCheckKind.RECOVERY_CODE_CHANGES,
            "復旧コードの作り直し",
            "バックアップより後に作り直した復旧コードは無効になり、古いリカバリーキットの復旧コードが有効に戻っています。" +
                "作り直した本人に、もう一度作り直してキットを保存し直すよう伝えてください。",
        ),
        RestoreCheckItem(
            RestoreCheckKind.MEMBERS_JOINED_AFTER,
            "復元点より後に参加したメンバー",
            "バックアップより後に参加したメンバーはサーバーに居ません。招待からやり直してください" +
                "(新しいメンバーになるため、その端末の中の内容は自動では引き継がれません)。",
        ),
        RestoreCheckItem(
            RestoreCheckKind.DEVICES_ENROLLED_AFTER,
            "復元点より後に登録した端末",
            "バックアップより後に登録した端末はサーバーが知らない端末になります。同じメンバーの端末なら、新端末の登録をやり直してください" +
                "(アプリは消さないでください)。",
        ),
    )
}
