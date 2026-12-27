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
import gkx.crypto.RecoveryCodeCodec
import gkx.crypto.RecoveryEnvelope
import gkx.crypto.RecoveryPayload
import gkx.crypto.SealedBox
import gkx.crypto.SecretKeyCodec
import gkx.crypto.SignedMessages
import gkx.crypto.Signer
import gkx.crypto.SystemRandom
import gkx.crypto.Wipe
import gkx.sync.ApiError
import gkx.sync.ApiResult
import gkx.sync.CLIENT_PROTO
import gkx.platform.Clock
import gkx.platform.SystemClock

/**
 * マスターパスワードの忘却からの復旧(FR-009 / FR-014。ARCH 付録 A.4「マスターパスワードの忘却からの復旧」)。
 * キット(SK + 復旧コード RC)と**新しい**マスターパスワードだけで、旧パスワードも既存の端末も要らない。
 *
 * 1. キットの接続情報で接続を固定(`hello`) → 署名なしの `recovery-challenge`(challenge と `recovery_wrap`)。
 * 2. RC と SK から `K_rcsk_wrap`、RC から `K_rc_auth`(A.2a。ADR-016)→ `recovery_wrap` を開いて個人秘密鍵(管理者は署名鍵の種も)。
 *    **開けなければここで中止**(以降は何も送らない)。RC の誤りも、別のキットの SK もここで止まる。
 * 3. 新しいソルトで新しい AK(既存の SK + 新パスワード)→ 新しい `E_wrap`(管理者は `admin_sign_wrap` も)と `account_auth` の鍵。
 * 4. 新しい端末鍵を作り、`K_rc_auth` で署名して `recover`(署名は新しい資格情報のハッシュを束縛する)。
 *
 * RC の誤り・SK の誤り(チェック文字は合うが別のキットの値)・未知のメンバー・署名不正はすべて [OnboardingError.RecoveryFailed] の 1 種類(区別できない)。
 * サーバーへ送るのは公開鍵・暗号文・署名・ソルト等だけで、SK / RC / AK / パスワードは含まれない。
 * RC は端末に保存しない(この関数の中でゼロ化する)。
 */
