package gkx.app.onboarding

import gkx.app.device.MemoryDeviceKeyVault
import gkx.crypto.Kdf
import gkx.crypto.KeyEnvelope
import gkx.crypto.PasswordNormalizer
import gkx.crypto.SecretKeyCodec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class PasswordResetTest {
    private val server = FakeServer()
    private val vault = MemoryDeviceKeyVault()
    private val oldPw = "old-password-1"
    private val newPw = "new-password-2 ✓"
    private var portCalls = 0

    private class Enrolled(val account: EnrolledAccount, val kit: RecoveryKit)

    private suspend fun onboard(role: String, token: String): Enrolled {
        server.invites[token] = role
        val flow = OnboardingFlow(EnrollUseCase(server, vault, kdfParams = FastKdf))
        check(flow.scanInvite(inviteQr(role, token = token, ak = if (role == "member") ByteArray(32) { 3 } else null)) is OnboardingResult.Ok)
        check(flow.submitPassword("母", "iPhone", oldPw) is OnboardingResult.Ok)
        val kit = (flow.state as OnboardingState.SavingKit).save.kit
        flow.markKitSaved(KitSaveMethod.PRINTED); flow.confirmKit(kit.secretKeyDisplay); flow.next()
        return Enrolled(flow.account()!!, kit)
    }

    private fun usecase() = PasswordResetUseCase(server, vault, { u, s -> portCalls++; server.credentialPort.replaceCredentials(u, s) }, kdfParams = FastKdf)
    private fun info(kit: RecoveryKit) = RecoveryKit.parseConnectQr(kit.connectQrPayload())!!

    private fun unwrapWith(kit: RecoveryKit, pw: String): ByteArray? {
        val m = server.members.getValue(kit.accountId)
        val keys = Kdf.deriveAccountKeys(
            PasswordNormalizer.toKeyBytes(pw), SecretKeyCodec.decode(kit.secretKeyDisplay)!!, kit.accountId, m.kdfSalt, m.kdfParams,
        )
        return KeyEnvelope.unwrapPersonalKey(keys.wrapKey, kit.accountId, m.eWrap)
    }

    @Test
    fun kitPlusNewPasswordRewrapsEWrapAndAdminSignWrap() = runSync<Unit> {
        val e = onboard("admin", TOKEN)
        val m = server.members.getValue(e.kit.accountId)
        val oldWrap = m.eWrap.copyOf()
        val oldAuthPk = m.accountAuthPk.copyOf()
        val oldSalt = m.kdfSalt.copyOf()

        val r = usecase().reset(info(e.kit), e.kit.secretKeyDisplay, e.account.deviceId, newPw, ResetSource.CurrentPassword(oldPw))
        assertEquals(OnboardingResult.Ok(Unit), r)
        assertEquals(1, portCalls)

        assertFalse(oldWrap.contentEquals(m.eWrap), "E_wrap が作り直された")
        assertFalse(oldAuthPk.contentEquals(m.accountAuthPk), "account_auth_pk も新しい AK 由来に変わる")
        assertFalse(oldSalt.contentEquals(m.kdfSalt))
        assertContentEquals(e.account.personalSecretKey, unwrapWith(e.kit, newPw), "新パスワードで個人鍵が開く")
        assertNull(unwrapWith(e.kit, oldPw), "旧パスワードでは開かない")

        // 管理者署名鍵も新しい wrapKey で包み直される
        val keys = Kdf.deriveAccountKeys(
            PasswordNormalizer.toKeyBytes(newPw), SecretKeyCodec.decode(e.kit.secretKeyDisplay)!!, e.kit.accountId, m.kdfSalt, m.kdfParams,
        )
        assertContentEquals(e.account.adminSignSeed, KeyEnvelope.unwrapAdminSignSeed(keys.wrapKey, e.kit.accountId, m.adminSignWrap!!))

        // 新パスワードで新端末登録できる。旧パスワードは通らない
        val dev2 = MemoryDeviceKeyVault()
        val enroll = DeviceEnrollUseCase(server, dev2)
        assertEquals(OnboardingError.WrongCredentials, (enroll.enroll(info(e.kit), e.kit.secretKeyDisplay, oldPw, "d") as OnboardingResult.Err).error)
        val a = (enroll.enroll(info(e.kit), e.kit.secretKeyDisplay, newPw, "d") as OnboardingResult.Ok).value
        assertContentEquals(e.account.personalSecretKey, a.personalSecretKey)
        assertContentEquals(e.account.adminSignSeed, a.adminSignSeed)
    }

    @Test
    fun unlockedDeviceCanResetWithoutOldPassword() = runSync<Unit> {
        val e = onboard("member", "bWVtYmVyLXRva2VuLTAwMDAwMDAx")
        val r = usecase().reset(
            info(e.kit), e.kit.secretKeyDisplay, e.account.deviceId, newPw,
            ResetSource.UnlockedDevice(e.account.personalSecretKey.copyOf(), null),
        )
        assertEquals(OnboardingResult.Ok(Unit), r)
        assertContentEquals(e.account.personalSecretKey, unwrapWith(e.kit, newPw))
        assertNull(server.members.getValue(e.kit.accountId).adminSignWrap)
    }

    @Test
    fun wrongOldPasswordOrWrongSecretKeyChangesNothing() = runSync<Unit> {
        val e = onboard("admin", TOKEN)
        val m = server.members.getValue(e.kit.accountId)
        val wrap = m.eWrap.copyOf()
        val i = info(e.kit)
        assertEquals(OnboardingError.WrongCredentials,
            (usecase().reset(i, e.kit.secretKeyDisplay, e.account.deviceId, newPw, ResetSource.CurrentPassword("nope")) as OnboardingResult.Err).error)
        val otherSk = SecretKeyCodec.encode(ByteArray(16) { 8 })
        assertEquals(OnboardingError.WrongCredentials,
            (usecase().reset(i, otherSk, e.account.deviceId, newPw, ResetSource.CurrentPassword(oldPw)) as OnboardingResult.Err).error)
        assertEquals(OnboardingError.InvalidSecretKey,
            (usecase().reset(i, "zzz", e.account.deviceId, newPw, ResetSource.CurrentPassword(oldPw)) as OnboardingResult.Err).error)
        assertEquals(OnboardingError.EmptyPassword,
            (usecase().reset(i, e.kit.secretKeyDisplay, e.account.deviceId, "  ", ResetSource.CurrentPassword(oldPw)) as OnboardingResult.Err).error)
        assertEquals(OnboardingError.InvalidInput("device_id"),
            (usecase().reset(i, e.kit.secretKeyDisplay, "unknown-device", newPw, ResetSource.CurrentPassword(oldPw)) as OnboardingResult.Err).error)
        assertEquals(0, portCalls)
        assertContentEquals(wrap, m.eWrap)
        assertNotNull(unwrapWith(e.kit, oldPw), "旧パスワードは今も有効")
    }

    @Test
    fun unlockedDeviceWithWrongPersonalKeyIsRejected() = runSync<Unit> {
        val e = onboard("member", "bWVtYmVyLXRva2VuLTAwMDAwMDAx")
        val r = usecase().reset(info(e.kit), e.kit.secretKeyDisplay, e.account.deviceId, newPw, ResetSource.UnlockedDevice(ByteArray(32) { 4 }, null))
        assertEquals(true, (r as OnboardingResult.Err).error is OnboardingError.CorruptedKeys)
        assertEquals(0, portCalls)
    }
}
