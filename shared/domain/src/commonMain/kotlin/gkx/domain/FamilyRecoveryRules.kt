package gkx.domain

/**
 * 家族リカバリーの要求の状態(ADR-004 改訂 判断 4。ベクタ `family_recovery_state`)。
 * 状態は文字列のまま扱う(未知の値は「進行中でない」。列挙にして同期や表示を止めない)。時刻は Unix 秒で、サーバーの時計の値を引数で渡す。
 */
object RecoveryRequestState {
    const val WAITING = "waiting"
    const val READY = "ready"
    const val COLLECTED = "collected"
    const val CANCELLED = "cancelled"
    const val COMPLETED = "completed"
    const val EXPIRED = "expired"

    /** 承認から受け取れるまでの待機(48 時間)。 */
    const val WAIT_SECONDS = 172_800L

    /** 待機が明けてから失効するまで(7 日)。 */
    const val COLLECT_WINDOW_SECONDS = 604_800L

    /** 完了を取り消せる期間(30 日)。 */
    const val UNDO_WINDOW_SECONDS = 2_592_000L

    /**
     * 表示・判定に使う状態。終わった状態はそのまま、失効の時刻を過ぎていれば `expired`、`collected` はそのまま、
     * 待機が明けていれば `ready`、それ以外は保存された値(`waiting`。未知の値もそのまま返す)。
     */
    fun effective(stored: String, requestedAt: Long, now: Long): String = when {
        stored == CANCELLED || stored == COMPLETED || stored == EXPIRED -> stored
        stored != WAITING && stored != COLLECTED -> stored
        now >= requestedAt + WAIT_SECONDS + COLLECT_WINDOW_SECONDS -> EXPIRED
        stored == COLLECTED -> COLLECTED
        now >= requestedAt + WAIT_SECONDS -> READY
        else -> WAITING
    }

    /** 進行中(止められる・知らせる対象)か。引数は [effective] の結果。 */
    fun isInProgress(effective: String): Boolean = effective == WAITING || effective == READY || effective == COLLECTED

    /** 受け取り・完了ができるか。引数は [effective] の結果。 */
    fun isCollectable(effective: String): Boolean = effective == READY || effective == COLLECTED
}

/** [RecoveryRequestRule.apply] の操作。 */
enum class RecoveryRequestAction { VIEW, START, COLLECT, CANCEL, COMPLETE }

/**
 * 操作の結果。[error] は契約の `error.code`(通ったときは null)。[configRemoved] は、その操作で本人の設定が消えるか。
 * `START` の [nextState] は既存の要求の行き先(新しい要求は別に `waiting` で始まる)。
 */
data class RecoveryRequestOutcome(
    val effectiveState: String,
    val allowed: Boolean,
    val nextState: String,
    val configRemoved: Boolean,
    val error: String?,
)

/**
 * 要求への操作の規則(サーバーと同じ。ベクタ `family_recovery_state` の全件で照合する)。端末では模擬サーバーが使う。
 * `START` は「同じ本人の既存の要求がこの状態のとき、新しい要求を始められるか」。
 */
object RecoveryRequestRule {
    const val NOT_AVAILABLE = "recovery_not_available"
    const val CLOSED = "recovery_request_closed"
    const val EXISTS = "recovery_request_exists"
    const val BAD_SIGNATURE = "bad_signature"
    const val NOT_APPROVER = "not_approver"

    fun apply(stored: String, requestedAt: Long, now: Long, action: RecoveryRequestAction): RecoveryRequestOutcome {
        val eff = RecoveryRequestState.effective(stored, requestedAt, now)
        fun ok(next: String, removed: Boolean = false) = RecoveryRequestOutcome(eff, true, next, removed, null)
        fun no(error: String, next: String = stored, removed: Boolean = false) = RecoveryRequestOutcome(eff, false, next, removed, error)
        val collectable = RecoveryRequestState.isCollectable(eff)
        return when (action) {
            RecoveryRequestAction.VIEW -> ok(stored)
            RecoveryRequestAction.COLLECT -> if (collectable) ok(RecoveryRequestState.COLLECTED) else no(NOT_AVAILABLE)
            RecoveryRequestAction.COMPLETE -> if (collectable) ok(RecoveryRequestState.COMPLETED, removed = true) else no(BAD_SIGNATURE)
            RecoveryRequestAction.CANCEL -> when {
                RecoveryRequestState.isInProgress(eff) -> ok(RecoveryRequestState.CANCELLED, removed = stored == RecoveryRequestState.COLLECTED)
                eff == RecoveryRequestState.CANCELLED -> ok(RecoveryRequestState.CANCELLED)
                else -> no(CLOSED)
            }
            RecoveryRequestAction.START -> when {
                RecoveryRequestState.isInProgress(eff) -> no(EXISTS)
                // 断片が渡ったまま時間で失効した要求の片付けで設定が消える(設定が無いので、承認者ではなくなる)
                eff == RecoveryRequestState.EXPIRED && stored == RecoveryRequestState.COLLECTED ->
                    no(NOT_APPROVER, next = RecoveryRequestState.EXPIRED, removed = true)
                eff == RecoveryRequestState.EXPIRED -> ok(RecoveryRequestState.EXPIRED)
                else -> ok(stored)
            }
        }
    }
}

/** 受け取った材料を使わない理由(契約の語は [wire])。 */
enum class CollectAbortReason(val wire: String) {
    ROSTER_MISSING("roster_missing"),
    ROSTER_BAD_SIGNATURE("roster_bad_signature"),
    APPROVER_NOT_IN_ROSTER("approver_not_in_roster"),
    HANDOFF_SENDER_MISMATCH("handoff_sender_mismatch"),
    PERSONAL_PK_MISMATCH("personal_pk_mismatch"),
    ADMIN_SIGN_PK_MISMATCH("admin_sign_pk_mismatch"),
}

/**
 * `collect` で受け取った材料の確かめの順序(ADR-004 改訂 H-2。ベクタ `family_recovery_share` の `collect_verify`)。
 * サーバーは一時公開鍵を知っているので、自分で選んだ RS から 3 つの材料を作れる。名簿(管理者の署名)で確かめるまで完了しない。
 * 判定の順は 名簿が有る → 名簿の署名 → 承認者が名簿に `active` で載っている → 承認者の包みが名簿の公開鍵で開く →
 * 復元した個人秘密鍵の公開鍵が名簿の本人と一致 → (管理者なら)種から導いた管理者署名公開鍵が一致。
 */
object CollectVerification {
    /** 完了してよければ null。[adminSignPkMatches] は管理者の復旧のときだけ見る。 */
    fun firstFailure(
        rosterPresent: Boolean,
        rosterSignatureVerifies: Boolean,
        approverActiveInRoster: Boolean,
        handoffOpensWithRosterPk: Boolean,
        recoveredPkMatchesRoster: Boolean,
        isAdmin: Boolean,
        adminSignPkMatches: Boolean,
    ): CollectAbortReason? = when {
        !rosterPresent -> CollectAbortReason.ROSTER_MISSING
        !rosterSignatureVerifies -> CollectAbortReason.ROSTER_BAD_SIGNATURE
        !approverActiveInRoster -> CollectAbortReason.APPROVER_NOT_IN_ROSTER
        !handoffOpensWithRosterPk -> CollectAbortReason.HANDOFF_SENDER_MISMATCH
        !recoveredPkMatchesRoster -> CollectAbortReason.PERSONAL_PK_MISMATCH
        isAdmin && !adminSignPkMatches -> CollectAbortReason.ADMIN_SIGN_PK_MISMATCH
        else -> null
    }
}
