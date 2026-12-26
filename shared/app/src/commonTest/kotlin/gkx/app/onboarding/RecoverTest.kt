package gkx.app.onboarding

import gkx.sync.str
import gkx.sync.obj
import gkx.sync.Json
import gkx.app.common.b64
import gkx.app.device.MemoryDeviceKeyVault
import gkx.crypto.Kdf
import gkx.crypto.KeyEnvelope
import gkx.crypto.PasswordNormalizer
import gkx.crypto.RecoveryCodeCodec
import gkx.crypto.SecretKeyCodec
import gkx.crypto.Signer
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** FR-009 / FR-014: キット(SK + RC)と新しいパスワードだけで、旧パスワードも端末もない状態から復旧する。 */
class RecoverTest {
    private val server = FakeServer()
    private val oldPw = "old-password-1"
    private val newPw = "new-password-2 ✓"
    private val ak = ByteArray(32) { 3 }

    private fun recoverUc(v: gkx.app.device.DeviceKeyVault) = RecoverUseCase(server, v, kdfParams = FastKdf)
    private fun enrollUc(v: gkx.app.device.DeviceKeyVault) = testDeviceEnroll(server, v)
    private fun <T> OnboardingResult<T>.ok(): T = (this as? OnboardingResult.Ok)?.value ?: error("失敗: $this")
    private fun <T> OnboardingResult<T>.err(): OnboardingError = (this as OnboardingResult.Err).error

    private fun unwrapWith(kit: RecoveryKit, pw: String): ByteArray? {
        val m = server.members.getValue(kit.accountId)
        val keys = Kdf.deriveAccountKeys(PasswordNormalizer.toKeyBytes(pw), SecretKeyCodec.decode(kit.secretKeyDisplay)!!, kit.accountId, m.kdfSalt, m.kdfParams)
        return KeyEnvelope.unwrapPersonalKey(keys.wrapKey, kit.accountId, m.eWrap)
    }

    @Test
    fun adminRecoversWithKitAndNewPasswordOnly() = runSync<Unit> {
        val e = server.onboard(MemoryDeviceKeyVault(), "admin", oldPw)
        val m = server.members.getValue(e.kit.accountId)
        val oldAuthPk = m.accountAuthPk.copyOf()
        val oldSalt = m.kdfSalt.copyOf()
        val recoveryWrapBefore = m.recoveryWrap.copyOf()
        val before = server.requests.size

        // 旧パスワード・旧端末は一切使わない(新しい空の保管先)
        val fresh = RecordingVault()
        val a = recoverUc(fresh).recover(e.kit.connectInfo(), e.kit.secretKeyDisplay, e.kit.recoveryCodeDisplay, newPw, "新しい iPhone").ok()

        assertContentEquals(e.account.personalSecretKey, a.personalSecretKey, "個人鍵が復元される")
        assertContentEquals(e.account.adminSignSeed, a.adminSignSeed, "管理者署名鍵の種も復元される")
        assertContentEquals(Signer.keyPairFromSeed(e.account.adminSignSeed!!).publicKey, a.trustedAdminSignPk)
        assertEquals(InviteRole.ADMIN, a.role)
        assertTrue(fresh.contains(a.deviceId))
        assertTrue(server.devices.containsKey(a.deviceId), "新端末として登録された")
        assertEquals(listOf("/v1/hello", "/v1/auth/recovery-challenge", "/v1/auth/recover"), server.requests.drop(before).map { it.path })

        // 資格情報が新しい AK 由来に置き換わる。recovery_wrap は変わらない(同じキットが使い続けられる)
        assertFalse(oldAuthPk.contentEquals(m.accountAuthPk))
        assertFalse(oldSalt.contentEquals(m.kdfSalt))
        assertContentEquals(recoveryWrapBefore, m.recoveryWrap)
        assertContentEquals(e.account.personalSecretKey, unwrapWith(e.kit, newPw))
        assertNull(unwrapWith(e.kit, oldPw), "旧パスワードでは開かない")

        // 復旧後は新しいパスワードで新端末登録が通り、旧パスワードでは通らない
        val dev = MemoryDeviceKeyVault()
        assertEquals(OnboardingError.WrongCredentials, enrollUc(dev).enroll(e.kit.connectInfo(), e.kit.secretKeyDisplay, oldPw, "d").err())
        val b = enrollUc(dev).enroll(e.kit.connectInfo(), e.kit.secretKeyDisplay, newPw, "d").ok()
        assertContentEquals(e.account.personalSecretKey, b.personalSecretKey)
        assertContentEquals(e.account.adminSignSeed, b.adminSignSeed)

        // 同じキットでもう一度復旧できる(RC は変わらない)
        val again = recoverUc(MemoryDeviceKeyVault()).recover(e.kit.connectInfo(), e.kit.secretKeyDisplay, e.kit.recoveryCodeDisplay, "third-password", "d3").ok()
        assertContentEquals(e.account.personalSecretKey, again.personalSecretKey)
    }

