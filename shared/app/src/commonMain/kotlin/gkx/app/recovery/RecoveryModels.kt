package gkx.app.recovery

import gkx.app.common.Percent
import gkx.app.common.b64
import gkx.app.common.unb64
import gkx.app.onboarding.OnboardingError
import gkx.app.onboarding.parseQuery
import gkx.domain.CollectAbortReason
import gkx.domain.RecoveryRequestState
import gkx.domain.isCanonicalUuid
import gkx.sync.ApiError

/** 家族リカバリーの失敗の種別。画面はこれで文言を選ぶ。 */
sealed interface RecoveryError {
    /** ロック中(自動ロックを含む)。解錠し直す。 */
    data object Locked : RecoveryError

    /** 端末鍵の保管先(Keychain)が使えない。復旧は完了していない(始めた復旧は残る)。 */
    data object DeviceKeyUnavailable : RecoveryError

    /** 名簿がまだ無い・検証できない(管理者の端末が名簿を登録するまで、設定も承認もできない)。 */
    data object RosterUnavailable : RecoveryError

    /** 選んだ人が名簿で `active` でない・名簿に居ない・自分自身。 */
    data object ApproverNotActive : RecoveryError

    /** マスターパスワードか SK が違う(どちらが違うかは区別しない)。 */
    data object WrongCredentials : RecoveryError

    /** SK の表記が不正、または端末に SK が置かれていない(入力してもらう)。 */
    data object InvalidSecretKey : RecoveryError
    data object EmptyPassword : RecoveryError
    data class InvalidInput(val field: String) : RecoveryError

    /** QR が読めない(接続 QR・復旧の QR の形でない)。 */
    data object InvalidQr : RecoveryError

    /** その人の承認者ではない(設定が無い・設定し直された・自分が承認者でない)。 */
    data object NotApprover : RecoveryError

    /**
     * 自分宛ての断片を使えない(送り主が名簿の本人でない・別の本人や別の版の包み・改ざん)。承認しない。
     * 本人が設定し直せば直る。
     */
    data object ShareUnusable : RecoveryError

    /** 復旧の QR の一時公開鍵が使えない値。QR を出し直してもらう。 */
    data object BadEphemeralKey : RecoveryError

    /** 同じ本人への要求がすでに進行中。 */
    data object RequestExists : RecoveryError

    /** 要求はすでに完了・失効している(止められない)。 */
    data object RequestClosed : RecoveryError

    /** 要求が無い・止める権限が無い(区別されない)。 */
    data object RequestNotFound : RecoveryError

    /** 始めた復旧がこの端末に無い(まだ QR を出していない・やめた)。 */
    data object NoPendingRecovery : RecoveryError

    /**
     * まだ受け取れない。サーバーは理由を区別しない(48 時間の待機中・承認者がまだ承認していない・止められた・失効した)。
     * 画面は「待機中か、止められた可能性があります」と出す。
     */
    data object NotAvailableYet : RecoveryError

    /**
     * 受け取った材料が名簿と合わない(ADR-004 改訂 H-2)。サーバーが材料をすり替えた疑いがある。完了せず、復元した鍵は捨てた。
     * 利用者には管理者に知らせるよう案内する。
     */
    data class MaterialRejected(val reason: CollectAbortReason) : RecoveryError

    /** 断片は名簿と合ったが、封筒が開かない・断片の文脈が自分の要求と違う(別の設定の断片。設定し直しの後など)。 */
    data object MaterialUnreadable : RecoveryError

    /** 完了が受け付けられなかった(サーバーは理由を区別しない: 止められた・失効した・署名が合わない)。 */
    data object CompletionRejected : RecoveryError

    /**
     * 完了の応答を失い、完了できたか確かめられていない。新しい鍵は保持している。通信が戻ったら完了の確認をやり直す
     * (アプリを終了すると保持した鍵は消える)。
     */
    data object CompletionUnconfirmed : RecoveryError

    /** 取り消せる完了が無い(無い・30 日を過ぎた・この端末が復旧の時か後に登録された。サーバーは区別しない)。 */
    data object UndoNotAvailable : RecoveryError

    /** メンバーが無効(家族から削除された)。 */
    data object MemberDisabled : RecoveryError

    /** この端末は無効化されていて、見張れる要求も無い。 */
    data object DeviceRevoked : RecoveryError

    /** この端末は未導入(見張る相手が無い)。 */
    data object NotEnrolled : RecoveryError

    /** 設定が別の端末で変わった(版の競合)。読み直してからやり直す。 */
    data object OutOfDate : RecoveryError

    /** 試行の回数の制限。 */
    data class RateLimited(val retryAfterSeconds: Long?) : RecoveryError

    /** サーバーが返した `kdf_params` が方針の範囲の外(鍵の導出はしていない)。 */
    data object KdfParamsOutOfRange : RecoveryError

