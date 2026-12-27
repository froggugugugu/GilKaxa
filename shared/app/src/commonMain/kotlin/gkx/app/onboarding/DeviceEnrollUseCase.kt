package gkx.app.onboarding

import gkx.app.common.Uuids
import gkx.app.common.b64
import gkx.app.device.DeviceKeyStoreException
import gkx.app.device.containsGuarded
import gkx.app.device.createKeyGuarded
import gkx.app.device.removeQuietly
import gkx.app.device.DeviceKeyVault
import gkx.crypto.Kdf
import gkx.crypto.KdfParams
import gkx.crypto.KeyEnvelope
import gkx.crypto.PasswordNormalizer
import gkx.crypto.RandomSource
import gkx.crypto.SecretKeyCodec
import gkx.crypto.SignedMessages
import gkx.crypto.Signer
import gkx.crypto.SystemRandom
import gkx.crypto.Wipe
import gkx.domain.KeyHierarchy
import gkx.sync.ApiError
import gkx.sync.ApiResult
import gkx.sync.CLIENT_PROTO
import gkx.platform.Clock
import gkx.platform.SystemClock

/**
 * 新端末の登録(FR-014 / A.4 の「新端末の登録」/ A-01 の管理者の新端末)。
 * 順序: 接続の固定(キットの URL・指紋) → 署名なしの challenge(ソルト・KDF パラメータを得る) → P と SK と返ったソルトで AK / authSeed 導出
 * → account_auth の署名で enroll-device → 返った E_wrap を復号して個人鍵を復元(管理者は admin_sign_wrap から署名鍵も復元)。
 */
