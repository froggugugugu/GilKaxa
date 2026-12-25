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
    private val FAMILY_PREFIX = "GKX-FAMILY-v1".encodeToByteArray()

    // ID は正規形の UUID(小文字 16 進・8-4-4-4-12)だけを受ける。大文字などの別表記を同じ ID として受けると
    // AD が単射でなくなる。暗号化の経路は例外(xxx)、復号の経路は null(xxxOrNull)で扱う。

    /** `"GKX-EWRAP-v1" ‖ accountId(ASCII)`。正規形でない ID は [IllegalArgumentException]。 */
    fun ewrap(accountId: String): ByteArray = requireNotNull(ewrapOrNull(accountId)) { "accountId が正規形の UUID でない" }

    fun ewrapOrNull(accountId: String): ByteArray? = prefixed(EWRAP_PREFIX, accountId)

    /** `"GKX-ADMINSIGN-v1" ‖ accountId(ASCII)`。正規形でない ID は [IllegalArgumentException]。 */
    fun adminSign(accountId: String): ByteArray = requireNotNull(adminSignOrNull(accountId)) { "accountId が正規形の UUID でない" }

    fun adminSignOrNull(accountId: String): ByteArray? = prefixed(ADMINSIGN_PREFIX, accountId)

    /** `"GKX-RECOVERY-v1" ‖ accountId(ASCII)`(recovery_wrap。E_wrap・admin_sign_wrap とは別)。正規形でない ID は [IllegalArgumentException]。 */
    fun recovery(accountId: String): ByteArray = requireNotNull(recoveryOrNull(accountId)) { "accountId が正規形の UUID でない" }

    fun recoveryOrNull(accountId: String): ByteArray? = prefixed(RECOVERY_PREFIX, accountId)

    /** `"GKX-FAMILY-v1" ‖ accountId(ASCII)`(family_wrap。ADR-004 改訂)。正規形でない ID は [IllegalArgumentException]。 */
    fun family(accountId: String): ByteArray = requireNotNull(familyOrNull(accountId)) { "accountId が正規形の UUID でない" }

    fun familyOrNull(accountId: String): ByteArray? = prefixed(FAMILY_PREFIX, accountId)

    private fun prefixed(prefix: ByteArray, accountId: String): ByteArray? =
        if (Uuid.isCanonical(accountId)) prefix + accountId.encodeToByteArray() else null

    /**
     * `vault_id(16B) ‖ item_id(16B) ‖ version(u64 BE) ‖ schema_ver(u32 BE)`(44 バイト)。
     * 正規形でない ID・負の version / schemaVer は [IllegalArgumentException](暗号化の経路)。
     */
    fun item(vaultId: String, itemId: String, version: Long, schemaVer: Int): ByteArray {
        require(version >= 0) { "version は 0 以上" }
        require(schemaVer >= 0) { "schemaVer は 0 以上" }
        return requireNotNull(itemOrNull(vaultId, itemId, version, schemaVer)) { "vaultId / itemId が正規形の UUID でない" }
    }

    /** [item] と同じ。組み立てられない入力は null(復号の経路。サーバー由来の値で例外にしない)。 */
    fun itemOrNull(vaultId: String, itemId: String, version: Long, schemaVer: Int): ByteArray? {
        if (version < 0 || schemaVer < 0) return null
        val v = Uuid.toBytesOrNull(vaultId) ?: return null
        val it = Uuid.toBytesOrNull(itemId) ?: return null
        val out = ByteArray(44)
        v.copyInto(out, 0)
        it.copyInto(out, 16)
        for (i in 0 until 8) out[32 + i] = (version ushr (56 - 8 * i)).toByte()
        for (i in 0 until 4) out[40 + i] = (schemaVer ushr (24 - 8 * i)).toByte()
        return out
    }
}

