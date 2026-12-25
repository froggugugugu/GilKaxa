package gkx.app.onboarding

import gkx.app.common.Uuids
import gkx.app.common.b64
import gkx.app.device.DeviceKeyStoreException
import gkx.app.device.containsGuarded
import gkx.app.device.createKeyGuarded
import gkx.app.device.removeQuietly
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
import gkx.domain.PersonalKeys
import gkx.sync.ApiError
import gkx.sync.ApiResult
import gkx.sync.CLIENT_PROTO
import gkx.sync.HelloInfo
import gkx.platform.Clock
import gkx.platform.SystemClock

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
    /**
     * サーバーの系統の識別子と下限(付録 B.3a)。端末の DB を開いたら同期の前に [InitialRestoreLineage.applyTo] する。
     * hello に `restore_id` が無かった(契約外)場合だけ null。
     */
    val restoreLineage: InitialRestoreLineage? = null,
) {
    fun wipe() {
        Wipe.wipe(personalSecretKey)
        adminSignSeed?.let { Wipe.wipe(it) }
    }
}

/** 鍵の所有はそのまま(写さない)で、系統の保存値だけを付けた [EnrolledAccount]。 */
internal fun EnrolledAccount.withLineage(lineage: InitialRestoreLineage?): EnrolledAccount = EnrolledAccount(
    memberId, deviceId, role, status, personalPublicKey, personalSecretKey, adminSignSeed, trustedAdminSignPk,
    personalVaultId, serverUrl, fingerprint, serverId, lineage,
)

/**
 * 応答を失った登録(redeem)の保留分。サーバーに登録済みかもしれないので、鍵と送信した要求をそのまま保持する
 * (同じ要求を送り直せる。作り直すと別のアカウントになる)。[wipe] は登録しないと確定したときだけ呼ぶ。
 */
internal class PendingRegistration(
    val request: RedeemRequest,
    val personal: PersonalKeys,
    val adminSeed: ByteArray?,
    val adminPk: ByteArray,
    val recoveryCodeDisplay: String,
) {
    fun wipe() {
        personal.wipe()
        adminSeed?.let { Wipe.wipe(it) }
    }
}

/**
 * 接続済みの導入セッション(QR 読み取り後)。SK はここで生成され、[close] でゼロ化される。
 * [registrationUnconfirmed] が true の間は、応答を失った登録を保留している([EnrollUseCase.resume] で確かめる)。
 * その状態で [close] すると保留分の鍵もゼロ化する(登録済みだった場合、そのアカウントは誰も開けなくなる。UI は警告すること)。
 */