class RecoverUseCase(
    private val connector: ServerConnector,
    private val deviceKeys: DeviceKeyVault,
    private val random: RandomSource = SystemRandom,
    private val kdfParams: KdfParams = KdfParams.DEFAULT,
    /** 復旧時刻(系統の下限 = 復旧時刻 − 86400 秒。付録 B.3a)。 */
    private val clock: Clock = SystemClock,
) {
    /**
     * 信頼の起点(管理者の署名公開鍵。A.5)はキットの `ak`([KitConnectInfo.adminSignPk])。`trustedAdminSignPk` に入れて返す。
     * 管理者本人の復旧では、復元した署名鍵の公開鍵がキットの `ak` と一致することを確かめる。
     * @param expectedAdminSignPk 別の経路で既知なら渡す(キットの `ak` と違えば失敗)。
     * 成功すると [EnrolledAccount](新端末として登録済み)を返す。受け取った側が保管して `wipe()` する。
     */
    suspend fun recover(
        kit: KitConnectInfo,
        secretKeyText: String,
        recoveryCodeText: String,
        newPassword: String,
        deviceName: String,
        expectedAdminSignPk: ByteArray? = null,
    ): OnboardingResult<EnrolledAccount> {
        val sk = SecretKeyCodec.decode(secretKeyText) ?: return fail(OnboardingError.InvalidSecretKey)
        val rc = RecoveryCodeCodec.decode(recoveryCodeText)
        if (rc == null) {
            Wipe.wipe(sk)
            return fail(OnboardingError.InvalidRecoveryCode)
        }
        val dev = deviceName.trim()
        val pw = PasswordNormalizer.toKeyBytes(newPassword)
        try {
            if (dev.isEmpty() || dev.length > 100) return fail(OnboardingError.InvalidInput("device_name"))
            if (pw.isEmpty()) return fail(OnboardingError.EmptyPassword)
            // 復旧は同期を使わない: サーバーが復元されて宣言が無い(RestorePending)間でも成功し、サーバーの系統をそのまま採用する
            val (conn, hello) = when (val r = establishWithHello(connector, kit.serverUrl, kit.fingerprint, kit.serverId)) {
                is OnboardingResult.Err -> return r
                is OnboardingResult.Ok -> r.value
            }
            try {
                return when (val r = doRecover(conn, kit, sk, rc, pw, dev, expectedAdminSignPk)) {
                    is OnboardingResult.Err -> r
                    is OnboardingResult.Ok -> OnboardingResult.Ok(r.value.withLineage(InitialRestoreLineage.from(hello, clock)))
                }
            } finally {
                conn.close()
            }
        } finally {
            Wipe.wipe(sk)
            Wipe.wipe(rc)
            Wipe.wipe(pw)
        }
    }

    private suspend fun doRecover(
        conn: ServerConnection,
        kit: KitConnectInfo,
        sk: ByteArray,
        rc: ByteArray,
        pw: ByteArray,
        deviceName: String,
        expectedAdminSignPk: ByteArray?,
    ): OnboardingResult<EnrolledAccount> {
        val ch = when (val r = conn.api.recoveryChallenge(kit.memberId)) {
            is ApiResult.Failure -> return fail(mapRecoverError(r.error))
            is ApiResult.Ok -> r.value
        }
        val rcKeys = Kdf.deriveRecoveryKeys(rc, sk, kit.memberId)
        var payload: RecoveryPayload? = null
        var deviceId: String? = null
        var handedOver = false
        try {
            // RC が違う・SK が別のキットのもの・メンバーが未知(サーバーの偽の recovery_wrap)なら開けない。ここで中止し、サーバーには何も送らない。
            val opened = RecoveryEnvelope.unwrap(rcKeys.wrapKey, kit.memberId, ch.recoveryWrap) ?: return fail(OnboardingError.RecoveryFailed)
            payload = opened
            val personalSk = opened.personalSecretKey
            val adminSeed = opened.adminSignSeed
            if (expectedAdminSignPk != null && !expectedAdminSignPk.contentEquals(kit.adminSignPk)) {
                return fail(OnboardingError.CorruptedKeys("キットの管理者署名公開鍵が既知の値と一致しない"))
            }
            val adminPk = kit.adminSignPk.copyOf()
            if (adminSeed != null) {
                val kp = Signer.keyPairFromSeed(adminSeed)
                Wipe.wipe(kp.secretKey)
                if (!adminPk.contentEquals(kp.publicKey)) {
                    return fail(OnboardingError.CorruptedKeys("復元した管理者署名鍵が信頼する公開鍵と一致しない"))
                }
            }

            val salt = random.nextBytes(Kdf.SALT_BYTES)
            val keys = Kdf.deriveAccountKeys(pw, sk, kit.memberId, salt, kdfParams)
            val credentials = try {
                val authKp = Signer.keyPairFromSeed(keys.authSeed)
                Wipe.wipe(authKp.secretKey)
                NewCredentials(
                    kdfSalt = salt,
                    kdfParams = kdfParams,
                    accountAuthPk = authKp.publicKey,
                    eWrapPersonalSk = KeyEnvelope.wrapPersonalKey(keys.wrapKey, kit.memberId, personalSk, random),
                    adminSignWrap = adminSeed?.let { KeyEnvelope.wrapAdminSignSeed(keys.wrapKey, kit.memberId, it, random) },
                )
            } finally {
                keys.wipe()
            }

            val did = Uuids.random(random).also { deviceId = it }
            val devicePk = deviceKeys.createKeyGuarded(did)
            val message = SignedMessages.recover(kit.memberId, ch.challengeB64, did, b64(devicePk), credentials.canonical())
            val sig = Signer.signWithSeed(message, rcKeys.authSeed)

            val res = when (val r = conn.api.recover(kit.memberId, ch.challengeB64, b64(sig), did, deviceName, devicePk, credentials)) {
                is ApiResult.Failure -> return abort(deviceId, mapRecoverError(r.error))
                is ApiResult.Ok -> r.value
            }
            if (res.deviceId != did || res.member.id != kit.memberId) {
                return abort(deviceId, OnboardingError.Api(ApiError.MalformedResponse("recover の応答の ID が一致しない")))
            }
            val personalPk = SealedBox.publicKeyOf(personalSk)
            if (b64(personalPk) != res.member.personalPkB64) {
                return abort(deviceId, OnboardingError.CorruptedKeys("復元した個人鍵がメンバーの公開鍵と一致しない"))
            }
            val isAdmin = res.member.role == "admin"
            if (isAdmin != (adminSeed != null)) {
                return abort(
                    deviceId,
                    OnboardingError.CorruptedKeys(if (isAdmin) "role=admin なのに管理者署名鍵が復元できない" else "role=member なのに管理者署名鍵がある"),
                )
            }
            handedOver = true
            val role = if (isAdmin) InviteRole.ADMIN else InviteRole.MEMBER
            return OnboardingResult.Ok(
                EnrolledAccount(
                    memberId = kit.memberId, deviceId = did, role = role, status = res.member.status,
                    personalPublicKey = personalPk, personalSecretKey = personalSk,
                    adminSignSeed = adminSeed, trustedAdminSignPk = adminPk, personalVaultId = null,
                    serverUrl = kit.serverUrl, fingerprint = kit.fingerprint, serverId = kit.serverId,
                ),
            )
        } catch (e: DeviceKeyStoreException) {
            return abort(deviceId, OnboardingError.DeviceKeyUnavailable)
        } catch (t: Throwable) {
            deviceId?.let { deviceKeys.removeQuietly(it) }
            throw t
        } finally {
            rcKeys.wipe()
            if (!handedOver) payload?.wipe()
        }
    }

    private fun abort(deviceId: String?, e: OnboardingError): OnboardingResult.Err {
        deviceId?.let { deviceKeys.removeQuietly(it) }
        return fail(e)
    }

    /** 401(未知のメンバー・署名不正・チャレンジの期限切れ / 使用済み)は 1 種類。403 は署名が通った者だけが見る(無効なメンバー)。 */
    private fun mapRecoverError(e: ApiError): OnboardingError = when {
        e is ApiError.Unauthorized -> OnboardingError.RecoveryFailed
        e is ApiError.Forbidden -> OnboardingError.MemberDisabled
        e is ApiError.BadRequest && e.status == 409 -> OnboardingError.Conflict(e.code)
        else -> e.toOnboarding(CLIENT_PROTO)
    }
}