    /** 接続・規約・指紋など、導入と共通の失敗。 */
    data class Connection(val error: OnboardingError) : RecoveryError
    data class Api(val error: ApiError) : RecoveryError
}

sealed interface RecoveryResult<out T> {
    data class Ok<T>(val value: T) : RecoveryResult<T>
    data class Err(val error: RecoveryError) : RecoveryResult<Nothing>
}

internal fun recoveryErr(e: RecoveryError): RecoveryResult.Err = RecoveryResult.Err(e)

/** どの口にも共通の API の失敗の写し。個別の意味を持つ 403 / 404 / 409 は呼び出し側で先に処理する。 */
internal fun ApiError.toRecovery(): RecoveryError = when {
    this is ApiError.Unauthorized && code == "device_revoked" -> RecoveryError.DeviceRevoked
    this is ApiError.Forbidden && code == "member_disabled" -> RecoveryError.MemberDisabled
    this is ApiError.Forbidden && code == "current_auth_invalid" -> RecoveryError.WrongCredentials
    this is ApiError.Forbidden && code == "not_approver" -> RecoveryError.NotApprover
    this is ApiError.RateLimited -> RecoveryError.RateLimited(retryAfterSeconds)
    else -> RecoveryError.Api(this)
}

// ---- 画面向けの写し ----

/** 承認者に選べる人。[isServerAdmin] の人を選ぶときは [FamilyRecoveryOverview.ADMIN_WARNING] の注意を出す(禁止はしない)。 */
class ApproverCandidate(val memberId: String, val displayName: String, val isServerAdmin: Boolean)

/** 自分を承認者に選んでいる人。 */
class ApproverFor(val memberId: String, val displayName: String?, val configuredAt: Long)

/**
 * 家族リカバリーの設定の画面の内容。[configured] が false なら未設定。
 * [approverIsServerAdmin] が true なら、設定済みの承認者がサーバーの管理者(注意を出し続ける)。
 * [canConfigure] が false なら、名簿がまだ無いので設定できない。
 */
class FamilyRecoveryOverview(
    val configured: Boolean,
    val approverMemberId: String?,
    val approverDisplayName: String?,
    val approverIsServerAdmin: Boolean,
    /** 承認者が名簿で `active` でなくなった(家族から削除された)。設定し直すよう案内する。 */
    val approverInactive: Boolean,
    val configuredAt: Long?,
    val canConfigure: Boolean,
    val candidates: List<ApproverCandidate>,
    val approverFor: List<ApproverFor>,
) {
    companion object {
        /** 管理者を承認者に選ぶときの注意の種類(文言は画面が持つ。「サーバーを管理している人とは別の人を選んでください」)。 */
        const val ADMIN_WARNING: String = "approver_is_server_admin"
    }
}

/** 要求の表示の段階。 */
enum class RecoveryStage {
    /** 48 時間の待機中。 */
    WAITING,

    /** 待機が明けた(新しい端末が受け取れる)。 */
    READY,

    /** 新しい端末が断片を受け取った(完了の直前)。 */
    COLLECTED,

    /** 止められた。 */
    CANCELLED,

    /** 完了した。 */
    COMPLETED,

    /** 失効した。 */
    EXPIRED,

    /** 知らない状態(新しいサーバー)。進行中として扱わない。 */
    UNKNOWN,
    ;

    val inProgress: Boolean get() = this == WAITING || this == READY || this == COLLECTED

    companion object {
        fun of(effectiveState: String): RecoveryStage = when (effectiveState) {
            RecoveryRequestState.WAITING -> WAITING
            RecoveryRequestState.READY -> READY
            RecoveryRequestState.COLLECTED -> COLLECTED
            RecoveryRequestState.CANCELLED -> CANCELLED
            RecoveryRequestState.COMPLETED -> COMPLETED
            RecoveryRequestState.EXPIRED -> EXPIRED
            else -> UNKNOWN
        }
    }
}

/**
 * 要求 1 件の表示用の写し。時刻は Unix 秒(サーバーの時計)。[secondsUntilAvailable] は読んだ時点の残り(0 なら受け取れる)。
 * 時間が経った後の残りは [remainingSeconds] に経過秒数を渡して得る(端末の時計の絶対値は使わない)。
 * [canCancel] は、この端末から止められるか(進行中で、自分が本人・承認者・管理者のどれか)。
 * [configLost] は、断片が渡った後に完了せず終わった(本人の設定は消えている。設定し直すよう案内する)。
 */
