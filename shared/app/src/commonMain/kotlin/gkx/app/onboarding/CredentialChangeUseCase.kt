package gkx.app.onboarding

import gkx.app.device.DeviceKeyVault
import gkx.app.device.DeviceRequestSigner
import gkx.crypto.Kdf
import gkx.crypto.KdfParams
import gkx.crypto.KeyEnvelope
import gkx.crypto.PasswordNormalizer
import gkx.crypto.RandomSource
import gkx.crypto.RecoveryCodeCodec
import gkx.crypto.RecoveryEnvelope
import gkx.crypto.SealedBox
import gkx.crypto.SecretKeyCodec
import gkx.crypto.SignedMessages
import gkx.crypto.Signer
import gkx.crypto.SystemRandom
import gkx.crypto.Wipe
import gkx.sync.ApiResult
import gkx.sync.CLIENT_PROTO
import gkx.sync.RequestSigner

/**
 * 旧パスワードを知っている人の資格情報の変更(ARCH A.4): パスワード変更と、復旧コード RC の作り直し。どちらも `PUT /v1/me/credentials`。
 *
 * 旧パスワードの証明が必須: 端末署名に加え、本文の `current_auth_sig`(旧 AK から導く `account_auth` 鍵の署名。
 * 対象は `SignedMessages.credentialsChange`)を付ける。旧パスワードがない(忘れた)人は [RecoverUseCase] を使う。
 * 「解錠済みの端末だけで変更する」経路は無い(旧 PasswordResetUseCase の `ResetSource.UnlockedDevice` は廃止)。
 */
