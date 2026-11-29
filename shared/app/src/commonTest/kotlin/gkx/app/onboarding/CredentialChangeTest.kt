package gkx.app.onboarding

import gkx.sync.obj
import gkx.sync.Json
import gkx.app.common.b64
import gkx.app.device.DeviceRequestSigner
import gkx.app.device.MemoryDeviceKeyVault
import gkx.crypto.Kdf
import gkx.crypto.KeyEnvelope
import gkx.crypto.PasswordNormalizer
import gkx.crypto.RecoveryCodeCodec
import gkx.crypto.RecoveryEnvelope
import gkx.crypto.SecretKeyCodec
import gkx.crypto.SignedMessages
import gkx.crypto.Signer
import gkx.sync.ApiError
import gkx.sync.ApiResult
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CredentialChangeTest {
    private val server = FakeServer()
    private val vault = MemoryDeviceKeyVault()
    private val oldPw = "old-password-1"
    private val newPw = "new-password-2 ✓"

    private fun uc() = testCredentialChange(server, vault)
    private fun <T> OnboardingResult<T>.ok(): T = (this as? OnboardingResult.Ok)?.value ?: error("失敗: $this")
    private fun <T> OnboardingResult<T>.err(): OnboardingError = (this as OnboardingResult.Err).error
    private fun puts() = server.requests.count { it.method == "PUT" }

    private fun unwrapWith(kit: RecoveryKit, pw: String): ByteArray? {
        val m = server.members.getValue(kit.accountId)
        val keys = Kdf.deriveAccountKeys(PasswordNormalizer.toKeyBytes(pw), SecretKeyCodec.decode(kit.secretKeyDisplay)!!, kit.accountId, m.kdfSalt, m.kdfParams)
        return KeyEnvelope.unwrapPersonalKey(keys.wrapKey, kit.accountId, m.eWrap)
    }

    @Test
    fun changePasswordProvesTheOldPasswordAndRewrapsEverything() = runSync<Unit> {
        val e = server.onboard(vault, "admin", oldPw)
        val m = server.members.getValue(e.kit.accountId)
        val oldWrap = m.eWrap.copyOf()
        val oldAuthPk = m.accountAuthPk.copyOf()
        val recoveryWrapBefore = m.recoveryWrap.copyOf()

        assertEquals(OnboardingResult.Ok(Unit), uc().changePassword(e.kit.connectInfo(), e.kit.secretKeyDisplay, e.account.deviceId, oldPw, newPw))
        assertEquals(1, puts())
        val body = Json.parse(server.requests.last { it.method == "PUT" }.body.decodeToString()).obj("b")
        assertNotNull(body["current_auth_sig"], "旧パスワードの証明が本文に付く")
        assertNull(body["recovery"], "パスワード変更では recovery を触らない")

        assertFalse(oldWrap.contentEquals(m.eWrap))
        assertFalse(oldAuthPk.contentEquals(m.accountAuthPk))
        assertContentEquals(recoveryWrapBefore, m.recoveryWrap)
        assertContentEquals(e.account.personalSecretKey, unwrapWith(e.kit, newPw))
        assertNull(unwrapWith(e.kit, oldPw))
        val keys = Kdf.deriveAccountKeys(PasswordNormalizer.toKeyBytes(newPw), SecretKeyCodec.decode(e.kit.secretKeyDisplay)!!, e.kit.accountId, m.kdfSalt, m.kdfParams)
        assertContentEquals(e.account.adminSignSeed, KeyEnvelope.unwrapAdminSignSeed(keys.wrapKey, e.kit.accountId, m.adminSignWrap!!))

        // 新パスワードで新端末登録でき、旧パスワードは通らない。キットの RC は今も使える
        val dev2 = MemoryDeviceKeyVault()
        val enroll = testDeviceEnroll(server, dev2)
        assertEquals(OnboardingError.WrongCredentials, enroll.enroll(e.kit.connectInfo(), e.kit.secretKeyDisplay, oldPw, "d").err())
        assertContentEquals(e.account.personalSecretKey, enroll.enroll(e.kit.connectInfo(), e.kit.secretKeyDisplay, newPw, "d").ok().personalSecretKey)
        val rec = RecoverUseCase(server, MemoryDeviceKeyVault(), kdfParams = FastKdf)
        assertContentEquals(e.account.personalSecretKey, rec.recover(e.kit.connectInfo(), e.kit.secretKeyDisplay, e.kit.recoveryCodeDisplay, "third-pw", "d3").ok().personalSecretKey)
    }

    @Test
    fun wrongCurrentPasswordOrSecretKeyChangesNothingAndSendsNoPut() = runSync<Unit> {
        val e = server.onboard(vault, "member", oldPw)
        val m = server.members.getValue(e.kit.accountId)
        val wrap = m.eWrap.copyOf()
        val i = e.kit.connectInfo()
        assertEquals(OnboardingError.WrongCredentials, uc().changePassword(i, e.kit.secretKeyDisplay, e.account.deviceId, "nope", newPw).err())
        assertEquals(OnboardingError.WrongCredentials, uc().changePassword(i, SecretKeyCodec.encode(ByteArray(16) { 8 }), e.account.deviceId, oldPw, newPw).err())
        assertEquals(OnboardingError.InvalidSecretKey, uc().changePassword(i, "zzz", e.account.deviceId, oldPw, newPw).err())
        assertEquals(OnboardingError.EmptyPassword, uc().changePassword(i, e.kit.secretKeyDisplay, e.account.deviceId, oldPw, "  ").err())
        assertEquals(OnboardingError.EmptyPassword, uc().changePassword(i, e.kit.secretKeyDisplay, e.account.deviceId, "", newPw).err())
        assertEquals(OnboardingError.InvalidInput("device_id"), uc().changePassword(i, e.kit.secretKeyDisplay, "unknown-device", oldPw, newPw).err())
        assertEquals(0, puts())
        assertContentEquals(wrap, m.eWrap)
        assertNotNull(unwrapWith(e.kit, oldPw))
    }

    @Test
    fun serverCurrentAuthInvalid403MapsToWrongCredentials() = runSync<Unit> {
        val e = server.onboard(vault, "member", oldPw)
        val m = server.members.getValue(e.kit.accountId)
        m.accountAuthPk = Signer.generate().publicKey // 端末側の復元は通るが、サーバーの旧鍵と署名が合わない
        assertEquals(
            OnboardingError.WrongCredentials,
            uc().changePassword(e.kit.connectInfo(), e.kit.secretKeyDisplay, e.account.deviceId, oldPw, newPw).err(),
        )
        assertEquals(1, puts())
    }

    @Test
    fun serverMemberDisabled403MapsToMemberDisabled() = runSync<Unit> {
        val e = server.onboard(vault, "member", oldPw)
        server.disabledMembers.add(e.kit.accountId)
        assertEquals(
            OnboardingError.MemberDisabled,
            uc().changePassword(e.kit.connectInfo(), e.kit.secretKeyDisplay, e.account.deviceId, oldPw, newPw).err(),
        )
    }

    @Test
    fun serverRejectsAChangeWithoutAValidProofOfTheOldPassword() = runSync<Unit> {
        val e = server.onboard(vault, "member", oldPw)
        val m = server.members.getValue(e.kit.accountId)
        val snapshot = m.eWrap.copyOf()
        val api = server.connect(e.kit.serverUrl, e.kit.spkiFingerprint).api
        val signer = DeviceRequestSigner(e.account.deviceId, vault)
        val sk = SecretKeyCodec.decode(e.kit.secretKeyDisplay)!!
        val oldKeys = Kdf.deriveAccountKeys(PasswordNormalizer.toKeyBytes(oldPw), sk, e.kit.accountId, m.kdfSalt, m.kdfParams)
        fun creds(tag: Int): NewCredentials {
            val newKeys = Kdf.deriveAccountKeys(PasswordNormalizer.toKeyBytes(newPw), sk, e.kit.accountId, ByteArray(16) { tag.toByte() }, FastKdf)
            return NewCredentials(
                ByteArray(16) { tag.toByte() }, FastKdf, Signer.keyPairFromSeed(newKeys.authSeed).publicKey,
                KeyEnvelope.wrapPersonalKey(newKeys.wrapKey, e.kit.accountId, e.account.personalSecretKey), null,
            )
        }
        val a = creds(1)
        val b = creds(2)
        fun sign(seed: ByteArray, c: NewCredentials) = b64(Signer.signWithSeed(SignedMessages.credentialsChange(e.kit.accountId, e.account.deviceId, c.canonical(), null), seed))
        suspend fun put(c: NewCredentials, sig: String) = api.updateCredentials(c, null, sig, signer)

        // 端末署名だけ(旧パスワードの証明なし)・署名なし相当・他の鍵の署名・新しい鍵の署名・別の資格情報に付け替えた署名は、どれも通らない
        assertIs<ApiResult.Failure>(put(a, b64(ByteArray(64))))
        assertIs<ApiResult.Failure>(put(a, sign(Signer.generate().secretKey.copyOf(32), a)))
        assertIs<ApiResult.Failure>(put(a, sign(Kdf.authSeed(Kdf.accountKey(Kdf.secretKeyX(e.kit.accountId, sk), ByteArray(32))), a)))
        assertIs<ApiResult.Failure>(put(b, sign(oldKeys.authSeed, a)), "署名は資格情報に束縛される")
        val r = put(a, b64(ByteArray(64)))
        assertEquals(ApiError.Forbidden("current_auth_invalid"), (r as ApiResult.Failure).error)
        assertContentEquals(snapshot, m.eWrap, "拒否された変更は反映されない")
        // 陽性対照: 正しい旧 AK の署名なら通る
        assertIs<ApiResult.Ok<*>>(put(a, sign(oldKeys.authSeed, a)))
        assertFalse(snapshot.contentEquals(m.eWrap))
    }

    @Test
    fun regenerateRecoveryCodeInvalidatesTheOldKitAndNeedsAFreshSaveConfirmation() = runSync<Unit> {
        val e = server.onboard(vault, "admin", oldPw)
        val m = server.members.getValue(e.kit.accountId)
        val oldRc = e.kit.recoveryCodeDisplay

        val newKit = uc().regenerateRecoveryCode(e.kit.connectInfo(), e.kit.secretKeyDisplay, e.account.deviceId, oldPw).ok()
        assertTrue(oldRc != newKit.recoveryCodeDisplay, "新しい RC")
        assertEquals(e.kit.secretKeyDisplay, newKit.secretKeyDisplay, "SK は同じ")
        assertEquals(e.kit.accountId, newKit.accountId)
        val body = Json.parse(server.requests.last { it.method == "PUT" }.body.decodeToString()).obj("b")
        assertNull(body["credentials"], "RC の作り直しでは資格情報を触らない")
        assertNotNull(body["recovery"])
        assertNotNull(body["current_auth_sig"])
        assertEquals(104, m.recoveryWrap.size)
        val rcKeys = Kdf.deriveRecoveryKeys(RecoveryCodeCodec.decode(newKit.recoveryCodeDisplay)!!, SecretKeyCodec.decode(newKit.secretKeyDisplay)!!, e.kit.accountId)
        assertContentEquals(Signer.keyPairFromSeed(rcKeys.authSeed).publicKey, m.recoveryAuthPk)
        val opened = RecoveryEnvelope.unwrap(rcKeys.wrapKey, e.kit.accountId, m.recoveryWrap)!!
        assertContentEquals(e.account.personalSecretKey, opened.personalSecretKey)
        assertContentEquals(e.account.adminSignSeed, opened.adminSignSeed)
        assertNotNull(unwrapWith(e.kit, oldPw), "パスワードは変わらない")

        // 新しいキットの保存確認(旧キットの RC では確認できない)
        val flow = KitSaveFlow(newKit)
        flow.markSaved(KitSaveMethod.PRINTED)
        flow.confirm(newKit.secretKeyDisplay, oldRc)
        assertFalse(flow.proceed(), "古い RC を入れても保存確認にならない")
        flow.confirm(newKit.secretKeyDisplay, newKit.recoveryCodeDisplay)
        assertTrue(flow.proceed())

        // 新しいキットで復旧でき、古いキットの RC では復旧できない
        val rec = RecoverUseCase(server, MemoryDeviceKeyVault(), kdfParams = FastKdf)
        assertEquals(OnboardingError.RecoveryFailed, rec.recover(e.kit.connectInfo(), e.kit.secretKeyDisplay, oldRc, newPw, "d").err())
        assertContentEquals(e.account.personalSecretKey, rec.recover(newKit.connectInfo(), newKit.secretKeyDisplay, newKit.recoveryCodeDisplay, newPw, "d").ok().personalSecretKey)
    }

    @Test
    fun regenerateRecoveryCodeNeedsTheCurrentPassword() = runSync<Unit> {
        val e = server.onboard(vault, "member", oldPw)
        assertEquals(OnboardingError.WrongCredentials, uc().regenerateRecoveryCode(e.kit.connectInfo(), e.kit.secretKeyDisplay, e.account.deviceId, "nope").err())
        assertEquals(0, puts())
        assertEquals(72, server.members.getValue(e.kit.accountId).recoveryWrap.size)
    }
}
