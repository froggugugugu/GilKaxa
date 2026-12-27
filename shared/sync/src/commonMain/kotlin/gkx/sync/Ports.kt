package gkx.sync

import gkx.domain.ItemVersion

/**
 * リクエスト署名の差し込み口(付録 B.1)。同期は crypto を直接使わない(依存方向)ので、
 * 実体(`SignedMessages.requestCanonical` で canonical を作り `Signer.sign`)は app 層が与える。
 * [sign] は 64 バイトの署名(Ed25519 detached)を返す。canonical の正は `protocol/vectors/request_signature.json`。
 */
interface RequestSigner {
    val deviceId: String
    fun sign(method: String, pathAndQuery: String, body: ByteArray, tsSeconds: Long, nonceB64: String, proto: Int): ByteArray
}

/** `X-GK-Nonce` の値(16 バイトの乱数の標準 Base64、24 文字)。暗号用乱数なので app 層が `SystemRandom` で作る。 */
fun interface NonceSource {
    fun newNonceB64(): String
}

/**
 * 復元の宣言の署名検証の差し込み口(付録 B.3a の 3)。同期は crypto に依存しないので、実体は app 層が与える
 * (`SignedMessages.restoreDeclaration` で署名対象を作り、固定済みの管理者署名公開鍵 `ak` で `Signer.verify`)。
 * 形式が不正な ID などで例外になる場合は false を返すこと(同期エンジンも例外を false として扱う)。
 */
fun interface RestoreDeclarationVerifier {
    fun verify(declaration: RestoreDeclaration): Boolean
}

/**
 * 復元の受け入れ判定に使う、端末が固定した値(付録 B.3a)。
 * @param serverId 導入時に固定した `server_id`(16 進 32 文字)。宣言の `server_id` と比べる。
 */
class RestoreGuard(val serverId: String, val verifier: RestoreDeclarationVerifier) {
    init {
        require(gkx.domain.isCanonicalRestoreId(serverId)) { "server_id は 16 進 32 文字(小文字)" }
    }
}

/** 再同期の段階(付録 B.3a「巻き戻しと送り直し」の 5。途中で止まっても次の同期で続きから行うために保存する)。 */
enum class ResyncPhase {
    /** 通常の同期。 */
    NONE,

    /** 宣言を受け入れて巻き戻した。サーバーの末尾までの pull が未完了。 */
    PULLING,

    /** pull は完了し、退避(復元前の版)が残っている。送り直しの計画(app 層、T74)が未完了。 */
    REPLAN,
}

/**
 * 復元の受け入れに関する端末の保存値(付録 B.3a「端末の受け入れ条件」)。
 * @param restoreId 受け入れ済みの `restore_id`。null なら未設定(この機能より前のビルド・導入直後)。
 * @param restoreHeadSeq 受け入れた宣言の `head_seq`(初期 0)。
 * @param declaredAtFloor 受け入れた宣言の `declared_at`(初期は導入時刻 − 86400)。未設定なら null。
 * @param declarationRecordedFor 宣言を検証して記録済みの `restore_id`(同じ系統で後から宣言を記録したかの判定)。
 */
data class RestoreSyncState(
    val restoreId: String?,
    val restoreHeadSeq: Long = 0,
    val declaredAtFloor: Long? = null,
    val declarationRecordedFor: String? = null,
    val phase: ResyncPhase = ResyncPhase.NONE,
)

/** [SyncStore.rewindForRestore] の入力(`RestoreDecision.Accept` + 受け入れた `restore_id`)。 */
data class RestoreRewind(
    val newRestoreId: String,
    val cutSeq: Long,
    val newCursor: Long,
    val newRestoreHeadSeq: Long,
    val newDeclaredAtFloor: Long,
)

/** [ResyncPlanner.replan] の結果。 */
sealed interface ReplanResult {
    /**
     * 退避が残るアイテムをすべて処理した(付録 B.3a の 3)。[resent] は自分の最新の退避を送り直しとして Outbox に入れた数、
     * [rebased] は未送信の変更をサーバーの最新版の上に作り直した数、[marked] は送らずに印を付けた数(アイテム単位)。
     */
    class Done(val resent: Int, val marked: Int, val rebased: Int) : ReplanResult

    /** ロック中で復号できない。段階は [ResyncPhase.REPLAN] のまま残し、解除後の同期で続きから行う。 */
    data object Locked : ReplanResult
}

