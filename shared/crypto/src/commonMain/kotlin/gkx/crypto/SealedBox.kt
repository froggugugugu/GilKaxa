package gkx.crypto

/** X25519 の鍵ペア(個人鍵)。secretKey は使用後に [Wipe] する。 */
class BoxKeyPair(val publicKey: ByteArray, val secretKey: ByteArray)

/**
 * `crypto_box_seal`(X25519 + XSalsa20-Poly1305)。VK を各メンバーの personal_pk で包む(付録 A.3)。
 * 【注意】`crypto_box_seal` の内部のエフェメラル鍵は libsodium 内部の乱数で、注入できない。封筒は毎回変わる
 * (決定論テストは「開く側」のベクタで行う。`protocol/vectors/seal.json`)。
 */
object SealedBox {
    const val KEY_BYTES = 32
    const val OVERHEAD = 48

    /** 種(32 バイト)から決定論的に作る。種は [RandomSource] から取る場合は [generate]。 */
    fun keyPairFromSeed(seed: ByteArray): BoxKeyPair {
        require(seed.size == KEY_BYTES) { "seed は 32 バイト" }
        val kp = Sodium.boxSeedKeypair(seed)
        return BoxKeyPair(kp.publicKey, kp.secretKey)
    }

    fun generate(random: RandomSource = SystemRandom): BoxKeyPair {
        val seed = random.nextBytes(KEY_BYTES)
        try {
            return keyPairFromSeed(seed)
        } finally {
            Wipe.wipe(seed)
        }
    }

    /** 秘密鍵から公開鍵(`crypto_scalarmult_base`)。 */
    fun publicKeyOf(secretKey: ByteArray): ByteArray {
        require(secretKey.size == KEY_BYTES) { "secretKey は 32 バイト" }
        return X25519.scalarMultBase(secretKey)
    }

    fun seal(message: ByteArray, recipientPublicKey: ByteArray): ByteArray {
        require(recipientPublicKey.size == KEY_BYTES) { "publicKey は 32 バイト" }
        return Sodium.boxSeal(message, recipientPublicKey)
    }

    /** 宛先違い・改ざんは null。 */
    fun open(sealed: ByteArray, publicKey: ByteArray, secretKey: ByteArray): ByteArray? {
        require(publicKey.size == KEY_BYTES && secretKey.size == KEY_BYTES) { "鍵は 32 バイト" }
        return Sodium.boxSealOpen(sealed, publicKey, secretKey)
    }
}

/** X25519(`crypto_scalarmult`)。RFC 7748 のベクタで検証済み。 */
object X25519 {
    const val KEY_BYTES = 32

    fun scalarMultBase(secretKey: ByteArray): ByteArray {
        require(secretKey.size == KEY_BYTES) { "secretKey は 32 バイト" } // 短い配列は libsodium が領域外を読む
        return Sodium.scalarmultBase(secretKey)
    }

    /** 低位数の点などで共有秘密が 0 になる場合は IllegalStateException。 */
    fun scalarMult(secretKey: ByteArray, publicKey: ByteArray): ByteArray {
        require(secretKey.size == KEY_BYTES) { "secretKey は 32 バイト" }
        require(publicKey.size == KEY_BYTES) { "publicKey は 32 バイト" }
        return Sodium.scalarmult(secretKey, publicKey)
    }
}