/**
 * UUID 文字列 ↔ 16 バイト。受けるのは正規形だけ: 全長 36、ハイフンは 8-4-4-4-12 の位置、ほかは小文字の ASCII 16 進
 * (`0-9a-f`)。大文字・全角英数字・位置のずれたハイフンは別の ID として扱わず、拒否する。
 */
object Uuid {
    private fun nibble(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        else -> -1
    }

    fun isCanonical(uuid: String): Boolean {
        if (uuid.length != 36) return false
        for (i in 0 until 36) {
            val c = uuid[i]
            if (i == 8 || i == 13 || i == 18 || i == 23) {
                if (c != '-') return false
            } else if (nibble(c) < 0) {
                return false
            }
        }
        return true
    }

    /** 正規形でなければ null。 */
    fun toBytesOrNull(uuid: String): ByteArray? {
        if (!isCanonical(uuid)) return null
        val out = ByteArray(16)
        var pos = 0
        for (b in 0 until 16) {
            if (uuid[pos] == '-') pos++
            out[b] = ((nibble(uuid[pos]) shl 4) or nibble(uuid[pos + 1])).toByte()
            pos += 2
        }
        return out
    }

    /** 正規形でなければ [IllegalArgumentException]。 */
    fun toBytes(uuid: String): ByteArray = requireNotNull(toBytesOrNull(uuid)) { "UUID の形式が不正(小文字 16 進・8-4-4-4-12)" }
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

    /** AD 不一致・改ざん・不正パディング・正規形でない ID は null(例外にしない)。 */
    fun decrypt(vaultKey: ByteArray, vaultId: String, itemId: String, version: Long, schemaVer: Int, blob: ByteArray): ByteArray? {
        val ad = Aad.itemOrNull(vaultId, itemId, version, schemaVer) ?: return null
        val padded = Aead.open(vaultKey, blob, ad) ?: return null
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
 * accountId が正規形の UUID でないとき、wrap は [IllegalArgumentException]、unwrap は null。
 */
object KeyEnvelope {
    const val SIZE = 72

    fun wrapPersonalKey(wrapKey: ByteArray, accountId: String, personalSk: ByteArray, random: RandomSource = SystemRandom): ByteArray =
        wrap(wrapKey, personalSk, Aad.ewrap(accountId), random)

    fun unwrapPersonalKey(wrapKey: ByteArray, accountId: String, envelope: ByteArray): ByteArray? =
        Aad.ewrapOrNull(accountId)?.let { unwrap(wrapKey, envelope, it) }

    fun wrapAdminSignSeed(wrapKey: ByteArray, accountId: String, adminSignSeed: ByteArray, random: RandomSource = SystemRandom): ByteArray =
        wrap(wrapKey, adminSignSeed, Aad.adminSign(accountId), random)

    fun unwrapAdminSignSeed(wrapKey: ByteArray, accountId: String, envelope: ByteArray): ByteArray? =
        Aad.adminSignOrNull(accountId)?.let { unwrap(wrapKey, envelope, it) }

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
 * recovery_wrap(付録 A.3): `nonce(24) ‖ AEAD(key = K_rcsk_wrap(RC と SK から。[Kdf.deriveRecoveryKeys]), ad = Aad.recovery(accountId), pt = personal_sk 32B [‖ 管理者署名鍵の種 32B])`。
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

    /** 鍵違い・AD 違い・改ざん・長さ違い・正規形でない accountId は null。 */
    fun unwrap(wrapKey: ByteArray, accountId: String, envelope: ByteArray): RecoveryPayload? {
        if (envelope.size != MEMBER_SIZE && envelope.size != ADMIN_SIZE) return null
        val ad = Aad.recoveryOrNull(accountId) ?: return null
        val pt = Aead.open(wrapKey, envelope, ad) ?: return null
        try {
            return RecoveryPayload(pt.copyOfRange(0, 32), if (pt.size == 64) pt.copyOfRange(32, 64) else null)
        } finally {
            Wipe.wipe(pt)
        }
    }
}