    @Test
    fun memberRecoversAndKeepsTrustAnchorFromInvite() = runSync<Unit> {
        val e = server.onboard(MemoryDeviceKeyVault(), "member", oldPw)
        val a = recoverUc(MemoryDeviceKeyVault()).recover(e.kit.connectInfo(), e.kit.secretKeyDisplay, e.kit.recoveryCodeDisplay, newPw, "d", expectedAdminSignPk = ak).ok()
        assertEquals(InviteRole.MEMBER, a.role)
        assertNull(a.adminSignSeed)
        assertContentEquals(ak, a.trustedAdminSignPk)
        assertEquals("pending", a.status)
        assertContentEquals(e.account.personalSecretKey, a.personalSecretKey)
        assertNull(server.members.getValue(e.kit.accountId).adminSignWrap)
        assertEquals(72, server.members.getValue(e.kit.accountId).recoveryWrap.size)
    }

    @Test
    fun noSecretsAreSentOrPersisted_withPositiveControl() = runSync<Unit> {
        val enrollVault = RecordingVault()
        val e = server.onboard(enrollVault, "admin", oldPw)
        val before = server.requests.size
        val fresh = RecordingVault()
        val a = recoverUc(fresh).recover(e.kit.connectInfo(), e.kit.secretKeyDisplay, e.kit.recoveryCodeDisplay, newPw, "d").ok()

        val sk = SecretKeyCodec.decode(e.kit.secretKeyDisplay)!!
        val rc = RecoveryCodeCodec.decode(e.kit.recoveryCodeDisplay)!!
        val m = server.members.getValue(e.kit.accountId)
        val newKeys = Kdf.deriveAccountKeys(PasswordNormalizer.toKeyBytes(newPw), sk, e.kit.accountId, m.kdfSalt, m.kdfParams)
        val rcKeys = Kdf.deriveRecoveryKeys(rc, sk, e.kit.accountId)
        val secrets = mapOf(
            "SK" to sk, "RC" to rc, "新パスワード" to newPw.encodeToByteArray(), "旧パスワード" to oldPw.encodeToByteArray(),
            "新 AK" to newKeys.ak, "新 wrapKey" to newKeys.wrapKey, "新 authSeed" to newKeys.authSeed,
            "RCm" to rcKeys.master, "K_rcsk_wrap" to rcKeys.wrapKey, "K_rc_wrap" to Kdf.recoveryWrapKey(rcKeys.master), "K_rc_auth" to rcKeys.authSeed,
            "personal_sk" to a.personalSecretKey, "admin_seed" to a.adminSignSeed!!,
            "SK表記" to e.kit.secretKeyDisplay.encodeToByteArray(), "RC表記" to e.kit.recoveryCodeDisplay.encodeToByteArray(),
            "RC表記(ハイフン無し)" to e.kit.recoveryCodeDisplay.replace("-", "").encodeToByteArray(),
        )
        fun forms(s: ByteArray) = listOf("raw" to s, "base64" to b64(s).encodeToByteArray(), "hex" to hexOf(s).encodeToByteArray())
        val recoverReqs = server.requests.drop(before)
        // 陽性対照: 検査が働くこと(新しい account_auth_pk と署名は recover の本文に載る)
        val body = recoverReqs.last { it.path == "/v1/auth/recover" }
        assertTrue(contains(body.wireBytes(), b64(m.accountAuthPk).encodeToByteArray()))
        assertTrue(contains(body.wireBytes(), b64(m.eWrap).encodeToByteArray()))
        assertTrue(contains(recoverReqs.first { it.path == "/v1/auth/recovery-challenge" }.wireBytes(), e.kit.accountId.encodeToByteArray()))
        for (req in recoverReqs) for ((name, s) in secrets) for ((form, needle) in forms(s)) {
            assertFalse(contains(req.wireBytes(), needle), "$name($form) が ${req.method} ${req.path} に含まれている")
        }
        // 端末鍵の保管先の口(createKey / sign の引数)にも渡らない。導入時の保管先にも RC は渡っていない
        for (vault in listOf(fresh, enrollVault)) for (arg in vault.arguments) {
            for ((name, s) in secrets.filterKeys { it in setOf("SK", "RC", "RCm", "K_rc_wrap", "K_rcsk_wrap", "K_rc_auth", "新パスワード", "旧パスワード") }) {
                assertFalse(contains(arg, s), "$name が DeviceKeyVault に渡った")
            }
        }
        assertTrue(fresh.arguments.isNotEmpty() || enrollVault.arguments.isNotEmpty())
        // 導入時の redeem にも RC / 導出鍵は含まれない
        for (req in server.requests.take(before)) for ((name, s) in secrets.filterKeys { it in setOf("RC", "RC表記", "RCm", "K_rc_wrap", "K_rcsk_wrap", "K_rc_auth") }) {
            for ((form, needle) in forms(s)) assertFalse(contains(req.wireBytes(), needle), "$name($form) が導入時の ${req.path} に含まれている")
        }
    }