class CredentialChangeUseCase(
    private val connector: ServerConnector,
    private val deviceKeys: DeviceKeyVault,
    private val random: RandomSource = SystemRandom,
    private val kdfParams: KdfParams = KdfParams.DEFAULT,
) {
    /** 現在のパスワードと SK から旧 AK を作り、新しいパスワードの資格情報に置き換える。個人秘密鍵と保管庫の鍵は変わらない。 */
    suspend fun changePassword(
        kit: KitConnectInfo,
        secretKeyText: String,
        deviceId: String,
        currentPassword: String,
        newPassword: String,
    ): OnboardingResult<Unit> = withCurrent(kit, secretKeyText, deviceId, currentPassword, newPassword) { cur, sk, newPw, signer, conn ->
        val salt = random.nextBytes(Kdf.SALT_BYTES)
        val keys = Kdf.deriveAccountKeys(newPw!!, sk, kit.memberId, salt, kdfParams)
        try {
            val authKp = Signer.keyPairFromSeed(keys.authSeed)
            Wipe.wipe(authKp.secretKey)
            val credentials = NewCredentials(
                kdfSalt = salt,
                kdfParams = kdfParams,
                accountAuthPk = authKp.publicKey,
                eWrapPersonalSk = KeyEnvelope.wrapPersonalKey(keys.wrapKey, kit.memberId, cur.personalSk, random),
                adminSignWrap = cur.adminSeed?.let { KeyEnvelope.wrapAdminSignSeed(keys.wrapKey, kit.memberId, it, random) },
            )
            val msg = SignedMessages.credentialsChange(kit.memberId, deviceId, credentials.canonical(), null)
            val sig = Signer.signWithSeed(msg, cur.oldAuthSeed)
            when (val r = conn.api.updateCredentials(credentials, null, b64(sig), signer)) {
                is ApiResult.Failure -> fail(r.error.toChange())
                is ApiResult.Ok -> OnboardingResult.Ok(Unit)
            }
        } finally {
            keys.wipe()
        }
    }

    /**
     * 復旧コード RC を作り直す(古いキットの RC は使えなくなる)。新しい RC を載せた [RecoveryKit](SK は同じ)を返す。
     * 呼び出し側は続けて [KitSaveFlow] で保存確認に進む(確認前にキットを捨てると、古い RC は無効・新しい RC は未保存になる)。
     */
    suspend fun regenerateRecoveryCode(
        kit: KitConnectInfo,
        secretKeyText: String,
        deviceId: String,
        currentPassword: String,
    ): OnboardingResult<RecoveryKit> = withCurrent(kit, secretKeyText, deviceId, currentPassword, null) { cur, sk, _, signer, conn ->
        val rc = RecoveryCodeCodec.generate(random)
        val rcKeys = Kdf.deriveRecoveryKeys(rc, kit.memberId)
        try {
            val kp = Signer.keyPairFromSeed(rcKeys.authSeed)
            Wipe.wipe(kp.secretKey)
            val recovery = NewRecovery(
                RecoveryEnvelope.wrap(rcKeys.wrapKey, kit.memberId, cur.personalSk, cur.adminSeed, random),
                kp.publicKey,
            )
            val msg = SignedMessages.credentialsChange(kit.memberId, deviceId, null, recovery.canonical())
            val sig = Signer.signWithSeed(msg, cur.oldAuthSeed)
            when (val r = conn.api.updateCredentials(null, recovery, b64(sig), signer)) {
                is ApiResult.Failure -> fail(r.error.toChange())
                is ApiResult.Ok -> OnboardingResult.Ok(
                    RecoveryKit(kit.serverUrl, kit.fingerprint, kit.serverId, kit.memberId, SecretKeyCodec.encode(sk), RecoveryCodeCodec.encode(rc)),
                )
            }
        } finally {
            rcKeys.wipe()
            Wipe.wipe(rc)
        }
    }

    private class Current(val personalSk: ByteArray, val adminSeed: ByteArray?, val oldAuthSeed: ByteArray) {
        fun wipe() {
            Wipe.wipe(personalSk)
            adminSeed?.let { Wipe.wipe(it) }
            Wipe.wipe(oldAuthSeed)
        }
    }

    /** 共通: 入力検証 → 接続 → `/v1/me` → 旧 AK で E_wrap を開く(開けなければ [OnboardingError.WrongCredentials]。何も送らない)。 */
    private suspend fun <T> withCurrent(
        kit: KitConnectInfo,
        secretKeyText: String,
        deviceId: String,
        currentPassword: String,
        newPassword: String?,
        body: suspend (Current, ByteArray, ByteArray?, RequestSigner, ServerConnection) -> OnboardingResult<T>,
    ): OnboardingResult<T> {
        val sk = SecretKeyCodec.decode(secretKeyText) ?: return fail(OnboardingError.InvalidSecretKey)
        val oldPw = PasswordNormalizer.toKeyBytes(currentPassword)
        val newPw = newPassword?.let { PasswordNormalizer.toKeyBytes(it) }
        try {
            if (oldPw.isEmpty() || (newPassword != null && newPw!!.isEmpty())) return fail(OnboardingError.EmptyPassword)
            if (!deviceKeys.contains(deviceId)) return fail(OnboardingError.InvalidInput("device_id"))
            val conn = when (val r = establish(connector, kit.serverUrl, kit.fingerprint, kit.serverId)) {
                is OnboardingResult.Err -> return r
                is OnboardingResult.Ok -> r.value
            }
            try {
                val signer = DeviceRequestSigner(deviceId, deviceKeys)
                val me = when (val r = conn.api.me(signer)) {
                    is ApiResult.Failure -> return fail(r.error.toOnboarding(CLIENT_PROTO))
                    is ApiResult.Ok -> r.value
                }
                if (me.member.id != kit.memberId) return fail(OnboardingError.InvalidInput("member_id"))
                val oldKeys = try {
                    Kdf.deriveAccountKeys(oldPw, sk, kit.memberId, me.kdfSalt, me.kdfParams)
                } catch (e: IllegalStateException) {
                    return fail(OnboardingError.Network("鍵の導出に失敗: ${e.message}"))
                }
                val cur: Current
                try {
                    val personal = KeyEnvelope.unwrapPersonalKey(oldKeys.wrapKey, kit.memberId, me.eWrapPersonalSk)
                        ?: return fail(OnboardingError.WrongCredentials)
                    val admin = me.adminSignWrap?.let {
                        KeyEnvelope.unwrapAdminSignSeed(oldKeys.wrapKey, kit.memberId, it)
                            ?: run { Wipe.wipe(personal); return fail(OnboardingError.CorruptedKeys("admin_sign_wrap を開けない")) }
                    }
                    if (b64(SealedBox.publicKeyOf(personal)) != me.member.personalPkB64) {
                        Wipe.wipe(personal)
                        admin?.let { Wipe.wipe(it) }
                        return fail(OnboardingError.CorruptedKeys("復元した個人鍵がメンバーの公開鍵と一致しない"))
                    }
                    cur = Current(personal, admin, oldKeys.authSeed.copyOf())
                } finally {
                    oldKeys.wipe()
                }
                try {
                    return body(cur, sk, newPw, signer, conn)
                } finally {
                    cur.wipe()
                }
            } finally {
                conn.close()
            }
        } finally {
            Wipe.wipe(sk)
            Wipe.wipe(oldPw)
            newPw?.let { Wipe.wipe(it) }
        }
    }

    /**
     * `PUT /v1/me/credentials` の失敗(契約: 403 `current_auth_invalid` が旧パスワードの証明の失敗、403 `member_disabled` がメンバー無効)。
     * 401 は端末署名の失敗(`bad_signature` / `device_revoked` など)で旧パスワードとは無関係なので [OnboardingError.Api] にする。
     */
    private fun gkx.sync.ApiError.toChange(): OnboardingError = when {
        this is gkx.sync.ApiError.Forbidden && code == "current_auth_invalid" -> OnboardingError.WrongCredentials
        this is gkx.sync.ApiError.Forbidden && code == "member_disabled" -> OnboardingError.MemberDisabled
        else -> toOnboarding(CLIENT_PROTO)
    }
}
