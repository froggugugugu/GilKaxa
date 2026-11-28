package gkx.app.onboarding

import gkx.app.device.DeviceKeyVault
import gkx.app.device.DeviceRequestSigner
import gkx.crypto.Aead
import gkx.crypto.Kdf
import gkx.crypto.KdfParams
import gkx.crypto.KeyEnvelope
import gkx.crypto.PasswordNormalizer
import gkx.crypto.RandomSource
import gkx.crypto.RecoveryCodeCodec
import gkx.crypto.RecoveryEnvelope
import gkx.crypto.SecretKeyCodec
import gkx.crypto.Signer
import gkx.crypto.SystemRandom
import gkx.crypto.Wipe
import gkx.domain.KeyHierarchy
import gkx.sync.ApiError
import gkx.sync.ApiResult
import gkx.sync.CLIENT_PROTO

/**
 * 導入・新端末登録・再設定が完了した時点でアプリが受け取る鍵と識別子。秘密を含むので、受け取った側が Keychain 等へ
 * 保管したら [wipe] する(AK・パスワード・SK 自体はここに含めない)。
 */
class EnrolledAccount(
    val memberId: String,
    val deviceId: String,
    val role: InviteRole,
    /** サーバーが返したメンバーの状態(`pending` / `active`)。 */
    val status: String,
    val personalPublicKey: ByteArray,
    val personalSecretKey: ByteArray,
    /** 管理者のみ: 管理者署名鍵の種(32 バイト)。メンバーは null。 */
    val adminSignSeed: ByteArray?,
    /** 信頼の起点となる管理者の署名公開鍵(A.5)。admin は自分の鍵から、member は招待 QR の `ak`。 */
    val trustedAdminSignPk: ByteArray?,
    val personalVaultId: String?,
    val serverUrl: String,
    val fingerprint: String,
    val serverId: String,
) {
    fun wipe() {
        Wipe.wipe(personalSecretKey)
        adminSignSeed?.let { Wipe.wipe(it) }
    }
}

/** 接続済みの導入セッション(QR 読み取り後)。SK はここで生成され、[close] でゼロ化される。 */
class EnrollSession internal constructor(
    val invite: InviteQr,
    internal val connection: ServerConnection,
    internal val secretKey: ByteArray,
) {
    fun close() {
        Wipe.wipe(secretKey)
        connection.close()
    }
}

class EnrollRegistration(val account: EnrolledAccount, val kit: RecoveryKit)

/**
 * 導入ユースケース(T36 / A.4 の導入): 招待 QR 解釈 → 接続の固定 → SK 生成 → 鍵導出 → 鍵生成 → redeem。
 * パスワード・SK・RC・AK・wrapKey・authSeed はサーバーへ送らない
 * (送るのは公開鍵、E_wrap、admin_sign_wrap、RC から導いた recovery_wrap と recovery_auth_pk、ソルト等)。
 * RC(128 ビット乱数。SK とは別の乱数)はここで作り、リカバリーキットにだけ載せる(端末には保存しない。A.2a)。
 * 乱数・鍵の保管先・接続は注入する。
 */