    @Test
    fun wrongRecoveryCodeAndUnknownMemberAreIndistinguishableAndSendNothingBeyondTheChallenge() = runSync<Unit> {
        val e = server.onboard(MemoryDeviceKeyVault(), "member", oldPw)
        val snapshot = server.members.getValue(e.kit.accountId).let { Triple(it.eWrap.copyOf(), it.kdfSalt.copyOf(), it.accountAuthPk.copyOf()) }
        val otherRc = RecoveryCodeCodec.encode(ByteArray(16) { 0x42 })

        fun run(kitInfo: KitConnectInfo, rcText: String): Pair<OnboardingError, List<String>> {
            val before = server.requests.size
            val r = runSync { recoverUc(MemoryDeviceKeyVault()).recover(kitInfo, e.kit.secretKeyDisplay, rcText, newPw, "d") }
            return r.err() to server.requests.drop(before).map { it.method + " " + it.path }
        }

        val wrong = run(e.kit.connectInfo(), otherRc)
        val unknown = run(e.kit.connectInfo().copy(memberId = "99999999-2222-4333-8444-555555555555"), e.kit.recoveryCodeDisplay)
        assertEquals(OnboardingError.RecoveryFailed, wrong.first)
        assertEquals(wrong.first, unknown.first, "RC の誤りと未知のメンバーでエラーを区別できない")
        assertEquals(wrong.second, unknown.second, "ネットワーク上の振る舞いも同じ(recover は送らない)")
        assertEquals(listOf("GET /v1/hello", "POST /v1/auth/recovery-challenge"), wrong.second)

        // サーバー側の署名不正(401)も同じエラー。端末鍵は巻き戻る
        server.members.getValue(e.kit.accountId).recoveryAuthPk = Signer.generate().publicKey
        val before = server.requests.size
        val vault = MemoryDeviceKeyVault()
        val rejected = recoverUc(vault).recover(e.kit.connectInfo(), e.kit.secretKeyDisplay, e.kit.recoveryCodeDisplay, newPw, "d")
        assertEquals(OnboardingError.RecoveryFailed, rejected.err(), "署名不正 401 も同じ 1 種類")
        val devId = Json.parse(server.requests.drop(before).last { it.path == "/v1/auth/recover" }.body.decodeToString()).obj("b")["device"].obj("d").str("id")
        assertFalse(vault.contains(devId), "失敗した端末鍵は残さない")
        assertFalse(server.devices.containsKey(devId))

        val m = server.members.getValue(e.kit.accountId)
        assertContentEquals(snapshot.first, m.eWrap)
        assertContentEquals(snapshot.second, m.kdfSalt)
        assertContentEquals(snapshot.third, m.accountAuthPk)
        assertNotNull(unwrapWith(e.kit, oldPw), "旧パスワードは今も有効")
    }

