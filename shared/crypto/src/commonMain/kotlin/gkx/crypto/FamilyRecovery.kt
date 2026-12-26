package gkx.crypto

/** 復旧の秘密 RS から導いた鍵(ADR-004 改訂 判断 1)。使い終わったら [wipe] する。 */
class FamilyRecoveryKeys(val wrapKey: ByteArray, val authSeed: ByteArray) {
    fun wipe() {
        Wipe.wipe(wrapKey)
        Wipe.wipe(authSeed)
    }
}

/**
 * 家族リカバリーの秘密と封筒(ADR-004 改訂。ベクタ `family_recovery_wrap` / `family_recovery_share` の `split`)。
 *
 * - `RSm = BLAKE2b-256(key = RS(32B), msg = "GKX-FR-v1" ‖ accountId(ASCII))`
 * - `K_fr_wrap = kdf(RSm, id=1, "GKXfrwr1")`、`K_fr_auth(Ed25519 の種)= kdf(RSm, id=2, "GKXfrau1")`
 * - `family_wrap = nonce(24) ‖ AEAD(key = K_fr_wrap, ad = "GKX-FAMILY-v1" ‖ accountId, pt = personal_sk 32B [‖ 管理者署名鍵の種 32B])`
 * - 分割は 2-of-2 の XOR(`share_appr = RS XOR share_srv`)。片方だけでは RS について何も分からない
 */
object FamilyRecovery {
    const val SECRET_BYTES = 32
    const val MEMBER_WRAP_SIZE = 72
    const val ADMIN_WRAP_SIZE = 104
    private const val WRAP_KEY_ID = 1UL
    private const val AUTH_SEED_ID = 2UL
    private val CTX_WRAP = "GKXfrwr1".encodeToByteArray()
    private val CTX_AUTH = "GKXfrau1".encodeToByteArray()

    /** `RSm`。使い終わったら [Wipe] する。正規形でない accountId は [IllegalArgumentException]。 */
    fun master(rs: ByteArray, accountId: String): ByteArray {
        require(rs.size == SECRET_BYTES) { "RS は 32 バイト" }
        require(Uuid.isCanonical(accountId)) { "accountId が正規形の UUID でない" }
        return Sodium.genericHash("GKX-FR-v1".encodeToByteArray() + accountId.encodeToByteArray(), 32, rs)
    }

    /** RS から `K_fr_wrap` と `K_fr_auth` の種を導く(中間の `RSm` は残さない)。 */
    fun deriveKeys(rs: ByteArray, accountId: String): FamilyRecoveryKeys {
        val m = master(rs, accountId)
        var wrap: ByteArray? = null
        var done = false
        try {
            wrap = Sodium.kdfDeriveFromKey(32, WRAP_KEY_ID, CTX_WRAP, m)
            val keys = FamilyRecoveryKeys(wrap, Sodium.kdfDeriveFromKey(32, AUTH_SEED_ID, CTX_AUTH, m))
            done = true
            return keys
        } finally {
            Wipe.wipe(m)
            if (!done) wrap?.let { Wipe.wipe(it) }
        }
    }

    /** 2 つの 32 バイトの XOR。分割(`RS XOR share_srv` = 承認者の断片)にも合成(2 つの断片 = RS)にも使う。 */
    fun xor(a: ByteArray, b: ByteArray): ByteArray {
        require(a.size == SECRET_BYTES && b.size == SECRET_BYTES) { "断片は 32 バイト" }
        return ByteArray(SECRET_BYTES) { (a[it].toInt() xor b[it].toInt()).toByte() }
    }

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
            return Aead.seal(wrapKey, pt, Aad.family(accountId), random)
        } finally {
            Wipe.wipe(pt)
        }
    }

    /** 鍵違い(片方の断片だけ・別の RS)・AD 違い・改ざん・長さ違い・正規形でない accountId は null。 */
    fun unwrap(wrapKey: ByteArray, accountId: String, envelope: ByteArray): RecoveryPayload? {
        if (envelope.size != MEMBER_WRAP_SIZE && envelope.size != ADMIN_WRAP_SIZE) return null
        val ad = Aad.familyOrNull(accountId) ?: return null
        val pt = Aead.open(wrapKey, envelope, ad) ?: return null
        try {
            return RecoveryPayload(pt.copyOfRange(0, 32), if (pt.size == 64) pt.copyOfRange(32, 64) else null)
        } finally {
            Wipe.wipe(pt)
        }
    }
}

