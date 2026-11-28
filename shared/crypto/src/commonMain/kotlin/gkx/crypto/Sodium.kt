package gkx.crypto

/**
 * libsodium 直リンクの足場(T5)。ビルドとリンクが通ることを示す最小限だけを置く。
 * 暗号 API の本体(Argon2id / kdf / AEAD / 封印ボックス / 署名ほか)は T30。
 */
expect object Sodium {
    /** `sodium_init()` を呼ぶ。失敗時は例外。 */
    fun init()

    /** Ed25519: seed(32 バイト)から公開鍵とdetached 署名を作る(スモーク用)。戻りは (公開鍵, 署名)。 */
    fun ed25519SignWithSeed(seed: ByteArray, message: ByteArray): Pair<ByteArray, ByteArray>
}
