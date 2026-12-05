package gkx.app.wiring

import gkx.app.device.DeviceKeyVault
import gkx.crypto.RandomSource
import gkx.crypto.Signer
import gkx.crypto.SystemRandom
import gkx.crypto.Wipe

/**
 * メモリだけに置く端末署名鍵の保管先(JVM の既定・テスト用)。プロセスが終わると鍵は消え、その端末は解錠できなくなる
 * (起動時の判定は [AppState.DeviceKeyMissing])。本番の端末では使わない。
 */
class InMemoryDeviceKeyVault(private val random: RandomSource = SystemRandom) : DeviceKeyVault {
    private val seeds = HashMap<String, ByteArray>()

    override fun createKey(deviceId: String): ByteArray {
        check(deviceId !in seeds) { "端末鍵が既にある" }
        val seed = random.nextBytes(Signer.SEED_BYTES)
        val kp = Signer.keyPairFromSeed(seed)
        Wipe.wipe(kp.secretKey)
        seeds[deviceId] = seed
        return kp.publicKey
    }

    override fun contains(deviceId: String): Boolean = deviceId in seeds

    override fun sign(deviceId: String, message: ByteArray): ByteArray =
        Signer.signWithSeed(message, checkNotNull(seeds[deviceId]) { "端末鍵が無い" })

    override fun remove(deviceId: String) {
        seeds.remove(deviceId)?.let { Wipe.wipe(it) }
    }
}
