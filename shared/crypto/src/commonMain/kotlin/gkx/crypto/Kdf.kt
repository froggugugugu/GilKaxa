package gkx.crypto

/**
 * Argon2id のコスト設定(account レコードに保存し、後から上げられる。付録 A.2)。
 * 既定は ops 3 / 256 MiB(libsodium MODERATE 相当)。iPhone 実機の確定値は S-3 で決める【仮定】。
 */
data class KdfParams(val opsLimit: ULong, val memLimitBytes: Long) {
    init {
        require(opsLimit >= 1UL) { "opsLimit は 1 以上" }
        require(memLimitBytes >= 8192L) { "memLimit は 8192 バイト以上(libsodium の下限)" }
    }

    companion object {
        /** 規約(`kdf_params.alg`)上のアルゴリズム名。crypto 以外がプリミティブ名を直書きしないための定数。 */
        const val WIRE_ALG = "argon2id13"

        val DEFAULT = KdfParams(opsLimit = 3UL, memLimitBytes = 256L * 1024 * 1024)
    }
}

/** A.2 の導出結果。使い終わったら [wipe] する。 */
class AccountKeys(val ak: ByteArray, val wrapKey: ByteArray, val authSeed: ByteArray) {
    fun wipe() {
        Wipe.wipe(ak)
        Wipe.wipe(wrapKey)
        Wipe.wipe(authSeed)
    }
}

/** A.2a の導出結果(復旧コード RC 由来)。使い終わったら [wipe] する。 */
class RecoveryKeys(val master: ByteArray, val wrapKey: ByteArray, val authSeed: ByteArray) {
    fun wipe() {
        Wipe.wipe(master)
        Wipe.wipe(wrapKey)
        Wipe.wipe(authSeed)
    }
}

/** パスワードの正規化(付録 A.3 の表): Unicode NFC → 前後の空白(SPACE / TAB / LF / CR)除去 → UTF-8。 */
object PasswordNormalizer {
    fun toKeyBytes(password: String): ByteArray {
        val nfc = normalizeNfc(password)
        return nfc.trim { it == ' ' || it == '\t' || it == '\n' || it == '\r' }.encodeToByteArray()
    }
}

/**
 * 付録 A.2 の 2SKD(パスワード + シークレットキー)。暗号処理はすべて libsodium(`crypto_pwhash` / `crypto_generichash` /
 * `crypto_kdf_derive_from_key`)。パスワードは [ByteArray](正規化済み。[PasswordNormalizer])で受け、呼び出し側が [Wipe] できる。
 */
object Kdf {
    const val SALT_BYTES = 16
    const val SECRET_KEY_BYTES = 16
    const val KEY_BYTES = 32
    private const val WRAP_KEY_ID = 1UL
    private const val AUTH_SEED_ID = 2UL
    private val CTX_WRAP = "GKXwrap1".encodeToByteArray()
    private val CTX_AUTH = "GKXauth1".encodeToByteArray()

    /** 1. k1 = Argon2id(P, s, ops, mem) → 32B。重い(メインアプリでのみ実行)。 */
    fun stretch(normalizedPassword: ByteArray, salt: ByteArray, params: KdfParams): ByteArray {
        require(salt.size == SALT_BYTES) { "salt は 16 バイト" }
        return Sodium.pwhashArgon2id(normalizedPassword, salt, params.opsLimit, params.memLimitBytes, KEY_BYTES)
            ?: error("Argon2id に失敗(メモリ不足の可能性)")
    }

    /** 2. SKx = BLAKE2b-256("GKX-SK-v1" ‖ accountId(ASCII) ‖ SK)。SK は生の 16 バイト。 */
    fun secretKeyX(accountId: String, secretKey: ByteArray): ByteArray {
        require(secretKey.size == SECRET_KEY_BYTES) { "SK は 16 バイト" }
        val msg = "GKX-SK-v1".encodeToByteArray() + accountId.encodeToByteArray() + secretKey
        try {
            return Sodium.genericHash(msg, KEY_BYTES)
        } finally {
            Wipe.wipe(msg)
        }
    }