    /**
     * 別のキットの SK(チェック文字は合う)では復旧できない(ADR-016)。recovery_wrap の鍵は RC と SK の両方から導くため、
     * ここで止まり recover は送らない。資格情報は変わらず、正しい SK のキットでは今までどおり解錠・復旧できる。
     */
    @Test
    fun anotherKitsSecretKeyIsRejectedBeforeRecoverAndChangesNothing() = runSync<Unit> {
        val mine = server.onboard(MemoryDeviceKeyVault(), "member", oldPw)
        val other = server.onboard(MemoryDeviceKeyVault(), "member", "other-password-3")
        assertTrue(mine.kit.secretKeyDisplay != other.kit.secretKeyDisplay)
        val m = server.members.getValue(mine.kit.accountId)
        val snapshot = Triple(m.eWrap.copyOf(), m.kdfSalt.copyOf(), m.accountAuthPk.copyOf())

        val before = server.requests.size
        val vault = MemoryDeviceKeyVault()
        val r = recoverUc(vault).recover(mine.kit.connectInfo(), other.kit.secretKeyDisplay, mine.kit.recoveryCodeDisplay, newPw, "d")
        assertEquals(OnboardingError.RecoveryFailed, r.err(), "RC の誤りと同じ 1 種類")
        assertEquals(listOf("GET /v1/hello", "POST /v1/auth/recovery-challenge"), server.requests.drop(before).map { it.method + " " + it.path })
        assertContentEquals(snapshot.first, m.eWrap)
        assertContentEquals(snapshot.second, m.kdfSalt)
        assertContentEquals(snapshot.third, m.accountAuthPk)
        assertNotNull(unwrapWith(mine.kit, oldPw), "自分のキットの SK と旧パスワードは今も有効")

        // 正しい SK なら復旧できる
        recoverUc(MemoryDeviceKeyVault()).recover(mine.kit.connectInfo(), mine.kit.secretKeyDisplay, mine.kit.recoveryCodeDisplay, newPw, "d2").ok()
        assertNotNull(unwrapWith(mine.kit, newPw))
    }

    @Test
    fun malformedInputsAreRejectedBeforeAnyNetwork() = runSync<Unit> {
        val e = server.onboard(MemoryDeviceKeyVault(), "member", oldPw)
        val before = server.requests.size
        val uc = recoverUc(MemoryDeviceKeyVault())
        val info = e.kit.connectInfo()
        assertEquals(OnboardingError.InvalidSecretKey, uc.recover(info, "zzz", e.kit.recoveryCodeDisplay, newPw, "d").err())
        assertEquals(OnboardingError.InvalidRecoveryCode, uc.recover(info, e.kit.secretKeyDisplay, "zzz", newPw, "d").err())
        val flipped = e.kit.recoveryCodeDisplay.let { it.dropLast(1) + (if (it.last() == '0') '1' else '0') }
        assertEquals(OnboardingError.InvalidRecoveryCode, uc.recover(info, e.kit.secretKeyDisplay, flipped, newPw, "d").err(), "チェック記号で入力ミスを検出")
        assertEquals(OnboardingError.EmptyPassword, uc.recover(info, e.kit.secretKeyDisplay, e.kit.recoveryCodeDisplay, "  ", "d").err())
        assertEquals(OnboardingError.InvalidInput("device_name"), uc.recover(info, e.kit.secretKeyDisplay, e.kit.recoveryCodeDisplay, newPw, " ").err())
        assertEquals(before, server.requests.size, "不正入力ではサーバーに何も送らない")
    }

    @Test
    fun disabledMemberAndServerMismatchAndPinFailureSurface() = runSync<Unit> {
        val e = server.onboard(MemoryDeviceKeyVault(), "member", oldPw)
        server.disabledMembers += e.kit.accountId
        assertEquals(OnboardingError.MemberDisabled, recoverUc(MemoryDeviceKeyVault()).recover(e.kit.connectInfo(), e.kit.secretKeyDisplay, e.kit.recoveryCodeDisplay, newPw, "d").err())
        val wrongServer = e.kit.connectInfo().copy(serverId = "other")
        assertIs<OnboardingError.ServerIdMismatch>(recoverUc(MemoryDeviceKeyVault()).recover(wrongServer, e.kit.secretKeyDisplay, e.kit.recoveryCodeDisplay, newPw, "d").err())
        assertEquals("https://gk.example.ts.net/" to FP, server.connectedTo, "キットの URL と指紋で接続を固定する")
    }
}