class DeviceEnrollUseCase internal constructor(
    private val connector: ServerConnector,
    private val deviceKeys: DeviceKeyVault,
    private val random: RandomSource,
    /** サーバーが返した `kdf_params` を受け入れるか。本番は `KdfParams.isAcceptable`(テストだけが軽い値を通すために差し替える)。 */
    private val acceptKdf: (KdfParams) -> Boolean,
    /** 登録時刻(系統の下限 = 登録時刻 − 86400 秒。付録 B.3a)。 */
    private val clock: Clock = SystemClock,
) {
    constructor(connector: ServerConnector, deviceKeys: DeviceKeyVault, random: RandomSource = SystemRandom, clock: Clock = SystemClock) :
        this(connector, deviceKeys, random, KdfParams::isAcceptable, clock)

    /**
     * 信頼の起点(管理者の署名公開鍵。A.5)はキットの `ak`([KitConnectInfo.adminSignPk])。`trustedAdminSignPk` に入れて返す。
     * 管理者本人の新端末では、復元した署名鍵の公開鍵がキットの `ak` と一致することを確かめる。
     * @param expectedAdminSignPk 別の経路で既知なら渡す(キットの `ak` と違えば失敗)。
     */
    suspend fun enroll(
        kit: KitConnectInfo,
        secretKeyText: String,
        masterPassword: String,
        deviceName: String,
        expectedAdminSignPk: ByteArray? = null,
    ): OnboardingResult<EnrolledAccount> {
        val sk = SecretKeyCodec.decode(secretKeyText) ?: return fail(OnboardingError.InvalidSecretKey)
        val dev = deviceName.trim()
        if (dev.isEmpty() || dev.length > 100) {
            Wipe.wipe(sk)
            return fail(OnboardingError.InvalidInput("device_name"))
        }
        val pw = PasswordNormalizer.toKeyBytes(masterPassword)
        if (pw.isEmpty()) {
            Wipe.wipe(sk)
            return fail(OnboardingError.EmptyPassword)
        }
        try {
            val (conn, hello) = when (val r = establishWithHello(connector, kit.serverUrl, kit.fingerprint, kit.serverId)) {
                is OnboardingResult.Err -> return r
                is OnboardingResult.Ok -> r.value
            }
            try {
                return when (val r = doEnroll(conn, kit, sk, pw, dev, expectedAdminSignPk)) {
                    is OnboardingResult.Err -> r
                    is OnboardingResult.Ok -> OnboardingResult.Ok(r.value.withLineage(InitialRestoreLineage.from(hello, clock)))
                }
            } finally {
                conn.close()
            }
        } finally {
            Wipe.wipe(sk)
            Wipe.wipe(pw)
        }
    }

    private suspend fun doEnroll(
        conn: ServerConnection,
        kit: KitConnectInfo,
        sk: ByteArray,
        pw: ByteArray,
        deviceName: String,
        expectedAdminSignPk: ByteArray?,
    ): OnboardingResult<EnrolledAccount> {
        val ch = when (val r = conn.api.challenge(kit.memberId)) {
            is ApiResult.Failure -> return fail(r.error.toOnboarding(CLIENT_PROTO))
            is ApiResult.Ok -> r.value
        }
        if (expectedAdminSignPk != null && !expectedAdminSignPk.contentEquals(kit.adminSignPk)) {
            return fail(OnboardingError.CorruptedKeys("キットの管理者署名公開鍵が既知の値と一致しない"))
        }
        // 悪意のサーバーが巨大な値で端末を止める・弱い値へ格下げするのを、鍵導出の前に拒否する
        if (!acceptKdf(ch.kdfParams)) return fail(OnboardingError.KdfParamsOutOfRange(ch.kdfParams.opsLimit.toLong(), ch.kdfParams.memLimitBytes))
        val keys = Kdf.deriveAccountKeys(pw, sk, kit.memberId, ch.kdfSalt, ch.kdfParams)
        var deviceId: String? = null
        try {
            val deviceIdValue = Uuids.random(random).also { deviceId = it }
            val devicePk = deviceKeys.createKeyGuarded(deviceIdValue)
            val message = SignedMessages.enrollDevice(kit.memberId, ch.challengeB64, deviceIdValue, b64(devicePk))
            val sig = Signer.signWithSeed(message, keys.authSeed)

            val res = when (val r = conn.api.enrollDevice(kit.memberId, ch.challengeB64, b64(sig), deviceIdValue, deviceName, devicePk)) {
                is ApiResult.Failure -> return abort(deviceId, mapEnrollError(r.error))
                is ApiResult.Ok -> r.value
            }
            if (res.deviceId != deviceIdValue || res.member.id != kit.memberId) {
                return abort(deviceId, OnboardingError.Api(ApiError.MalformedResponse("enroll-device の応答の ID が一致しない")))
            }
            val personal = KeyHierarchy(random).unlockPersonalKeys(keys.wrapKey, kit.memberId, res.eWrapPersonalSk)
                ?: return abort(deviceId, OnboardingError.CorruptedKeys("E_wrap を開けない"))
            if (b64(personal.publicKey) != res.member.personalPkB64) {
                personal.wipe()
                return abort(deviceId, OnboardingError.CorruptedKeys("復元した個人鍵がメンバーの公開鍵と一致しない"))
            }
            val isAdmin = res.member.role == "admin"
            if (isAdmin != (res.adminSignWrap != null)) {
                personal.wipe()
                return abort(
                    deviceId,
                    OnboardingError.CorruptedKeys(if (isAdmin) "role=admin なのに admin_sign_wrap が無い" else "role=member なのに admin_sign_wrap がある"),
                )
            }
            var seed: ByteArray? = null
            if (res.adminSignWrap != null) {
                val s = KeyEnvelope.unwrapAdminSignSeed(keys.wrapKey, kit.memberId, res.adminSignWrap)
                if (s == null) {
                    personal.wipe()
                    return abort(deviceId, OnboardingError.CorruptedKeys("admin_sign_wrap を開けない"))
                }
                val kp = Signer.keyPairFromSeed(s)
                Wipe.wipe(kp.secretKey)
                if (!kit.adminSignPk.contentEquals(kp.publicKey)) {
                    Wipe.wipe(s)
                    personal.wipe()
                    return abort(deviceId, OnboardingError.CorruptedKeys("復元した管理者署名鍵が信頼する公開鍵と一致しない"))
                }
                seed = s
            }
            val adminPk = kit.adminSignPk.copyOf()
            val role = if (res.member.role == "admin") InviteRole.ADMIN else InviteRole.MEMBER
            return OnboardingResult.Ok(
                EnrolledAccount(
                    memberId = kit.memberId, deviceId = deviceIdValue, role = role, status = res.member.status,
                    personalPublicKey = personal.publicKey, personalSecretKey = personal.secretKey,
                    adminSignSeed = seed, trustedAdminSignPk = adminPk, personalVaultId = null,
                    serverUrl = kit.serverUrl, fingerprint = kit.fingerprint, serverId = kit.serverId,
                ),
            )
        } catch (e: DeviceKeyStoreException) {
            return abort(deviceId, OnboardingError.DeviceKeyUnavailable)
        } catch (t: Throwable) {
            deviceId?.let { deviceKeys.removeQuietly(it) }
            throw t
        } finally {
            keys.wipe()
        }
    }

    private fun abort(deviceId: String?, e: OnboardingError): OnboardingResult.Err {
        deviceId?.let { deviceKeys.removeQuietly(it) }
        return fail(e)
    }

    private fun mapEnrollError(e: ApiError): OnboardingError = when {
        e is ApiError.Unauthorized -> OnboardingError.WrongCredentials
        e is ApiError.Forbidden -> OnboardingError.MemberDisabled
        e is ApiError.BadRequest && e.status == 409 -> OnboardingError.Conflict(e.code)
        else -> e.toOnboarding(CLIENT_PROTO)
    }
}