class EnrollSession internal constructor(
    val invite: InviteQr,
    internal val connection: ServerConnection,
    internal val secretKey: ByteArray,
    internal val hello: HelloInfo? = null,
) {
    internal var pending: PendingRegistration? = null

    val registrationUnconfirmed: Boolean get() = pending != null

    fun close() {
        Wipe.wipe(secretKey)
        pending?.wipe()
        pending = null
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
 *
 * redeem の応答を失ったとき(通信エラー・タイムアウト・5xx)は鍵を捨てない: サーバーは招待を消費済みかもしれず、
 * 捨てると「登録済みだが誰も鍵を持たない」(初代管理者なら管理者不在)になる。端末署名付きの `/v1/me` で成否を確かめ、
 * 確かめられなければ [OnboardingError.RegistrationUnconfirmed] を返して保留する([resume])。
 */
class EnrollUseCase(
    private val connector: ServerConnector,
    private val deviceKeys: DeviceKeyVault,
    private val random: RandomSource = SystemRandom,
    private val kdfParams: KdfParams = KdfParams.DEFAULT,
    /** 導入時刻(系統の下限 = 導入時刻 − 86400 秒。付録 B.3a)。 */
    private val clock: Clock = SystemClock,
) {
    /** QR を解析し、接続(指紋)を固定して hello で規約・server_id を確認し、SK を生成する。 */
    suspend fun connect(qrText: String): OnboardingResult<EnrollSession> {
        val qr = when (val p = InviteQrParser.parse(qrText)) {
            is InviteQrResult.Invalid -> return fail(OnboardingError.InvalidInvite(p.reason))
            is InviteQrResult.Ok -> p.qr
        }
        val (conn, hello) = when (val r = establishWithHello(connector, qr.serverUrl, qr.fingerprint, qr.serverId)) {
            is OnboardingResult.Err -> return r
            is OnboardingResult.Ok -> r.value
        }
        return OnboardingResult.Ok(EnrollSession(qr, conn, SecretKeyCodec.generate(random), hello))
    }

    /**
     * マスターパスワードを受けて鍵を導出・生成し、redeem する。成功したらキットを返す(保存確認は [KitSaveFlow])。
     * 保留中の登録がある([EnrollSession.registrationUnconfirmed])ときは何もせず [OnboardingError.RegistrationUnconfirmed]
     * (入力し直したパスワードで別の鍵を作らない。[resume] を使う)。
     */
    suspend fun register(
        session: EnrollSession,
        displayName: String,
        deviceName: String,
        masterPassword: String,
    ): OnboardingResult<EnrollRegistration> {
        if (session.pending != null) return fail(OnboardingError.RegistrationUnconfirmed)
        val name = displayName.trim()
        if (name.isEmpty() || name.length > 100) return fail(OnboardingError.InvalidInput("display_name"))
        val dev = deviceName.trim()
        if (dev.isEmpty() || dev.length > 100) return fail(OnboardingError.InvalidInput("device_name"))
        val pw = PasswordNormalizer.toKeyBytes(masterPassword)
        if (pw.isEmpty()) return fail(OnboardingError.EmptyPassword)

        val prepared = try {
            prepare(session, name, dev, pw)
        } catch (e: DeviceKeyStoreException) {
            return fail(OnboardingError.DeviceKeyUnavailable) // 作りかけの鍵は prepare が捨てた。サーバーへは何も送っていない
        } finally {
            Wipe.wipe(pw)
        }
        return when (val r = session.connection.api.redeem(session.invite.token, prepared.request, signerFor(prepared))) {
            is ApiResult.Ok -> finishRedeem(session, prepared, r.value)
            is ApiResult.Failure ->
                if (r.error.outcomeUnknown()) {
                    // 応答を失った: 鍵を保持したまま、登録できたかを確かめる
                    session.pending = prepared
                    confirm(session, prepared, resend = false)
                } else {
                    discard(prepared, mapRedeemError(r.error))
                }
        }
    }

    /**
     * 保留中の登録の成否を確かめて続行する。登録済みなら成功、未登録なら同じ要求(同じ鍵・同じ ID)を送り直す。
     * まだ確かめられなければ [OnboardingError.RegistrationUnconfirmed](保留のまま。あとでもう一度呼べる)。
     * 登録されないと確定した失敗(招待が無効など)では、鍵を捨ててその失敗を返す。
     */
    suspend fun resume(session: EnrollSession): OnboardingResult<EnrollRegistration> {
        val p = session.pending ?: return fail(OnboardingError.InvalidInput("state"))
        return confirm(session, p, resend = true)
    }

    private fun signerFor(p: PendingRegistration) = DeviceRequestSigner(p.request.deviceId, deviceKeys)

    /** 鍵・ID・要求を作る。失敗(例外)なら作りかけの鍵と端末鍵を残さない。パスワードのゼロ化は呼び出し側。 */
    private fun prepare(session: EnrollSession, name: String, dev: String, pw: ByteArray): PendingRegistration {
        val invite = session.invite
        val accountId = Uuids.random(random)
        val salt = random.nextBytes(Kdf.SALT_BYTES)
        val keys = Kdf.deriveAccountKeys(pw, session.secretKey, accountId, salt, kdfParams)
        var personal: PersonalKeys? = null
        var adminSeed: ByteArray? = null
        var deviceId: String? = null
        try {
            val hierarchy = KeyHierarchy(random)
            val (personalKeys, eWrap) = hierarchy.createPersonalKeys(keys.wrapKey, accountId)
            personal = personalKeys
            val authKp = Signer.keyPairFromSeed(keys.authSeed)
            Wipe.wipe(authKp.secretKey)

            var adminWrap: ByteArray? = null
            val adminPk: ByteArray
            if (invite.role == InviteRole.ADMIN) {
                val seed = random.nextBytes(Signer.SEED_BYTES)
                adminSeed = seed
                val kp = Signer.keyPairFromSeed(seed)
                Wipe.wipe(kp.secretKey)
                adminPk = kp.publicKey
                adminWrap = KeyEnvelope.wrapAdminSignSeed(keys.wrapKey, accountId, seed, random)
            } else {
                // member 招待は ak 必須(InviteQrParser が保証する)。信頼の起点としてキットにも載せる
                adminPk = checkNotNull(invite.adminSignPk) { "member 招待に ak が無い" }
            }

            // 個人保管庫: VK を本人の personal_pk で seal。meta は VK で暗号化(Q-13。AD 形式は【仮定】)。
            val vaultId = Uuids.random(random)
            val vk = hierarchy.newVaultKey()
            val wrappedVk: ByteArray
            val meta: ByteArray
            try {
                wrappedVk = hierarchy.wrapVaultKey(vk, personalKeys.publicKey)
                meta = Aead.seal(vk.bytes, "{\"name\":\"個人\"}".encodeToByteArray(), vaultMetaAd(vaultId), random)
            } finally {
                vk.wipe()
            }

            // 復旧コード RC(A.2a): SK とは別の乱数。RC と SK から導いた K_rcsk_wrap で個人秘密鍵(admin は署名鍵の種も)を包み(ADR-016)、
            // K_rc_auth(RC だけから)の公開鍵を登録する。
            val rc = RecoveryCodeCodec.generate(random)
            val recoveryWrap: ByteArray
            val recoveryAuthPk: ByteArray
            val rcDisplay: String
            try {
                val rcKeys = Kdf.deriveRecoveryKeys(rc, session.secretKey, accountId)
                try {
                    recoveryWrap = RecoveryEnvelope.wrap(rcKeys.wrapKey, accountId, personalKeys.secretKey, adminSeed, random)
                    val rkp = Signer.keyPairFromSeed(rcKeys.authSeed)
                    Wipe.wipe(rkp.secretKey)
                    recoveryAuthPk = rkp.publicKey
                    rcDisplay = RecoveryCodeCodec.encode(rc)
                } finally {
                    rcKeys.wipe()
                }
            } finally {
                Wipe.wipe(rc)
            }

            val did = Uuids.random(random).also { deviceId = it }
            val devicePk = deviceKeys.createKeyGuarded(did)
            val req = RedeemRequest(
                memberId = accountId, displayName = name, personalPk = personalKeys.publicKey, accountAuthPk = authKp.publicKey,
                kdfSalt = salt, kdfParams = kdfParams, eWrapPersonalSk = eWrap, adminSignWrap = adminWrap,
                deviceId = did, deviceName = dev, deviceSignPk = devicePk,
                personalVaultId = vaultId, vaultMetaBlob = meta, wrappedVk = wrappedVk,
                recoveryWrap = recoveryWrap, recoveryAuthPk = recoveryAuthPk,
            )
            return PendingRegistration(req, personalKeys, adminSeed, adminPk, rcDisplay)
        } catch (t: Throwable) {
            deviceId?.let { deviceKeys.removeQuietly(it) }
            personal?.wipe()
            adminSeed?.let { Wipe.wipe(it) }
            throw t
        } finally {
            keys.wipe() // AK・wrapKey・authSeed は成功・失敗にかかわらず残さない
        }
    }

    private fun wire(role: InviteRole) = if (role == InviteRole.ADMIN) "admin" else "member"

    /** redeem の応答を送信値と照合して完了する。食い違えば(サーバーの不正・不具合)鍵を捨てて失敗。 */
    private fun finishRedeem(session: EnrollSession, p: PendingRegistration, res: RedeemResult): OnboardingResult<EnrollRegistration> {
        val req = p.request
        if (res.memberId != req.memberId || res.deviceId != req.deviceId) {
            return discard(session, p, OnboardingError.Api(ApiError.MalformedResponse("redeem の応答の ID が一致しない")))
        }
        if (res.role != wire(session.invite.role)) {
            return discard(session, p, OnboardingError.Api(ApiError.MalformedResponse("redeem の応答の role が招待と一致しない")))
        }
        if (res.personalVaultId != req.personalVaultId) {
            return discard(session, p, OnboardingError.Api(ApiError.MalformedResponse("redeem の応答の personal_vault_id が送信値と一致しない")))
        }
        return complete(session, p, res.status)
    }

    private fun complete(session: EnrollSession, p: PendingRegistration, status: String): OnboardingResult<EnrollRegistration> {
        val invite = session.invite
        val req = p.request
        session.pending = null // 鍵の所有は EnrolledAccount へ移る
        val account = EnrolledAccount(
            memberId = req.memberId, deviceId = req.deviceId, role = invite.role, status = status,
            personalPublicKey = p.personal.publicKey, personalSecretKey = p.personal.secretKey,
            adminSignSeed = p.adminSeed, trustedAdminSignPk = p.adminPk, personalVaultId = req.personalVaultId,
            serverUrl = invite.serverUrl, fingerprint = invite.fingerprint, serverId = invite.serverId,
            restoreLineage = session.hello?.let { InitialRestoreLineage.from(it, clock) },
        )
        val kit = RecoveryKit(
            invite.serverUrl, invite.fingerprint, invite.serverId, req.memberId,
            SecretKeyCodec.encode(session.secretKey), p.recoveryCodeDisplay, p.adminPk,
        )
        return OnboardingResult.Ok(EnrollRegistration(account, kit))
    }

    /**
     * 登録できたかを端末署名付きの `/v1/me` で確かめる。
     * - 登録済み(自分の公開鍵・role と一致) → 完了。
     * - 未登録(401: その端末をサーバーが知らない) → [resend] なら同じ要求を送り直す。そうでなければ保留のまま。
     * - 確かめられない(通信失敗など) → 保留のまま [OnboardingError.RegistrationUnconfirmed]。
     */
    private suspend fun confirm(session: EnrollSession, p: PendingRegistration, resend: Boolean): OnboardingResult<EnrollRegistration> {
        when (val me = session.connection.api.me(signerFor(p))) {
            is ApiResult.Ok -> return registered(session, p, me.value)
            is ApiResult.Failure -> if (me.error !is ApiError.Unauthorized) return fail(OnboardingError.RegistrationUnconfirmed)
        }
        if (!resend) return fail(OnboardingError.RegistrationUnconfirmed)
        return when (val r = session.connection.api.redeem(session.invite.token, p.request, signerFor(p))) {
            is ApiResult.Ok -> finishRedeem(session, p, r.value)
            is ApiResult.Failure -> when {
                r.error.outcomeUnknown() -> fail(OnboardingError.RegistrationUnconfirmed)
                else -> {
                    // 「招待が無効」「ID が既にある」は、先に送った要求が届いていた場合にも起きる。もう一度確かめてから決める
                    when (val again = session.connection.api.me(signerFor(p))) {
                        is ApiResult.Ok -> registered(session, p, again.value)
                        is ApiResult.Failure ->
                            if (again.error is ApiError.Unauthorized) discard(session, p, mapRedeemError(r.error))
                            else fail(OnboardingError.RegistrationUnconfirmed)
                    }
                }
            }
        }
    }

    private fun registered(session: EnrollSession, p: PendingRegistration, me: MeInfo): OnboardingResult<EnrollRegistration> {
        val ok = me.member.id == p.request.memberId && me.member.personalPkB64 == b64(p.personal.publicKey) &&
            me.member.role == wire(session.invite.role)
        if (!ok) return discard(session, p, OnboardingError.Api(ApiError.MalformedResponse("/v1/me の応答が登録内容と一致しない")))
        return complete(session, p, me.member.status)
    }

    /** 登録されないと確定した: 端末鍵と作った鍵を捨てる。 */
    private fun discard(p: PendingRegistration, e: OnboardingError): OnboardingResult.Err {
        deviceKeys.removeQuietly(p.request.deviceId)
        p.wipe()
        return fail(e)
    }

    private fun discard(session: EnrollSession, p: PendingRegistration, e: OnboardingError): OnboardingResult.Err {
        session.pending = null
        return discard(p, e)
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

/** 要求がサーバーで処理されたか分からない失敗(応答の喪失・タイムアウト・5xx)。 */
internal fun ApiError.outcomeUnknown(): Boolean = this is ApiError.Network || this is ApiError.Server