/** [FamilyShares] の開封の結果。 */
sealed interface FamilyShareOpen {
    /** 開けて、文脈(接頭辞・本人のメンバー ID・版または要求 ID)も一致した。[share] は使用後に [Wipe] する。 */
    class Opened(val share: ByteArray) : FamilyShareOpen

    /** 長さが違う・箱が開かない(送り主違い・宛先違い・改ざん)。理由の語は、送り主つきの箱 `box_open_failed`、サーバーの封 `seal_open_failed`。 */
    data object OpenFailed : FamilyShareOpen

    /** 箱は開いたが、接頭辞・メンバー ID・版・要求 ID のどれかが期待と違う(別の本人・別の要求の断片の流用)。 */
    data object ContextMismatch : FamilyShareOpen
}

/**
 * 家族リカバリーの断片の包み(ADR-004 改訂 判断 2・4・I-1。ベクタ `family_recovery_share`)。
 *
 * - 承認者宛て(110 バイト): `nonce(24) ‖ crypto_box("GKX-FRSHARE-v1" ‖ 本人のメンバー ID(16B) ‖ 設定の版(u64 BE) ‖ share_appr)`。送り主 = 本人
 * - 一時公開鍵宛ての包み直し(117 バイト): `nonce(24) ‖ crypto_box("GKX-FRHAND-v1" ‖ 本人のメンバー ID(16B) ‖ 要求 ID(16B) ‖ share_appr)`。送り主 = 承認者
 * - サーバーの封(124 バイト): `crypto_box_seal("GKX-FRSRV-v1" ‖ 本人のメンバー ID(16B) ‖ 要求 ID(16B) ‖ share_srv)`。宛先 = 一時公開鍵
 *
 * 送り主の公開鍵は、呼び出し側が名簿で確かめたものを渡す(ここでは名簿を見ない)。開く側はサーバー由来の値で例外にしない。
 */
object FamilyShares {
    const val APPROVER_SIZE = 110
    const val HANDOFF_SIZE = 117
    const val SERVER_SEAL_SIZE = 124
    private val APPROVER_PREFIX = "GKX-FRSHARE-v1".encodeToByteArray()
    private val HANDOFF_PREFIX = "GKX-FRHAND-v1".encodeToByteArray()
    private val SERVER_PREFIX = "GKX-FRSRV-v1".encodeToByteArray()

    fun wrapForApprover(
        shareAppr: ByteArray,
        memberId: String,
        configVersion: Long,
        approverPublicKey: ByteArray,
        memberSecretKey: ByteArray,
        random: RandomSource = SystemRandom,
    ): ByteArray {
        require(configVersion >= 1) { "設定の版は 1 以上" }
        return seal(APPROVER_PREFIX + Uuid.toBytes(memberId) + u64(configVersion), shareAppr, approverPublicKey, memberSecretKey, random)
    }

    fun openApproverShare(
        wrapped: ByteArray,
        memberId: String,
        configVersion: Long,
        memberPublicKey: ByteArray,
        approverSecretKey: ByteArray,
    ): FamilyShareOpen {
        if (wrapped.size != APPROVER_SIZE) return FamilyShareOpen.OpenFailed
        val plain = AuthBox.open(wrapped, memberPublicKey, approverSecretKey) ?: return FamilyShareOpen.OpenFailed
        val member = Uuid.toBytesOrNull(memberId)
        return check(plain, if (member == null || configVersion < 1) null else APPROVER_PREFIX + member + u64(configVersion))
    }

