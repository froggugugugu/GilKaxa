package gkx.app.device

import gkx.crypto.RandomSource
import gkx.crypto.SignKeyPair
import gkx.crypto.Signer
import gkx.crypto.SignedMessages
import gkx.crypto.SystemRandom
import gkx.crypto.Wipe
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

/** テスト用のメモリ実装(再起動で消える。本番では使わない)。 */
class MemoryDeviceKeyVault(private val random: RandomSource = SystemRandom) : DeviceKeyVault {
    private val keys = HashMap<String, SignKeyPair>()

    override fun createKey(deviceId: String): ByteArray {
        check(deviceId !in keys) { "端末鍵が既にある: $deviceId" }
        val kp = Signer.generate(random)
        keys[deviceId] = kp
        return kp.publicKey.copyOf()
    }

    override fun contains(deviceId: String): Boolean = deviceId in keys

    override fun sign(deviceId: String, message: ByteArray): ByteArray {
        val kp = checkNotNull(keys[deviceId]) { "端末鍵が無い: $deviceId" }
        return Signer.sign(message, kp.secretKey)
    }

    override fun remove(deviceId: String) {
        keys.remove(deviceId)?.let { Wipe.wipe(it.secretKey) }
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