/**
 * 送り直しの計画の差し込み口(付録 B.3a「巻き戻しと送り直し」の 3)。復号が要るので実体は app 層(`RestoreResyncPlanner`)。
 * 同期エンジンは、段階が [ResyncPhase.REPLAN] のとき pull の後・push の前に呼ぶ(計画で Outbox を整えてから送る)。
 * 同じ状態で二度呼ばれても同じ結果になること(処理済みの退避は飛ばす)。
 */
fun interface ResyncPlanner {
    fun replan(): ReplanResult
}

/** [PayloadRebaser.rebase] の結果。 */
sealed interface RebaseResult {
    /** 版 `newVersion` 用に暗号化し直した blob。[keyGeneration] は封じた鍵の世代(保管庫の今の世代。ADR-020)。 */
    class Rebased(val payload: ByteArray, val keyGeneration: Long = 1) : RebaseResult

    /** 今は作り直せない(ロック中で鍵が無い)。一時的: 変更はキューに残し、解除後の同期で送る(ARCH §6.3)。 */
    data object Locked : RebaseResult

    /** 作り直せない(保管庫の鍵が無い・自分の暗号文を開けない)。恒久的: 変更は「送れなかった変更」に回す。[reason] に平文を入れない。 */
    class Failed(val reason: String) : RebaseResult
}

/**
 * 409 で最新を取り込んだあと、未送信の変更を新しい版番号で作り直す差し込み口。
 * アイテムの AEAD の AD には版番号が入る(付録 A.3)ので、版が変わると暗号文を作り直す必要がある。
 * 同期は復号しないため、復号 → 再暗号化は app 層(ItemPayloadRebaser)が行う。例外は投げず [RebaseResult] で返す。
 */
fun interface PayloadRebaser {
    /** [change] の内容を版 [newVersion] 用に、保管庫の今の世代の鍵で暗号化し直す。 */
    fun rebase(change: PendingChange, newVersion: Long): RebaseResult
}

/** [ConflictCopier.copy] の結果。 */
sealed interface ConflictCopy {
    /**
     * 写しを作った。[itemId] は写しの新しいアイテム ID、[payloads] は渡された変更と同じ順の暗号文(写しの版 1, 2, … 用)、
     * [keyGeneration] は封じた鍵の世代。
     */
    class Copied(val itemId: String, val payloads: List<ByteArray>, val keyGeneration: Long) : ConflictCopy

    /** 自分の最後の編集の内容が、サーバーの最新版と同じ(衝突ではない。写しを作らず、自分の変更を外す)。 */
    data object SameAsLatest : ConflictCopy

    /** ロック中(鍵を借りられない)。変更はキューに残す。 */
    data object Locked : ConflictCopy
    class Failed(val reason: String) : ConflictCopy
}

/**
 * 衝突の両方保持(FR-024。ADR-008 改訂)の差し込み口。409 で、同じアイテムへの未送信の編集([chain]。送信順。PUT だけ)を
 * 「衝突の写し」(別のアイテム。暗号文の中に元のアイテムの ID を持つ)に作り替える。復号が要るので実体は app 層。例外は投げない。
 * [latest] はサーバーの最新版(削除でない)。
 */
fun interface ConflictCopier {
    fun copy(chain: List<PendingChange>, latest: gkx.domain.ItemVersion): ConflictCopy
}

/** [SyncStore.putItemVersion] の結果。 */
sealed interface PutVersionResult {
    data object Stored : PutVersionResult

    /** seq が衝突した。[existing] は「アイテム ID v版番号」(平文は入らない)。 */
    class SeqCollision(val existing: String) : PutVersionResult
}

enum class PendingKind { PUT, DELETE }

/** 同期エンジン自身が付ける「送れなかった変更」の理由(サーバーの応答のコードではないもの)。 */
object RejectReason {
    /**
     * 新規作成(土台 0)の変更が、サーバーの最新が削除のアイテムに当たった。削除の上に封じ直さずに退避した。
     * 利用者が再送を選んだら、app 層が削除の次の版として作り直してから送る(土台 0 のまま戻すと同じ理由で止まり続ける)。
     */
    const val DELETED_ON_SERVER = "deleted_on_server"

    /**
     * 削除が、別の端末の編集に当たった(FR-024)。相手の編集を黙って消さずに退避した。利用者が再送を選んだら、
     * app 層が最新版の次の版として削除を作り直してから送る。破棄すれば、アイテムは相手の編集のまま残る。
     */
    const val EDITED_ON_SERVER = "edited_on_server"

