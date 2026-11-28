package gkx.app.onboarding

import gkx.app.device.MemoryDeviceKeyVault
import gkx.crypto.Signer
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DeviceEnrollTest {
    private val server = FakeServer()
    private val password = "pässwörd  one"
    private val vault1 = MemoryDeviceKeyVault()
    private val vault2 = MemoryDeviceKeyVault()

    private class Enrolled(val account: EnrolledAccount, val kit: RecoveryKit)

    private suspend fun onboard(role: String, token: String, pw: String = password, ak: ByteArray? = null): Enrolled {
        server.invites[token] = role
        val flow = OnboardingFlow(EnrollUseCase(server, vault1, kdfParams = FastKdf))
        check(flow.scanInvite(inviteQr(role, token = token, ak = ak)) is OnboardingResult.Ok)
        check(flow.submitPassword("母", "iPhone", pw) is OnboardingResult.Ok)
        val kit = (flow.state as OnboardingState.SavingKit).save.kit
        flow.markKitSaved(KitSaveMethod.PRINTED); flow.confirmKit(kit.secretKeyDisplay, kit.recoveryCodeDisplay); flow.next()
        return Enrolled(flow.account()!!, kit)
    }

    private fun connectInfo(kit: RecoveryKit) = RecoveryKit.parseConnectQr(kit.connectQrPayload())!!
    private fun use() = DeviceEnrollUseCase(server, vault2)

    @Test
    fun adminNewDeviceRestoresPersonalAndAdminSigningKeys() = runSync<Unit> {
        val e = onboard("admin", TOKEN)
        val before = server.requests.size
        val r = use().enroll(connectInfo(e.kit), e.kit.secretKeyDisplay, password, "新しい iPhone")
        val a = (r as OnboardingResult.Ok).value
        assertContentEquals(e.account.personalSecretKey, a.personalSecretKey)
        assertContentEquals(e.account.personalPublicKey, a.personalPublicKey)
        assertContentEquals(e.account.adminSignSeed, a.adminSignSeed, "A-01: 管理者署名鍵が復元される")
        assertContentEquals(Signer.keyPairFromSeed(a.adminSignSeed!!).publicKey, a.trustedAdminSignPk)
        assertEquals(InviteRole.ADMIN, a.role)
        assertNotEquals(e.account.deviceId, a.deviceId)
        assertTrue(vault2.contains(a.deviceId))
        assertTrue(server.devices.containsKey(a.deviceId))

        // 順序: 署名なしの challenge → enroll-device(どちらも端末署名ヘッダなし、X-GK-Proto あり)
        val sent = server.requests.drop(before).filter { it.path != "/v1/hello" }
        assertEquals(listOf("/v1/auth/challenge", "/v1/auth/enroll-device"), sent.map { it.path })
        for (q in sent) {
            assertFalse(q.headers.containsKey("X-GK-Sig"))
            assertEquals("1", q.headers["X-GK-Proto"])
        }
    }

    @Test
    fun memberNewDeviceHasNoAdminKeyAndExpectedAdminKeyIsChecked() = runSync<Unit> {
        val ak = ByteArray(32) { 9 }
        val e = onboard("member", "bWVtYmVyLXRva2VuLTAwMDAwMDAx", ak = ak)
        val a = (use().enroll(connectInfo(e.kit), e.kit.secretKeyDisplay, password, "iPad", expectedAdminSignPk = ak) as OnboardingResult.Ok).value
        assertNull(a.adminSignSeed)
        assertContentEquals(ak, a.trustedAdminSignPk)
        assertContentEquals(e.account.personalSecretKey, a.personalSecretKey)
    }

    @Test
    fun adminRestoredKeyMustMatchTheTrustedPublicKey() = runSync<Unit> {
        val e = onboard("admin", TOKEN)
        val r = use().enroll(connectInfo(e.kit), e.kit.secretKeyDisplay, password, "iPad", expectedAdminSignPk = ByteArray(32) { 1 })
        assertTrue((r as OnboardingResult.Err).error is OnboardingError.CorruptedKeys)
        assertEquals(false, server.devices.values.isEmpty())
    }

    @Test
    fun wrongPasswordOrSecretKeyFailsWithoutLeavingDeviceKey() = runSync<Unit> {
        val e = onboard("admin", TOKEN)
        val info = connectInfo(e.kit)
        val devicesBefore = server.devices.size
        assertEquals(OnboardingError.WrongCredentials, (use().enroll(info, e.kit.secretKeyDisplay, "wrong", "d") as OnboardingResult.Err).error)
        val otherSk = gkx.crypto.SecretKeyCodec.encode(ByteArray(16) { 5 })
        assertEquals(OnboardingError.WrongCredentials, (use().enroll(info, otherSk, password, "d") as OnboardingResult.Err).error)
        assertEquals(OnboardingError.InvalidSecretKey, (use().enroll(info, "ABCDE-FGHIJ", password, "d") as OnboardingResult.Err).error)
        assertEquals(OnboardingError.EmptyPassword, (use().enroll(info, e.kit.secretKeyDisplay, " ", "d") as OnboardingResult.Err).error)
        assertEquals(devicesBefore, server.devices.size, "失敗では端末が登録されない")
        // 失敗時に端末鍵を残さない(vault2 にはなにも無い)
        for (d in server.devices.keys) assertFalse(vault2.contains(d))
        // 未知のメンバー ID も同じ失敗(列挙できない)
        val unknown = info.copy(memberId = "99999999-2222-4333-8444-555555555555")
        assertEquals(OnboardingError.WrongCredentials, (use().enroll(unknown, e.kit.secretKeyDisplay, password, "d") as OnboardingResult.Err).error)
    }

    @Test
    fun disabledMemberAndPinnedMismatchServer() = runSync<Unit> {
        val e = onboard("admin", TOKEN)
        server.disabledMembers += e.account.memberId
        assertEquals(OnboardingError.MemberDisabled, (use().enroll(connectInfo(e.kit), e.kit.secretKeyDisplay, password, "d") as OnboardingResult.Err).error)
        server.serverId = "other"
        assertEquals(
            OnboardingError.ServerIdMismatch("srv-1", "other"),
            (use().enroll(connectInfo(e.kit), e.kit.secretKeyDisplay, password, "d") as OnboardingResult.Err).error,
        )
    }
}