class RecoveryRequestView(
    val requestId: String,
    val memberId: String,
    val memberDisplayName: String?,
    val approverMemberId: String,
    val approverDisplayName: String?,
    val stage: RecoveryStage,
    val requestedAt: Long,
    val availableAt: Long,
    val expiresAt: Long,
    val secondsUntilAvailable: Long,
    val canCancel: Boolean,
    val configLost: Boolean,
) {
    fun remainingSeconds(elapsedSinceReadSeconds: Long): Long = (secondsUntilAvailable - elapsedSinceReadSeconds.coerceAtLeast(0)).coerceAtLeast(0)
}

/** 家族の進行中の要求(「○○さんの復旧が進んでいます(あと N 時間)」)。 */
class FamilyRecoveryNotice(val memberId: String, val memberDisplayName: String?, val isSelf: Boolean, val availableAt: Long, val secondsUntilAvailable: Long) {
    fun remainingSeconds(elapsedSinceReadSeconds: Long): Long = (secondsUntilAvailable - elapsedSinceReadSeconds.coerceAtLeast(0)).coerceAtLeast(0)
}

/**
 * 自分のアカウントの家族リカバリーの記録(同期が知らせる。30 日の取り消しの期限を過ぎた後も、要求の記録が消えた後も残る)。
 * [undoneAt] が null なら「家族リカバリーで復旧されました」、非 null なら「復旧は取り消されました」(本人のほかの端末にも出す)。
 * 取り消せるかどうかは `FamilyRecoveryStatus.undo` を見る(この記録は表示だけ)。時刻は Unix 秒。
 */
class FamilyRecoveryRecord(val recoveredAt: Long, val undoneAt: Long?) {
    val isUndone: Boolean get() = undoneAt != null
}

/** 取り消せる完了(「家族リカバリーで復旧されました。心当たりが無ければ取り消せます」)。 */
class RecoveryUndoView(val requestId: String, val completedAt: Long, val expiresAt: Long, val secondsLeft: Long)

/**
 * `GET /v1/recovery/status` の表示用の写し。
 * - [incoming]: 自分への要求(直近 30 日)。[alert] が非 null なら、進行中の自分への要求がある(端末内の通知と「止める」を出す)
 * - [approved]: 自分が承認者として始めた要求
 * - [family]: 家族全員の進行中の要求
 * - [undo]: この端末が取り消せる完了のうち、いちばん新しいもの([undos] の先頭。画面は当面これだけを出せばよい)
 * - [undos]: この端末が取り消せる完了のすべて(新しい順)。30 日のあいだに復旧が 2 度以上あったときに 2 件以上になる。
 *   ある完了を取り消すと、それより後の完了もまとめて無かったことになる(古いほうを選ぶほど、前の状態に戻る)
 *
 * 無効化された本人の端末が読んだときは、自分への進行中の要求と、取り消せる完了だけが入る([approved]・[family] は空)。
 */
class FamilyRecoveryStatus(
    val serverNow: Long,
    val incoming: List<RecoveryRequestView>,
    val approved: List<RecoveryRequestView>,
    val family: List<FamilyRecoveryNotice>,
    val undo: RecoveryUndoView?,
    val undos: List<RecoveryUndoView> = listOfNotNull(undo),
) {
    /** 進行中の自分への要求(あれば 1 件)。 */
    val alert: RecoveryRequestView? get() = incoming.firstOrNull { it.stage.inProgress }
}

/** 復旧の QR の内容(新しい端末 → 承認者の端末)。`gkx://recover?v=1&m=<本人>&r=<要求 ID>&e=<一時公開鍵の Base64>`。 */
class RecoveryQr(val memberId: String, val requestId: String, val ephemeralPk: ByteArray) {
    fun payload(): String = "gkx://recover?v=1&m=${Percent.encode(memberId)}&r=${Percent.encode(requestId)}&e=${Percent.encode(b64(ephemeralPk))}"

    companion object {
        private const val PREFIX = "gkx://recover?"

        /** 読めなければ null(キーの重複・未知の版・正規形でない ID・32 バイトでない鍵)。 */
        fun parse(text: String): RecoveryQr? {
            val t = text.trim()
            if (!t.startsWith(PREFIX)) return null
            val p = parseQuery(t.substring(PREFIX.length)) ?: return null
            if (p["v"] != "1") return null
            val m = p["m"]?.takeIf { isCanonicalUuid(it) } ?: return null
            val r = p["r"]?.takeIf { isCanonicalUuid(it) } ?: return null
            val e = p["e"]?.let { unb64(it) }?.takeIf { it.size == 32 } ?: return null
            return RecoveryQr(m, r, e)
        }
    }
}

/** 承認の前に承認者の端末に出す内容。[words] を新しい端末の表示と見比べ、本人が目の前に居ることを確かめてから承認する。 */
class RecoveryApprovalPreview(
    val memberId: String,
    val memberDisplayName: String,
    val requestId: String,
    val words: List<String>,
) {
    val wordsDisplay: String get() = words.joinToString(" ")
}
