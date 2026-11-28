package gkx.crypto

/**
 * XChaCha20-Poly1305(IETF)。封筒は `nonce(24) ‖ ciphertext ‖ tag(16)`(付録 A.3)。
 * ノンスは [RandomSource] から取る(毎回新しい値)。復号・検証の失敗は null(例外にしない)。
 */
object Aead {
    const val KEY_BYTES = 32
    const val NONCE_BYTES = 24
    const val TAG_BYTES = 16
    const val OVERHEAD = NONCE_BYTES + TAG_BYTES

    fun seal(key: ByteArray, plaintext: ByteArray, ad: ByteArray, random: RandomSource = SystemRandom): ByteArray {
        require(key.size == KEY_BYTES) { "key は 32 バイト" }
        val nonce = random.nextBytes(NONCE_BYTES)
        require(nonce.size == NONCE_BYTES) { "RandomSource が 24 バイトを返さない" }
        return nonce + Sodium.xchachaEncrypt(plaintext, ad, nonce, key)
    }

    fun open(key: ByteArray, envelope: ByteArray, ad: ByteArray): ByteArray? {
        require(key.size == KEY_BYTES) { "key は 32 バイト" }
        if (envelope.size < OVERHEAD) return null
        val nonce = envelope.copyOfRange(0, NONCE_BYTES)
        val ct = envelope.copyOfRange(NONCE_BYTES, envelope.size)
        return Sodium.xchachaDecrypt(ct, ad, nonce, key)
    }
}

/** 固定幅 / 接頭辞つきの AD の組み立て(付録 A.3 の表。正は `protocol/vectors/`)。 */
object Aad {
    private val EWRAP_PREFIX = "GKX-EWRAP-v1".encodeToByteArray()
    private val ADMINSIGN_PREFIX = "GKX-ADMINSIGN-v1".encodeToByteArray()
    private val RECOVERY_PREFIX = "GKX-RECOVERY-v1".encodeToByteArray()

    /** `"GKX-EWRAP-v1" ‖ accountId(ASCII)`。 */
    fun ewrap(accountId: String): ByteArray = EWRAP_PREFIX + accountId.encodeToByteArray()

    /** `"GKX-ADMINSIGN-v1" ‖ accountId(ASCII)`。 */
    fun adminSign(accountId: String): ByteArray = ADMINSIGN_PREFIX + accountId.encodeToByteArray()

    /** `"GKX-RECOVERY-v1" ‖ accountId(ASCII)`(recovery_wrap。E_wrap・admin_sign_wrap とは別)。 */
    fun recovery(accountId: String): ByteArray = RECOVERY_PREFIX + accountId.encodeToByteArray()

    /** `vault_id(16B) ‖ item_id(16B) ‖ version(u64 BE) ‖ schema_ver(u32 BE)`(44 バイト)。 */
    fun item(vaultId: String, itemId: String, version: Long, schemaVer: Int): ByteArray {
        require(version >= 0) { "version は 0 以上" }
        require(schemaVer >= 0) { "schemaVer は 0 以上" }
        val out = ByteArray(44)
        Uuid.toBytes(vaultId).copyInto(out, 0)
        Uuid.toBytes(itemId).copyInto(out, 16)
        for (i in 0 until 8) out[32 + i] = (version ushr (56 - 8 * i)).toByte()
        for (i in 0 until 4) out[40 + i] = (schemaVer ushr (24 - 8 * i)).toByte()
        return out
    }
}

/** UUID 文字列(小文字ハイフン区切り 36 文字)↔ 16 バイト。 */
object Uuid {
    fun toBytes(uuid: String): ByteArray {
        val hex = uuid.replace("-", "")
        require(uuid.length == 36 && hex.length == 32) { "UUID の形式が不正" }
        return ByteArray(16) { ((hex[it * 2].digitToInt(16) shl 4) or hex[it * 2 + 1].digitToInt(16)).toByte() }
    }
}

/**
 * アイテム暗号文: `AEAD(key = VK, ad = Aad.item(...), pt = pad(plaintext))`。版ごとに新しいノンス。
 */
object ItemCipher {
    fun encrypt(
        vaultKey: ByteArray,
        vaultId: String,
        itemId: String,
        version: Long,
        schemaVer: Int,
        plaintext: ByteArray,
        random: RandomSource = SystemRandom,
    ): ByteArray {
        val padded = Padding.pad(plaintext)
        try {
            return Aead.seal(vaultKey, padded, Aad.item(vaultId, itemId, version, schemaVer), random)
        } finally {
            Wipe.wipe(padded)
        }
    }