    /** 3. AK = BLAKE2b-256(key = SKx, "GKX-AK-v1" ‖ k1)。 */
    fun accountKey(skx: ByteArray, k1: ByteArray): ByteArray {
        val msg = "GKX-AK-v1".encodeToByteArray() + k1
        try {
            return Sodium.genericHash(msg, KEY_BYTES, skx)
        } finally {
            Wipe.wipe(msg)
        }
    }

    /** 4. wrapKey = kdf(AK, id=1, "GKXwrap1")。 */
    fun wrapKey(ak: ByteArray): ByteArray = Sodium.kdfDeriveFromKey(KEY_BYTES, WRAP_KEY_ID, CTX_WRAP, ak)

    /** 4. authSeed = kdf(AK, id=2, "GKXauth1")(account_auth Ed25519 の種)。 */
    fun authSeed(ak: ByteArray): ByteArray = Sodium.kdfDeriveFromKey(KEY_BYTES, AUTH_SEED_ID, CTX_AUTH, ak)

    /** 1〜4 をまとめて実行する。中間値(k1 / SKx)はゼロ化する。 */
    fun deriveAccountKeys(
        normalizedPassword: ByteArray,
        secretKey: ByteArray,
        accountId: String,
        salt: ByteArray,
        params: KdfParams = KdfParams.DEFAULT,
    ): AccountKeys {
        val k1 = stretch(normalizedPassword, salt, params)
        val skx = secretKeyX(accountId, secretKey)
        val ak = accountKey(skx, k1)
        Wipe.wipe(k1)
        Wipe.wipe(skx)
        return AccountKeys(ak, wrapKey(ak), authSeed(ak))
    }

    // ---- A.2a 復旧コード RC からの導出(Argon2 を使わない。RC は 128 ビット乱数のため) ----

    private const val RC_WRAP_KEY_ID = 1UL
    private const val RC_AUTH_SEED_ID = 2UL
    private val CTX_RC_WRAP = "GKXrcwr1".encodeToByteArray()
    private val CTX_RC_AUTH = "GKXrcau1".encodeToByteArray()

    /** 1. RCm = BLAKE2b-256(key = RC(16B), msg = "GKX-RC-v1" ‖ accountId(ASCII))。RC は生の 16 バイト。 */
    fun recoveryMaster(recoveryCode: ByteArray, accountId: String): ByteArray {
        require(recoveryCode.size == SECRET_KEY_BYTES) { "RC は 16 バイト" }
        val msg = "GKX-RC-v1".encodeToByteArray() + accountId.encodeToByteArray()
        return Sodium.genericHash(msg, KEY_BYTES, recoveryCode)
    }

    /** 2. K_rc_wrap = kdf(RCm, id=1, "GKXrcwr1")。 */
    fun recoveryWrapKey(rcMaster: ByteArray): ByteArray = Sodium.kdfDeriveFromKey(KEY_BYTES, RC_WRAP_KEY_ID, CTX_RC_WRAP, rcMaster)

    /** 3. K_rc_auth(Ed25519 の種)= kdf(RCm, id=2, "GKXrcau1")。 */
    fun recoveryAuthSeed(rcMaster: ByteArray): ByteArray = Sodium.kdfDeriveFromKey(KEY_BYTES, RC_AUTH_SEED_ID, CTX_RC_AUTH, rcMaster)

    /** 1〜3 をまとめて実行する。 */
    fun deriveRecoveryKeys(recoveryCode: ByteArray, accountId: String): RecoveryKeys {
        val rcm = recoveryMaster(recoveryCode, accountId)
        return RecoveryKeys(rcm, recoveryWrapKey(rcm), recoveryAuthSeed(rcm))
    }
}