    /**
     * 自分が保管庫から外れた(ADR-020 D-7)。端末はその保管庫の鍵と暗号文を消し、未送信の変更はここに残す
     * (鍵を捨てたので再送はできない。利用者は破棄を選ぶ)。
     */
    const val REMOVED_FROM_VAULT = "removed_from_vault"
}

/** 未送信の変更(OutboxEntry の写し)。[payload] は暗号文(DELETE は空)。 */
class PendingChange(
    val id: Long,
    val kind: PendingKind,
    val vaultId: String,
    val itemId: String,
    val baseVersion: Long,
    val payload: ByteArray,
    val attempts: Long = 0,
    /** [payload] を封じた鍵の世代(ADR-020)。 */
    val keyGeneration: Long = 1,
    /** 内容を変えずに封じ直しただけの変更(鍵の作り直しの後の封じ直し)。 */
    val resealed: Boolean = false,
)

/** [ownerMember] は持ち主(持ち主なしは null)、[keyGeneration] は鍵の今の世代、[rotationPending] は作り直し待ち(ADR-020)。 */
class VaultInfo(
    val id: String,
    val kind: String,
    val metaBlob: ByteArray,
    val createdAt: Long,
    val ownerMember: String? = null,
    val keyGeneration: Long = 1,
    val rotationPending: Boolean = false,
)

/** [removed] が true なら、このメンバーが保管庫から外れた。 */
class MembershipInfo(val vaultId: String, val memberId: String, val role: String, val keyGeneration: Long, val removed: Boolean = false)

/** [wrappedBy] は包んだメンバー(送り主)。個人の保管庫の匿名の包みは null。 */
class KeyWrapInfo(val vaultId: String, val memberId: String, val keyGeneration: Long, val wrappedVk: ByteArray, val wrappedBy: String? = null)

/**
 * 名簿の署名検証の差し込み口(ADR-020 判断 3)。同期は crypto に依存しないので、実体は app 層が与える
 * (固定済みの `server_id` と管理者署名公開鍵で `Roster.verify`)。例外になる場合は false を返すこと。
 */
fun interface RosterVerifier {
    fun verify(roster: gkx.domain.Roster): Boolean
}

/**
 * 封じ直しの計画の差し込み口(ADR-020 判断 5)。復号が要るので実体は app 層。同期エンジンは pull の後・push の前に呼ぶ:
 * 保管庫の今の世代より古い鍵で封じられた最新版(削除でないもの)を、新しい世代の鍵で封じ直す変更として Outbox に積む。
 * ロック中・書き込めない保管庫では何もしない。同じ状態で二度呼ばれても二重に積まないこと。積んだ数を返す。
 */
fun interface ResealPlanner {
    fun planReseals(): Int
}
class MemberInfo(
    val id: String,
    val displayName: String,
    val role: String,
    val personalPk: String,
    val accountAuthPk: String,
    val approvalSig: String?,
    val status: String,
    val createdAt: Long,
)

/**
 * 同期が使うローカル保存の口(実体は app 層が `shared/storage` の `LocalDb` / `OutboxQueue` に繋ぐ)。
 * 暗号文のまま扱い、復号しない。単一ライター前提。
 */
interface SyncStore {
    fun cursor(): Long

    /** 送信順(古い順)の未送信の変更。恒久的に拒否された([markFailed])変更は含めない。 */
    fun pendingChanges(): List<PendingChange>
    fun ack(id: Long)

    /** 恒久的に拒否された変更として退避する(再送しない。利用者が再送か破棄を選ぶ)。[reason] に平文を入れない。 */
    fun markFailed(id: Long, reason: String)

    /** 恒久的に拒否されてキューに残っている変更の数。 */
    fun rejectedCount(): Int

    /** サーバーで確定済みの版(seq あり)だけを版の昇順で返す。未送信のローカル版は含めない。 */
    fun itemHistory(vaultId: String, itemId: String): List<ItemVersion>

    /**
     * サーバーから受け取った確定版を保存する。同じ版番号の未送信ローカル版があれば置き換える。
     * その seq を別の (アイテム, 版) がすでに使っていたら保存せず [PutVersionResult.SeqCollision] を返す(巻き戻し・すり替えの疑い)。
     */
    fun putItemVersion(vaultId: String, itemId: String, version: ItemVersion): PutVersionResult

    /** 送信が通った版の seq を確定する。 */
    fun confirmLocalVersion(vaultId: String, itemId: String, version: Long, seq: Long, createdAt: Long)

