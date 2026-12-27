package gkx.app.onboarding

import gkx.sync.ApiError
import gkx.sync.ProtocolNegotiator

/** 導入・新端末登録・パスワード再設定の失敗の種別。UI はこれで文言を選ぶ。 */
sealed interface OnboardingError {
    data class InvalidInvite(val reason: InviteQrError) : OnboardingError
    data class InvalidInput(val field: String) : OnboardingError

    /**
     * 端末鍵の保管先(Keychain)が使えない(作れない・読めない)。何も登録していない。署名なしのビルド・Keychain のエンタイトルメントが
     * 無い環境・端末がロックされた直後などで起きる。画面は「この端末に鍵を保存できません」と出す。
     */
    data object DeviceKeyUnavailable : OnboardingError

    /** SK の表記が不正(形式・チェック記号の不一致)。 */
    data object InvalidSecretKey : OnboardingError
    data object EmptyPassword : OnboardingError

    /** 復旧コード RC の表記が不正(形式・チェック記号の不一致。サーバーへ何も送る前に判定できる)。 */
    data object InvalidRecoveryCode : OnboardingError

    /**
     * 復旧(`recover`)の失敗。**RC の誤り・未知のメンバー・署名不正・チャレンジの期限切れ / 使用済みを区別しない 1 種類**(A.4。メンバーの存在を隠す)。
     * 未知のメンバーにはサーバーが偽の `recovery_wrap` を返すので、RC が誤っているときと同じく「開けない」になり、同じこのエラーになる。
     */
    data object RecoveryFailed : OnboardingError

    /** 証明書の指紋が QR / キットの値と違う(FR-002)。 */
    data object TlsPinMismatch : OnboardingError
    data class Network(val message: String) : OnboardingError

    /** 自分が古すぎる(アプリの更新が必要)。 */
    data class AppUpdateRequired(val serverProto: Int, val minProto: Int) : OnboardingError

    /** 自分が新しすぎる(サーバーの更新が必要。FR-013)。 */
    data class ServerUpdateRequired(val serverProto: Int, val minProto: Int) : OnboardingError

    /** `/v1/hello` の server_id が QR / キットの `sid` と違う。 */
    data class ServerIdMismatch(val expected: String, val actual: String) : OnboardingError

    /** 招待が無効(未知・使用済み・期限切れ)。 */
    data object InviteRejected : OnboardingError

    /** 管理者がすでに居る(A-01)。 */
    data object AdminExists : OnboardingError

    /** メンバー ID / 端末 ID の衝突など(409)。 */
    data class Conflict(val code: String) : OnboardingError

    /** パスワードか SK が違う(enroll-device の 401 / 復号失敗)。どちらが違うかは区別しない。 */
    data object WrongCredentials : OnboardingError
    data object MemberDisabled : OnboardingError
    data class RateLimited(val retryAfterSeconds: Long?) : OnboardingError

    /**
     * サーバーが返した `kdf_params` が方針上の範囲(`KdfParams.isAcceptable`)の外。鍵の導出はしていない。
     * 上限超えは端末を止める攻撃、下限割れは弱いパラメータへの格下げの疑い。
     */
    data class KdfParamsOutOfRange(val opsLimit: Long, val memLimitBytes: Long) : OnboardingError

    /**
     * 登録(redeem)の応答を失い、登録できたか確かめられていない。**鍵は保持している**(捨てると、サーバーに登録済みなのに
     * 誰も鍵を持たない状態になりうる)。通信が戻ったら `EnrollUseCase.resume`(`OnboardingFlow.retryRegistration`)で確かめる。
     */
    data object RegistrationUnconfirmed : OnboardingError

    /**
     * パスワード変更の応答を失い、変更できたか確かめられていない。新旧どちらのパスワードが有効かは、
     * もう一度パスワード変更(または解除)を試すと分かる(旧パスワードで [WrongCredentials] なら新しい方が有効)。
     */
    data object PasswordChangeUnconfirmed : OnboardingError

    /**
     * 復旧コードの作り直しの応答を失い、新旧どちらの復旧コードが有効か確かめられていない。
     * [candidate] は新しい復旧コードを載せたキット。**捨てずに保持**し、`CredentialChangeUseCase.confirmRecoveryCode` で確かめる
     * (有効ならこのキットの保存確認へ進む。古いキットは、新しい方が有効と確かめるまで捨てない)。
     */
    class RecoveryCodeChangeUnconfirmed(val candidate: RecoveryKit) : OnboardingError {
        override fun toString(): String = "RecoveryCodeChangeUnconfirmed(candidate=<redacted>)"
    }

    /** サーバー応答の鍵が復号できない・公開鍵が一致しないなど(サーバーの不正・データ破損)。 */
    data class CorruptedKeys(val detail: String) : OnboardingError
    data class Api(val error: ApiError) : OnboardingError
}

sealed interface OnboardingResult<out T> {
    data class Ok<T>(val value: T) : OnboardingResult<T>
    data class Err(val error: OnboardingError) : OnboardingResult<Nothing>
}

internal fun fail(e: OnboardingError): OnboardingResult.Err = OnboardingResult.Err(e)

/** 共通の API エラー → [OnboardingError]。個別の意味を持つ 401 / 403 / 409 は呼び出し側で先に処理する。 */
internal fun ApiError.toOnboarding(clientProto: Int): OnboardingError = when (this) {
    ApiError.TlsPinMismatch -> OnboardingError.TlsPinMismatch
    is ApiError.Network -> OnboardingError.Network(message)
    is ApiError.RateLimited -> OnboardingError.RateLimited(retryAfterSeconds)
    is ApiError.ProtoUnsupported -> when (val d = ProtocolNegotiator.fromError(clientProto, this)) {
        is ProtocolNegotiator.Decision.AppUpdateRequired -> OnboardingError.AppUpdateRequired(d.serverProto, d.minProto)
        is ProtocolNegotiator.Decision.ServerUpdateRequired -> OnboardingError.ServerUpdateRequired(d.serverProto, d.minProto)
        else -> OnboardingError.Api(this)
    }
    else -> OnboardingError.Api(this)
}
