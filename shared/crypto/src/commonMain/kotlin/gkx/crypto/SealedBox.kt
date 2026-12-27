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

/**
 * `crypto_box_easy`(X25519 + XSalsa20-Poly1305。送り主つき)。封筒は `nonce(24) ‖ MAC(16) ‖ 暗号文`。
 * 開けるのは「送り主の公開鍵と宛先の秘密鍵」の組だけなので、送り主の秘密鍵を持たない者(サーバーなど)が作った封筒は開かない。
 * ノンスは [RandomSource] から取る(毎回新しい値)。
 */
object AuthBox {
    const val KEY_BYTES = 32
    const val NONCE_BYTES = 24
    const val OVERHEAD = NONCE_BYTES + 16

    fun seal(message: ByteArray, recipientPublicKey: ByteArray, senderSecretKey: ByteArray, random: RandomSource = SystemRandom): ByteArray {
        require(recipientPublicKey.size == KEY_BYTES && senderSecretKey.size == KEY_BYTES) { "鍵は 32 バイト" }
        val nonce = random.nextBytes(NONCE_BYTES)
        require(nonce.size == NONCE_BYTES) { "RandomSource が 24 バイトを返さない" }
        return nonce + Sodium.boxEasy(message, nonce, recipientPublicKey, senderSecretKey)
    }

    /** 送り主違い・宛先違い・改ざん・短すぎる封筒は null。 */
    fun open(envelope: ByteArray, senderPublicKey: ByteArray, recipientSecretKey: ByteArray): ByteArray? {
        require(senderPublicKey.size == KEY_BYTES && recipientSecretKey.size == KEY_BYTES) { "鍵は 32 バイト" }
        if (envelope.size < OVERHEAD) return null
        return Sodium.boxOpenEasy(
            envelope.copyOfRange(NONCE_BYTES, envelope.size), envelope.copyOfRange(0, NONCE_BYTES), senderPublicKey, recipientSecretKey,
        )
    }
}

/** [VaultKeyWrapV2.open] の結果。 */
sealed interface VaultKeyWrapOpen {
    /** 開けて、文脈(接頭辞・保管庫 ID・世代)も一致した。[vaultKey] は使用後に [Wipe] する。 */
    class Opened(val vaultKey: ByteArray) : VaultKeyWrapOpen

    /** 長さが 109 でない・箱が開かない(送り主違い・宛先違い・改ざん・M1 の匿名の包み)。 */
    data object BoxOpenFailed : VaultKeyWrapOpen

    /** 箱は開いたが、接頭辞・保管庫 ID・世代のどれかが期待と違う(別の保管庫・別の世代の包みの流用)。 */
    data object ContextMismatch : VaultKeyWrapOpen
}

/**
 * 共有の保管庫の鍵の包み(ADR-020 判断 1。ベクタ `vault_key_wrap_v2`)。
 * `wrapped_vk = nonce(24) ‖ crypto_box("GKX-VKWRAP-v2" ‖ vault_id(16B) ‖ key_generation(u64 BE) ‖ VK(32B))` の 109 バイト。
 * 送り主の公開鍵は、呼び出し側が名簿で確かめた `wrapped_by` のメンバーのものを渡す(ここでは名簿を見ない)。
 */
object VaultKeyWrapV2 {
    const val SIZE = 109
    private val PREFIX = "GKX-VKWRAP-v2".encodeToByteArray()
    private const val PLAIN_SIZE = 13 + 16 + 8 + 32

    /** 正規形でない保管庫 ID・1 未満の世代は [IllegalArgumentException]。 */
    fun wrap(
        vaultKey: ByteArray,
        vaultId: String,
        keyGeneration: Long,
        recipientPublicKey: ByteArray,
        senderSecretKey: ByteArray,
        random: RandomSource = SystemRandom,
    ): ByteArray {
        require(vaultKey.size == 32) { "VK は 32 バイト" }
        require(keyGeneration >= 1) { "世代は 1 以上" }
        val plain = context(Uuid.toBytes(vaultId), keyGeneration) + vaultKey
        try {
            return AuthBox.seal(plain, recipientPublicKey, senderSecretKey, random)
        } finally {
            Wipe.wipe(plain)
        }
    }

    /** サーバー由来の値で例外にしない(鍵の長さだけは呼び出し側の誤りなので [IllegalArgumentException])。 */
    fun open(wrapped: ByteArray, vaultId: String, keyGeneration: Long, senderPublicKey: ByteArray, recipientSecretKey: ByteArray): VaultKeyWrapOpen {
        if (wrapped.size != SIZE) return VaultKeyWrapOpen.BoxOpenFailed
        val plain = AuthBox.open(wrapped, senderPublicKey, recipientSecretKey) ?: return VaultKeyWrapOpen.BoxOpenFailed
        try {
            val vault = Uuid.toBytesOrNull(vaultId)
            if (plain.size != PLAIN_SIZE || vault == null || keyGeneration < 1) return VaultKeyWrapOpen.ContextMismatch
            val expected = context(vault, keyGeneration)
            for (i in expected.indices) if (plain[i] != expected[i]) return VaultKeyWrapOpen.ContextMismatch
            return VaultKeyWrapOpen.Opened(plain.copyOfRange(expected.size, PLAIN_SIZE))
        } finally {
            Wipe.wipe(plain)
        }
    }

    private fun context(vaultId16: ByteArray, keyGeneration: Long): ByteArray {
        val out = ByteArray(PREFIX.size + 16 + 8)
        PREFIX.copyInto(out, 0)
        vaultId16.copyInto(out, PREFIX.size)
        for (i in 0 until 8) out[PREFIX.size + 16 + i] = (keyGeneration ushr (56 - 8 * i)).toByte()
        return out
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