    /**
     * 未送信の変更の土台と中身を作り直す(409 の再投稿)。実装は Outbox の `base_version` / payload と、
     * 対応する未送信ローカル版の版番号([newBaseVersion] + 1)を同時に更新する。
     * 版番号が変わる場合は、旧版番号の未送信ローカル版を残さない(孤児が最新として見え続けないように)。
     * [keyGeneration] は [newPayload] を封じた鍵の世代。
     */
    fun rebasePending(id: Long, newBaseVersion: Long, newPayload: ByteArray, keyGeneration: Long)

    /**
     * 未送信の変更 [id] を、衝突の写し [newItemId] への変更(土台 [newBaseVersion]。PUT)に付け替える(FR-024)。
     * 元のアイテムの未送信のローカル版は見えなくなり、写しのローカル版(版 = 土台 + 1)ができる。送信順は写しの中で保つ。
     * 付け替えた変更を返す(id は変わってよい)。扱えない保存先は null(既定)。
     */
    fun moveToConflictCopy(id: Long, newItemId: String, newBaseVersion: Long, newPayload: ByteArray, keyGeneration: Long): PendingChange? = null

    fun putVault(v: VaultInfo)

    /**
     * メンバーシップを保存する。[MembershipInfo.removed] なら消す。外れたのが自分なら、その保管庫の鍵の包み・暗号文も消し、
     * 未送信の変更は [RejectReason.REMOVED_FROM_VAULT] で「送れなかった変更」に回す(ADR-020 D-7)。
     */
    fun putMembership(m: MembershipInfo)
    fun putKeyWrap(w: KeyWrapInfo)
    fun putMembers(members: List<MemberInfo>)
    fun setCursor(cursor: Long, syncedAtMillis: Long)

    // --- サーバー復元後の再同期(付録 B.3a) ---

    fun restoreState(): RestoreSyncState

    /**
     * 系統の保存値を書く(巻き戻しは伴わない。段階は変えない)。未設定の端末がサーバーの値を採用するとき、
     * 同じ系統で宣言を後から記録するとき(下限と `restore_head_seq` の引き上げ)、導入・復旧の直後(app 層)に使う。
     */
    fun setRestoreLineage(restoreId: String, restoreHeadSeq: Long, declaredAtFloor: Long, declarationRecordedFor: String?)

    /**
     * 宣言を受け入れて巻き戻す。**1 トランザクション**で: `seq > cutSeq` のローカル確定版を「復元前の版」へ退避し
     * (確定版の一覧からは外す。未送信の版と Outbox は残す)、カーソルを `newCursor` に、`restore_id` /
     * `restore_head_seq` / `declared_at_floor` を更新して宣言を記録済みにし、段階を [ResyncPhase.PULLING] にする。
     * 同じ受け入れを二度行っても二重に退避しない。退避した件数を返す。
     */
    fun rewindForRestore(r: RestoreRewind): Int

    /** 受信して保存した確定版が、退避した版と同じ版番号・同じ暗号文なら退避を取り消す。取り消したら true。 */
    fun reclaimOrphan(vaultId: String, itemId: String, version: ItemVersion): Boolean

    /** 残っている退避(復元前の版)の数。 */
    fun orphanCount(): Int

    fun setResyncPhase(phase: ResyncPhase)

    /** 1 ページの適用などをまとめる。 */
    fun <T> transaction(body: () -> T): T

    // --- 共有の保管庫と鍵の世代(ADR-020)。既定の実装は「共有を扱わない保存先」(テストの最小の実装用) ---

    /** 保管庫の鍵の今の世代(端末が受け入れた値)。保管庫を知らなければ 0。 */
    fun vaultKeyGeneration(vaultId: String): Long = 0

    /** カーソルを作った規約バージョン。 */
    fun syncProto(): Int = CLIENT_PROTO

    /** 規約バージョンを上げた端末が 1 度だけ最初から取り直す: カーソルを 0 に戻して [proto] を記録する。 */
    fun resetForProto(proto: Int) {}

    /** 受け入れ済みの名簿の版(無ければ 0)と署名。 */
    fun rosterVersion(): Long = 0
    fun rosterSignature(): ByteArray? = null

    /** 検証できた名簿で保存値を置き換える。 */
    fun putRoster(roster: gkx.domain.Roster) {}

    /** 途中から入って、現行の版の取り直し(`GET .../items`)がまだ済んでいない保管庫。 */
    fun vaultsNeedingBackfill(): List<String> = emptyList()
    fun markBackfilled(vaultId: String) {}
}
