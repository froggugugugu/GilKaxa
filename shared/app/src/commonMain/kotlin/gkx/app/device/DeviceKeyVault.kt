/*
 * gkx.app.device: ユースケースではない、ユースケース共有の土台(端末署名鍵の保管の口・リクエスト署名・nonce)。
 * ARCH §3.2 は shared/app 内のユースケース(admin / onboarding / vault)間の直接依存を禁じるが、このパッケージは
 * どのユースケースからも参照してよい(PJM の判断)。ここからユースケースのパッケージを参照しない
 * (shared/app/build.gradle.kts の checkUseCaseImports が検査する)。
 */
package gkx.app.device

import gkx.crypto.RandomSource
import gkx.crypto.SignedMessages
import gkx.crypto.SystemRandom
import gkx.sync.NonceSource
import gkx.sync.RequestSigner
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * 端末署名鍵(Ed25519)の保管先。本番の保護(Secure Enclave で包む。付録 A.6)は T32 の範囲で、ここは差し込み口だけ。
 * 秘密鍵は口の外へ出さず、署名は [sign] で依頼する(Secure Enclave 実装でも同じ形になる)。
 */
interface DeviceKeyVault {
    /** [deviceId] の署名鍵を新しく作って保管し、公開鍵(32 バイト)を返す。既にあれば例外。 */
    fun createKey(deviceId: String): ByteArray

    fun contains(deviceId: String): Boolean

    /** 鍵が無ければ例外。 */
    fun sign(deviceId: String, message: ByteArray): ByteArray

    /** 登録の失敗時の巻き戻しや端末の初期化で使う。無くてもよい。 */
    fun remove(deviceId: String)
}

/**
 * 端末鍵の保管先(iOS・macOS は Keychain)が使えない。保管先の実装が投げる例外(`IllegalStateException` など)を、ユースケースが
 * 失敗の結果へ写すための印(Swift へ例外のまま出すと、プロセスが落ちる)。
 */
class DeviceKeyStoreException(cause: Throwable) : Exception("端末鍵の保管先を使えない", cause)

/** [DeviceKeyVault.createKey]。保管先の失敗は [DeviceKeyStoreException] にそろえる。 */
internal fun DeviceKeyVault.createKeyGuarded(deviceId: String): ByteArray = try {
    createKey(deviceId)
} catch (e: Exception) {
    throw DeviceKeyStoreException(e)
}

/** [DeviceKeyVault.contains]。保管先の失敗は [DeviceKeyStoreException] にそろえる(「無い」と区別する。無いことにすると作り直しへ進んでしまう)。 */
internal fun DeviceKeyVault.containsGuarded(deviceId: String): Boolean = try {
    contains(deviceId)
} catch (e: Exception) {
    throw DeviceKeyStoreException(e)
}

/** 後始末の [DeviceKeyVault.remove]。失敗しても投げない(後始末の失敗で、元の失敗を隠さない)。 */
internal fun DeviceKeyVault.removeQuietly(deviceId: String) {
    try {
        remove(deviceId)
    } catch (e: Exception) {
        // 残った項目は、同じ端末 ID を二度と使わないので害が無い
    }
}

/** 付録 B.1 のリクエスト署名: canonical を [SignedMessages.requestCanonical] で作り、[DeviceKeyVault] に署名させる。 */
class DeviceRequestSigner(override val deviceId: String, private val vault: DeviceKeyVault) : RequestSigner {
    override fun sign(method: String, pathAndQuery: String, body: ByteArray, tsSeconds: Long, nonceB64: String, proto: Int): ByteArray =
        vault.sign(deviceId, SignedMessages.requestCanonical(method, pathAndQuery, body, tsSeconds, nonceB64, proto))
}

/** `X-GK-Nonce`: 16 バイトの乱数の標準 Base64(24 文字)。 */
class RandomNonceSource(private val random: RandomSource = SystemRandom) : NonceSource {
    @OptIn(ExperimentalEncodingApi::class)
    override fun newNonceB64(): String = Base64.encode(random.nextBytes(16))
}
