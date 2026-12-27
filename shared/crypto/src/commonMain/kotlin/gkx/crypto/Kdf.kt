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

    /**
     * 方針上の範囲([MIN_OPS_LIMIT]〜[MAX_OPS_LIMIT]、[MIN_MEM_LIMIT_BYTES]〜[MAX_MEM_LIMIT_BYTES])に入っているか。
     * サーバーが返した `kdf_params` は、鍵導出の前に必ずこれで検査する: 下限は弱いパラメータへの格下げ、
     * 上限は巨大な値で端末を止める攻撃を防ぐ。
     */
    fun isAcceptable(): Boolean = !isBelowPolicyMinimum() && !exceedsPolicyMaximum()

    /** 方針上の下限より弱い(格下げ)。 */
    fun isBelowPolicyMinimum(): Boolean = opsLimit < MIN_OPS_LIMIT || memLimitBytes < MIN_MEM_LIMIT_BYTES

    /** 方針上の上限を超える(端末を止めうる)。[Kdf.stretch] はこの値を実行しない。 */
    fun exceedsPolicyMaximum(): Boolean = opsLimit > MAX_OPS_LIMIT || memLimitBytes > MAX_MEM_LIMIT_BYTES

    companion object {
        /** 規約(`kdf_params.alg`)上のアルゴリズム名。crypto 以外がプリミティブ名を直書きしないための定数。 */
        const val WIRE_ALG = "argon2id13"

        /** 方針上の下限(libsodium の INTERACTIVE 相当: ops 2 / 64 MiB)。 */
        const val MIN_OPS_LIMIT: ULong = 2UL
        const val MIN_MEM_LIMIT_BYTES: Long = 64L * 1024 * 1024

        /** 方針上の上限(ops 10 / 1 GiB)。これを超える値は端末のメモリ・時間を使い切らせる。 */
        const val MAX_OPS_LIMIT: ULong = 10UL
        const val MAX_MEM_LIMIT_BYTES: Long = 1024L * 1024 * 1024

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

/**
 * A.2a の導出結果(復旧コード RC 由来)。使い終わったら [wipe] する。
 * [wrapKey] は recovery_wrap を包む鍵 `K_rcsk_wrap`(RC と SK の両方に依存する)。[authSeed] は RC だけに依存する。
 */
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

    /**
     * 1. k1 = Argon2id(P, s, ops, mem) → 32B。重い(メインアプリでのみ実行)。
     * 方針上の上限([KdfParams.exceedsPolicyMaximum])を超える [params] は実行せず [IllegalArgumentException]
     * (サーバーが返す異常な値で端末を止められないための最後の歯止め。下限の検査は呼び出し側が [KdfParams.isAcceptable] で行う)。
     */
    fun stretch(normalizedPassword: ByteArray, salt: ByteArray, params: KdfParams): ByteArray {
        require(salt.size == SALT_BYTES) { "salt は 16 バイト" }
        require(!params.exceedsPolicyMaximum()) { "kdf_params が方針上の上限を超える" }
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
        require(skx.size == KEY_BYTES) { "SKx は 32 バイト" } // 空の鍵は「鍵なし BLAKE2b」になるため必ず検査する
        require(k1.size == KEY_BYTES) { "k1 は 32 バイト" }
        val msg = "GKX-AK-v1".encodeToByteArray() + k1
        try {
            return Sodium.genericHash(msg, KEY_BYTES, skx)
        } finally {
            Wipe.wipe(msg)
        }
    }

    /** 4. wrapKey = kdf(AK, id=1, "GKXwrap1")。 */
    fun wrapKey(ak: ByteArray): ByteArray = Sodium.kdfDeriveFromKey(KEY_BYTES, WRAP_KEY_ID, CTX_WRAP, key32(ak, "AK"))

    /** 4. authSeed = kdf(AK, id=2, "GKXauth1")(account_auth Ed25519 の種)。 */
    fun authSeed(ak: ByteArray): ByteArray = Sodium.kdfDeriveFromKey(KEY_BYTES, AUTH_SEED_ID, CTX_AUTH, key32(ak, "AK"))

    private fun key32(key: ByteArray, label: String): ByteArray {
        require(key.size == KEY_BYTES) { "$label は 32 バイト" }
        return key
    }

    /** 1〜4 をまとめて実行する。中間値(k1 / SKx)はゼロ化する。 */
    fun deriveAccountKeys(
        normalizedPassword: ByteArray,
        secretKey: ByteArray,
        accountId: String,
        salt: ByteArray,
        params: KdfParams = KdfParams.DEFAULT,
    ): AccountKeys {
        var k1: ByteArray? = null
        var skx: ByteArray? = null
        var ak: ByteArray? = null
        var wrap: ByteArray? = null
        var done = false
        try {
            k1 = stretch(normalizedPassword, salt, params)
            skx = secretKeyX(accountId, secretKey)
            ak = accountKey(skx, k1)
            wrap = wrapKey(ak)
            val keys = AccountKeys(ak, wrap, authSeed(ak))
            done = true
            return keys
        } finally {
            // 中間値は成功・失敗にかかわらずゼロ化する。途中で失敗したら、できかけの鍵も残さない
            k1?.let { Wipe.wipe(it) }
            skx?.let { Wipe.wipe(it) }
            if (!done) {
                ak?.let { Wipe.wipe(it) }
                wrap?.let { Wipe.wipe(it) }
            }
        }
    }

    // ---- A.2a 復旧コード RC からの導出(Argon2 を使わない。RC は 128 ビット乱数のため) ----

    private const val RC_WRAP_KEY_ID = 1UL
    private const val RC_AUTH_SEED_ID = 2UL
    private val CTX_RC_WRAP = "GKXrcwr1".encodeToByteArray()
    private val CTX_RC_AUTH = "GKXrcau1".encodeToByteArray()
    private val RCSK_PREFIX = "GKX-RCSK-v1".encodeToByteArray()

    /** 1. RCm = BLAKE2b-256(key = RC(16B), msg = "GKX-RC-v1" ‖ accountId(ASCII))。RC は生の 16 バイト。 */
    fun recoveryMaster(recoveryCode: ByteArray, accountId: String): ByteArray {
        require(recoveryCode.size == SECRET_KEY_BYTES) { "RC は 16 バイト" }
        val msg = "GKX-RC-v1".encodeToByteArray() + accountId.encodeToByteArray()
        return Sodium.genericHash(msg, KEY_BYTES, recoveryCode)
    }

    /** 2. K_rc_wrap = kdf(RCm, id=1, "GKXrcwr1")。 */
    fun recoveryWrapKey(rcMaster: ByteArray): ByteArray = Sodium.kdfDeriveFromKey(KEY_BYTES, RC_WRAP_KEY_ID, CTX_RC_WRAP, key32(rcMaster, "RCm"))

    /** 3. K_rc_auth(Ed25519 の種)= kdf(RCm, id=2, "GKXrcau1")。 */
    fun recoveryAuthSeed(rcMaster: ByteArray): ByteArray = Sodium.kdfDeriveFromKey(KEY_BYTES, RC_AUTH_SEED_ID, CTX_RC_AUTH, key32(rcMaster, "RCm"))

    /**
     * 4. K_rcsk_wrap = BLAKE2b-256(key = K_rc_wrap(32B), msg = "GKX-RCSK-v1" ‖ SK(16B))。recovery_wrap はこの鍵で包む(ADR-016)。
     * 復旧コードとシークレットキーの両方が無いと開けない。別のキットの SK や RC だけの漏洩では開けない。
     */
    fun recoveryEnvelopeKey(rcWrapKey: ByteArray, secretKey: ByteArray): ByteArray {
        require(secretKey.size == SECRET_KEY_BYTES) { "SK は 16 バイト" }
        val msg = RCSK_PREFIX + secretKey
        try {
            return Sodium.genericHash(msg, KEY_BYTES, key32(rcWrapKey, "K_rc_wrap"))
        } finally {
            Wipe.wipe(msg)
        }
    }

    /** 1〜4 をまとめて実行する。[RecoveryKeys.wrapKey] は 4 の `K_rcsk_wrap`(中間の `K_rc_wrap` は残さない)。 */
    fun deriveRecoveryKeys(recoveryCode: ByteArray, secretKey: ByteArray, accountId: String): RecoveryKeys {
        require(secretKey.size == SECRET_KEY_BYTES) { "SK は 16 バイト" }
        val rcm = recoveryMaster(recoveryCode, accountId)
        var rcWrap: ByteArray? = null
        var wrap: ByteArray? = null
        var done = false
        try {
            rcWrap = recoveryWrapKey(rcm)
            wrap = recoveryEnvelopeKey(rcWrap, secretKey)
            val keys = RecoveryKeys(rcm, wrap, recoveryAuthSeed(rcm))
            done = true
            return keys
        } finally {
            rcWrap?.let { Wipe.wipe(it) }
            if (!done) {
                Wipe.wipe(rcm)
                wrap?.let { Wipe.wipe(it) }
            }
        }
    }
}
