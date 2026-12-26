package gkx.app.device

import gkx.crypto.RandomSource
import gkx.crypto.SignKeyPair
import gkx.crypto.Signer
import gkx.crypto.SystemRandom
import gkx.crypto.Wipe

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