class EnrollUseCase(
    private val connector: ServerConnector,
    private val deviceKeys: DeviceKeyVault,
    private val random: RandomSource = SystemRandom,
    private val kdfParams: KdfParams = KdfParams.DEFAULT,
) {
    /** QR を解析し、接続(指紋)を固定して hello で規約・server_id を確認し、SK を生成する。 */
    suspend fun connect(qrText: String): OnboardingResult<EnrollSession> {
        val qr = when (val p = InviteQrParser.parse(qrText)) {
            is InviteQrResult.Invalid -> return fail(OnboardingError.InvalidInvite(p.reason))
            is InviteQrResult.Ok -> p.qr
        }
        val conn = when (val r = establish(connector, qr.serverUrl, qr.fingerprint, qr.serverId)) {
            is OnboardingResult.Err -> return r
            is OnboardingResult.Ok -> r.value
        }
        return OnboardingResult.Ok(EnrollSession(qr, conn, SecretKeyCodec.generate(random)))
    }

    /** マスターパスワードを受けて鍵を導出・生成し、redeem する。成功したらキットを返す(保存確認は [KitSaveFlow])。 */
    suspend fun register(
        session: EnrollSession,
        displayName: String,
        deviceName: String,
        masterPassword: String,
    ): OnboardingResult<EnrollRegistration> {
        val name = displayName.trim()
        if (name.isEmpty() || name.length > 100) return fail(OnboardingError.InvalidInput("display_name"))
        val dev = deviceName.trim()
        if (dev.isEmpty() || dev.length > 100) return fail(OnboardingError.InvalidInput("device_name"))
        val pw = PasswordNormalizer.toKeyBytes(masterPassword)
        if (pw.isEmpty()) return fail(OnboardingError.EmptyPassword)

        val invite = session.invite
        val accountId = Uuids.random(random)
        val salt = random.nextBytes(Kdf.SALT_BYTES)
        val keys = try {
            Kdf.deriveAccountKeys(pw, session.secretKey, accountId, salt, kdfParams)
        } finally {
            Wipe.wipe(pw)
        }
        val hierarchy = KeyHierarchy(random)
        val (personal, eWrap) = hierarchy.createPersonalKeys(keys.wrapKey, accountId)
        var adminSeed: ByteArray? = null
        var deviceId: String? = null
        try {
            val authKp = Signer.keyPairFromSeed(keys.authSeed)
            Wipe.wipe(authKp.secretKey)

            var adminPk: ByteArray? = invite.adminSignPk
            var adminWrap: ByteArray? = null
            if (invite.role == InviteRole.ADMIN) {
                val seed = random.nextBytes(Signer.SEED_BYTES)
                adminSeed = seed
                val kp = Signer.keyPairFromSeed(seed)
                Wipe.wipe(kp.secretKey)
                adminPk = kp.publicKey
                adminWrap = KeyEnvelope.wrapAdminSignSeed(keys.wrapKey, accountId, seed, random)
            }

            // 個人保管庫: VK を本人の personal_pk で seal。meta は VK で暗号化(Q-13。AD 形式は【仮定】)。
            val vaultId = Uuids.random(random)
            val vk = hierarchy.newVaultKey()
            val wrappedVk = hierarchy.wrapVaultKey(vk, personal.publicKey)
            val meta = Aead.seal(vk.bytes, "{\"name\":\"個人\"}".encodeToByteArray(), vaultMetaAd(vaultId), random)
            vk.wipe()

            // 復旧コード RC(A.2a): SK とは別の乱数。K_rc_wrap で個人秘密鍵(admin は署名鍵の種も)を包み、K_rc_auth の公開鍵を登録する。
            val rc = RecoveryCodeCodec.generate(random)
            val rcKeys = Kdf.deriveRecoveryKeys(rc, accountId)
            val recoveryWrap: ByteArray
            val recoveryAuthPk: ByteArray
            val rcDisplay: String
            try {
                recoveryWrap = RecoveryEnvelope.wrap(rcKeys.wrapKey, accountId, personal.secretKey, adminSeed, random)
                val rkp = Signer.keyPairFromSeed(rcKeys.authSeed)
                Wipe.wipe(rkp.secretKey)
                recoveryAuthPk = rkp.publicKey
                rcDisplay = RecoveryCodeCodec.encode(rc)
            } finally {
                rcKeys.wipe()
                Wipe.wipe(rc)
            }

            val did = Uuids.random(random).also { deviceId = it }
            val devicePk = deviceKeys.createKey(did)

            val req = RedeemRequest(
                memberId = accountId, displayName = name, personalPk = personal.publicKey, accountAuthPk = authKp.publicKey,
                kdfSalt = salt, kdfParams = kdfParams, eWrapPersonalSk = eWrap, adminSignWrap = adminWrap,
                deviceId = did, deviceName = dev, deviceSignPk = devicePk,
                personalVaultId = vaultId, vaultMetaBlob = meta, wrappedVk = wrappedVk,
                recoveryWrap = recoveryWrap, recoveryAuthPk = recoveryAuthPk,
            )
            val res = when (val r = session.connection.api.redeem(invite.token, req, DeviceRequestSigner(did, deviceKeys))) {
                is ApiResult.Failure -> return rollback(deviceId, personal.secretKey, adminSeed, mapRedeemError(r.error))
                is ApiResult.Ok -> r.value
            }
            if (res.memberId != accountId || res.deviceId != did) {
                return rollback(deviceId, personal.secretKey, adminSeed, OnboardingError.Api(ApiError.MalformedResponse("redeem の応答の ID が一致しない")))
            }
            val account = EnrolledAccount(
                memberId = accountId, deviceId = did, role = invite.role, status = res.status,
                personalPublicKey = personal.publicKey, personalSecretKey = personal.secretKey,
                adminSignSeed = adminSeed, trustedAdminSignPk = adminPk, personalVaultId = res.personalVaultId,
                serverUrl = invite.serverUrl, fingerprint = invite.fingerprint, serverId = invite.serverId,
            )
            val kit = RecoveryKit(invite.serverUrl, invite.fingerprint, invite.serverId, accountId, SecretKeyCodec.encode(session.secretKey), rcDisplay)
            return OnboardingResult.Ok(EnrollRegistration(account, kit))
        } catch (t: Throwable) {
            deviceId?.let { deviceKeys.remove(it) }
            Wipe.wipe(personal.secretKey)
            adminSeed?.let { Wipe.wipe(it) }
            throw t
        } finally {
            keys.wipe()
        }
    }

    private fun rollback(deviceId: String?, personalSk: ByteArray, adminSeed: ByteArray?, e: OnboardingError): OnboardingResult.Err {
        deviceId?.let { deviceKeys.remove(it) }
        Wipe.wipe(personalSk)
        adminSeed?.let { Wipe.wipe(it) }
        return fail(e)
    }

    private fun mapRedeemError(e: ApiError): OnboardingError = when {
        e is ApiError.Forbidden -> OnboardingError.InviteRejected
        e is ApiError.BadRequest && e.status == 409 ->
            if (e.code == "admin_exists") OnboardingError.AdminExists else OnboardingError.Conflict(e.code)
        else -> e.toOnboarding(CLIENT_PROTO)
    }

    companion object {
        /** 個人保管庫のメタの AD: `"GKX-VAULTMETA-v1" ‖ vaultId`(ASCII)。【仮定】設計に指定が無いため本タスクで定めた。 */
        internal fun vaultMetaAd(vaultId: String): ByteArray = ("GKX-VAULTMETA-v1" + vaultId).encodeToByteArray()
    }
}