    /** 一時公開鍵が箱を作れない点(位数の小さい点)なら null(QR の値は利用者の外から来る)。 */
    fun wrapHandoff(
        shareAppr: ByteArray,
        memberId: String,
        requestId: String,
        ephemeralPublicKey: ByteArray,
        approverSecretKey: ByteArray,
        random: RandomSource = SystemRandom,
    ): ByteArray? {
        val context = HANDOFF_PREFIX + Uuid.toBytes(memberId) + Uuid.toBytes(requestId)
        return try {
            seal(context, shareAppr, ephemeralPublicKey, approverSecretKey, random)
        } catch (_: IllegalStateException) {
            null
        }
    }

    fun openHandoff(
        wrapped: ByteArray,
        memberId: String,
        requestId: String,
        approverPublicKey: ByteArray,
        ephemeralSecretKey: ByteArray,
    ): FamilyShareOpen {
        if (wrapped.size != HANDOFF_SIZE) return FamilyShareOpen.OpenFailed
        val plain = AuthBox.open(wrapped, approverPublicKey, ephemeralSecretKey) ?: return FamilyShareOpen.OpenFailed
        return check(plain, requestContext(HANDOFF_PREFIX, memberId, requestId))
    }

    /** サーバーと同じ封(模擬サーバーとテスト用。本番で封じるのはサーバー)。 */
    fun sealServerShare(shareSrv: ByteArray, memberId: String, requestId: String, ephemeralPublicKey: ByteArray): ByteArray {
        require(shareSrv.size == FamilyRecovery.SECRET_BYTES) { "断片は 32 バイト" }
        val plain = SERVER_PREFIX + Uuid.toBytes(memberId) + Uuid.toBytes(requestId) + shareSrv
        try {
            return SealedBox.seal(plain, ephemeralPublicKey)
        } finally {
            Wipe.wipe(plain)
        }
    }

    /**
     * サーバーの封を開く。匿名の封には AD が無いので、開いた後に 長さ → 接頭辞 → メンバー ID → 要求 ID を確かめる
     * (別の本人・別の要求の封を、同じ一時公開鍵宛てに封じ直して渡されても使わない)。
     */
    fun openServerSeal(
        sealed: ByteArray,
        memberId: String,
        requestId: String,
        ephemeralPublicKey: ByteArray,
        ephemeralSecretKey: ByteArray,
    ): FamilyShareOpen {
        if (sealed.size != SERVER_SEAL_SIZE) return FamilyShareOpen.OpenFailed
        val plain = SealedBox.open(sealed, ephemeralPublicKey, ephemeralSecretKey) ?: return FamilyShareOpen.OpenFailed
        return check(plain, requestContext(SERVER_PREFIX, memberId, requestId))
    }

    private fun requestContext(prefix: ByteArray, memberId: String, requestId: String): ByteArray? {
        val member = Uuid.toBytesOrNull(memberId) ?: return null
        val request = Uuid.toBytesOrNull(requestId) ?: return null
        return prefix + member + request
    }

    private fun seal(context: ByteArray, share: ByteArray, recipientPk: ByteArray, senderSk: ByteArray, random: RandomSource): ByteArray {
        require(share.size == FamilyRecovery.SECRET_BYTES) { "断片は 32 バイト" }
        val plain = context + share
        try {
            return AuthBox.seal(plain, recipientPk, senderSk, random)
        } finally {
            Wipe.wipe(plain)
        }
    }

    /** [plain] をゼロ化して返す。[expected] が null(ID が正規形でない)なら文脈の不一致。 */
    private fun check(plain: ByteArray, expected: ByteArray?): FamilyShareOpen {
        try {
            if (expected == null || plain.size != expected.size + FamilyRecovery.SECRET_BYTES) return FamilyShareOpen.ContextMismatch
            var diff = 0
            for (i in expected.indices) diff = diff or (plain[i].toInt() xor expected[i].toInt())
            if (diff != 0) return FamilyShareOpen.ContextMismatch
            return FamilyShareOpen.Opened(plain.copyOfRange(expected.size, plain.size))
        } finally {
            Wipe.wipe(plain)
        }
    }

    private fun u64(v: Long): ByteArray = ByteArray(8) { (v ushr (56 - 8 * it)).toByte() }
}
