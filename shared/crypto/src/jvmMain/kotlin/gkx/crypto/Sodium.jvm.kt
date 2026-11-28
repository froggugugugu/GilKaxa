package gkx.crypto

import com.sun.jna.Library
import com.sun.jna.Native

/** unsigned long long / size_t は 64 ビットなので Kotlin の Long で受ける(macOS arm64 / Linux)。 */
private interface LibSodium : Library {
    fun sodium_init(): Int
    fun crypto_sign_seed_keypair(pk: ByteArray, sk: ByteArray, seed: ByteArray): Int
    fun crypto_sign_detached(sig: ByteArray, siglenP: LongArray?, m: ByteArray, mlen: Long, sk: ByteArray): Int
}

actual object Sodium {
    /**
     * ライブラリの場所: システムプロパティ `gkx.sodium.path`(絶対パス)> 環境変数 GKX_SODIUM_LIB > JNA の検索パスの "sodium"。
     * JAR 同梱と一時ディレクトリへの展開は T30。
     */
    private val lib: LibSodium by lazy {
        val path = System.getProperty("gkx.sodium.path") ?: System.getenv("GKX_SODIUM_LIB") ?: "sodium"
        val l = Native.load(path, LibSodium::class.java)
        check(l.sodium_init() >= 0) { "sodium_init 失敗" }
        l
    }

    actual fun init() {
        lib
    }

    actual fun ed25519SignWithSeed(seed: ByteArray, message: ByteArray): Pair<ByteArray, ByteArray> {
        require(seed.size == 32) { "seed は 32 バイト" }
        val pk = ByteArray(32)
        val sk = ByteArray(64)
        check(lib.crypto_sign_seed_keypair(pk, sk, seed) == 0)
        val sig = ByteArray(64)
        check(lib.crypto_sign_detached(sig, null, message, message.size.toLong(), sk) == 0)
        sk.fill(0)
        return pk to sig
    }
}
