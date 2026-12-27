package gkx.domain

/** 受け入れ判定の入力のうち、端末の保存値(ARCH 付録 B.3a「端末の受け入れ条件」)。 */
data class RestoreLocalState(
    /** 導入時に固定した `server_id`(16 進 32 文字)。 */
    val serverId: String,
    /** 端末が受け入れ済みの `restore_id`。 */
    val restoreId: String,
    /** 受け入れた宣言の `head_seq`(初期 0)。 */
    val restoreHeadSeq: Long,
    /** 受け入れた宣言の `declared_at`(初期は導入時刻 - 86400)。 */
    val declaredAtFloor: Long,
    /** 同期のカーソル(最後に適用した seq)。 */
    val cursor: Long,
)

/** サーバーが hello / sync で提示した値。 */
data class RestoreServerState(val restoreId: String, val headSeq: Long)

/**
 * サーバーが返した復元の宣言と、呼び出し側が固定済みの管理者署名公開鍵で行った署名検証の結果。
 * 署名検証は crypto 側(`SignedMessages.restoreDeclaration` + `Signer.verify`)で行い、結果だけをここに渡す(この判定は純粋関数)。
 */
data class RestoreDeclarationInput(
    val serverId: String,
    val restoreId: String,
    val baseRestoreId: String,
    val headSeq: Long,
    val declaredAt: Long,
    val signatureValid: Boolean,
)

/** 拒否(`RollbackSuspected`)の理由。[wire] はベクタ `restore_acceptance.json` の `reason`。 */
enum class RestoreRejectReason(val wire: String) {
    HEAD_SEQ_REGRESS("head_seq_regress"),
    SERVER_ID_MISMATCH("server_id_mismatch"),
    RESTORE_ID_MISMATCH("restore_id_mismatch"),
    BAD_SIGNATURE("bad_signature"),
    DECLARATION_REPLAYED("declaration_replayed"),
    DECLARED_AT_IN_FUTURE("declared_at_in_future"),
    OLDER_THAN_DECLARED("older_than_declared"),
}

sealed interface RestoreDecision {
    /** `restore_id` が同じで逆行なし。通常の同期。 */
    data object Proceed : RestoreDecision

    /** `restore_id` が違い宣言が無い(`RestorePending`。pull も push もしない)。 */
    data object Pending : RestoreDecision {
        const val REASON = "declaration_missing"
    }

    /** 同期しない(`RollbackSuspected`)。理由は区別して表示する。 */
    data class Reject(val reason: RestoreRejectReason) : RestoreDecision

    /**
     * 受け入れて巻き戻す。[cutSeq] は `base_restore_id` が自分の `restore_id` と同じなら宣言の `head_seq`、違えば 0。
     * 呼び出し側は 1 トランザクションで `cursor = newCursor`、`seq > cutSeq` の確定版を退避し、保存値を更新する。
     */
    data class Accept(
        val cutSeq: Long,
        val newCursor: Long,
        val newRestoreHeadSeq: Long,
        val newDeclaredAtFloor: Long,
    ) : RestoreDecision
}

/**
 * サーバー復元の宣言に対する端末の受け入れ判定(付録 B.3a。正は `protocol/vectors/restore_acceptance.json`)。
 * 純粋関数: 同じ入力なら同じ結果。時計は [now](Unix 秒)で受け取る。検査の順序:
 * 0 同じ `restore_id`(逆行の検査)→ 1 宣言なし(Pending)→ 2 `server_id` / `restore_id` の不一致 → 3 署名 →
 * 4 `declared_at <= declared_at_floor` → 5 `declared_at > now + 86400` → 6 サーバーの `head_seq < 宣言の head_seq` → 7 受け入れ。
 */
object RestoreAcceptance {
    /** 時計のずれの許容(1 日)。 */
    const val CLOCK_SKEW_SECONDS = 86_400L

    fun decide(local: RestoreLocalState, server: RestoreServerState, declaration: RestoreDeclarationInput?, now: Long): RestoreDecision {
        // 0: 同じ系統。宣言が添えられていても巻き戻さない
        if (server.restoreId == local.restoreId) {
            return if (server.headSeq >= maxOf(local.cursor, local.restoreHeadSeq)) RestoreDecision.Proceed
            else RestoreDecision.Reject(RestoreRejectReason.HEAD_SEQ_REGRESS)
        }
        // 1
        if (declaration == null) return RestoreDecision.Pending
        // 2
        if (declaration.serverId != local.serverId) return reject(RestoreRejectReason.SERVER_ID_MISMATCH)
        if (declaration.restoreId != server.restoreId) return reject(RestoreRejectReason.RESTORE_ID_MISMATCH)
        // 3
        if (!declaration.signatureValid) return reject(RestoreRejectReason.BAD_SIGNATURE)
        // 4
        if (declaration.declaredAt <= local.declaredAtFloor) return reject(RestoreRejectReason.DECLARATION_REPLAYED)
        // 5(オーバーフローを避けて引き算で比べる)
        if (declaration.declaredAt - CLOCK_SKEW_SECONDS > now) return reject(RestoreRejectReason.DECLARED_AT_IN_FUTURE)
        // 6
        if (server.headSeq < declaration.headSeq) return reject(RestoreRejectReason.OLDER_THAN_DECLARED)
        // 7
        val cut = if (declaration.baseRestoreId == local.restoreId) declaration.headSeq else 0L
        return RestoreDecision.Accept(
            cutSeq = cut,
            newCursor = minOf(local.cursor, cut),
            newRestoreHeadSeq = declaration.headSeq,
            newDeclaredAtFloor = declaration.declaredAt,
        )
    }

    private fun reject(r: RestoreRejectReason): RestoreDecision = RestoreDecision.Reject(r)
}