    /** AD 不一致・改ざん・不正パディングは null。 */
    fun decrypt(vaultKey: ByteArray, vaultId: String, itemId: String, version: Long, schemaVer: Int, blob: ByteArray): ByteArray? {
        val padded = Aead.open(vaultKey, blob, Aad.item(vaultId, itemId, version, schemaVer)) ?: return null
        try {
            return Padding.unpad(padded)
        } finally {
            Wipe.wipe(padded)
        }
    }
}

/**
 * 鍵の封筒(AK 由来の wrapKey で包む 32B)。E_wrap と admin_sign_wrap は同じ形で AD だけが違う(取り違えは復号失敗)。
 * 結果は `nonce(24) ‖ ct(32) ‖ tag(16)` の 72 バイト。
 */
object KeyEnvelope {
    const val SIZE = 72

    fun wrapPersonalKey(wrapKey: ByteArray, accountId: String, personalSk: ByteArray, random: RandomSource = SystemRandom): ByteArray =
        wrap(wrapKey, personalSk, Aad.ewrap(accountId), random)

    fun unwrapPersonalKey(wrapKey: ByteArray, accountId: String, envelope: ByteArray): ByteArray? =
        unwrap(wrapKey, envelope, Aad.ewrap(accountId))

    fun wrapAdminSignSeed(wrapKey: ByteArray, accountId: String, adminSignSeed: ByteArray, random: RandomSource = SystemRandom): ByteArray =
        wrap(wrapKey, adminSignSeed, Aad.adminSign(accountId), random)

    fun unwrapAdminSignSeed(wrapKey: ByteArray, accountId: String, envelope: ByteArray): ByteArray? =
        unwrap(wrapKey, envelope, Aad.adminSign(accountId))

    private fun wrap(key: ByteArray, secret: ByteArray, ad: ByteArray, random: RandomSource): ByteArray {
        require(secret.size == 32) { "包む鍵は 32 バイト" }
        return Aead.seal(key, secret, ad, random)
    }

    private fun unwrap(key: ByteArray, envelope: ByteArray, ad: ByteArray): ByteArray? =
        if (envelope.size != SIZE) null else Aead.open(key, envelope, ad)
}

/** [RecoveryEnvelope.unwrap] の結果。管理者のときだけ [adminSignSeed] が入る。 */
class RecoveryPayload(val personalSecretKey: ByteArray, val adminSignSeed: ByteArray?) {
    fun wipe() {
        Wipe.wipe(personalSecretKey)
        adminSignSeed?.let { Wipe.wipe(it) }
    }
}

/**
 * recovery_wrap(付録 A.3): `nonce(24) ‖ AEAD(key = K_rc_wrap, ad = Aad.recovery(accountId), pt = personal_sk 32B [‖ 管理者署名鍵の種 32B])`。
 * member は 72 バイト、admin は 104 バイト。
 */
object RecoveryEnvelope {
    const val MEMBER_SIZE = 72
    const val ADMIN_SIZE = 104

    fun wrap(
        wrapKey: ByteArray,
        accountId: String,
        personalSecretKey: ByteArray,
        adminSignSeed: ByteArray?,
        random: RandomSource = SystemRandom,
    ): ByteArray {
        require(personalSecretKey.size == 32) { "個人秘密鍵は 32 バイト" }
        require(adminSignSeed == null || adminSignSeed.size == 32) { "管理者署名鍵の種は 32 バイト" }
        val pt = if (adminSignSeed == null) personalSecretKey.copyOf() else personalSecretKey + adminSignSeed
        try {
            return Aead.seal(wrapKey, pt, Aad.recovery(accountId), random)
        } finally {
            Wipe.wipe(pt)
        }
    }

    /** 鍵違い・AD 違い・改ざん・長さ違いは null。 */
    fun unwrap(wrapKey: ByteArray, accountId: String, envelope: ByteArray): RecoveryPayload? {
        if (envelope.size != MEMBER_SIZE && envelope.size != ADMIN_SIZE) return null
        val pt = Aead.open(wrapKey, envelope, Aad.recovery(accountId)) ?: return null
        try {
            return RecoveryPayload(pt.copyOfRange(0, 32), if (pt.size == 64) pt.copyOfRange(32, 64) else null)
        } finally {
            Wipe.wipe(pt)
        }
    }
}
