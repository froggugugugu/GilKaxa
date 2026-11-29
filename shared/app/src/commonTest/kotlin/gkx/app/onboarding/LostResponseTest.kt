package gkx.app.onboarding

import gkx.app.device.MemoryDeviceKeyVault
import gkx.crypto.Kdf
import gkx.crypto.KdfParams
import gkx.crypto.RecoveryCodeCodec
import gkx.crypto.RecoveryEnvelope
import gkx.crypto.SecretKeyCodec
import gkx.crypto.Signer
import gkx.sync.ApiError
import gkx.sync.HttpResponseData
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 段 2(導入・復旧): 応答の喪失で鍵を失わない / サーバーの応答を信用しすぎない。 */
class LostResponseTest {
    private val server = FakeServer()
    private val vault = MemoryDeviceKeyVault()
    private val password = "correct horse battery staple"
    private val newPw = "another password 2"

    private fun <T> OnboardingResult<T>.ok(): T = (this as? OnboardingResult.Ok)?.value ?: error("失敗: $this")
    private fun <T> OnboardingResult<T>.err(): OnboardingError = (this as OnboardingResult.Err).error

    private suspend fun connected(role: String = "admin", ak: ByteArray? = null): OnboardingFlow {
        val token = if (role == "admin") TOKEN else MEMBER_TOKEN
        server.invites[token] = role
        val f = OnboardingFlow(EnrollUseCase(server, vault, kdfParams = FastKdf))
        f.scanInvite(inviteQr(role, token = token, ak = ak)).ok()
        return f
    }

    private fun isRedeem(r: RecordedRequest) = r.path.endsWith("/redeem")

    private fun finishKit(f: OnboardingFlow): Onboarded {
        val kit = (f.state as OnboardingState.SavingKit).save.kit
        f.markKitSaved(KitSaveMethod.PRINTED)
        f.confirmKit(kit.secretKeyDisplay, kit.recoveryCodeDisplay)
        check(f.next())
        return Onboarded(f.account()!!, kit)
    }

    // ---- 8: redeem の応答を失っても鍵を捨てない ----

    @Test
    fun lostRedeemResponseIsConfirmedByMeAndRegistrationContinues() = runSync<Unit> {
        val f = connected()
        server.loseResponse = ::isRedeem
        f.submitPassword("母", "iPhone", password).ok() // 応答は失ったが、/v1/me で登録済みと分かる
        assertIs<OnboardingState.SavingKit>(f.state)
        assertEquals(1, server.members.size)
        val e = finishKit(f)
        assertTrue(vault.contains(e.account.deviceId), "端末鍵を保持している")
        // 保持した鍵が本物であること: キットとパスワードで新端末登録すると同じ個人鍵が復元される
        server.loseResponse = null
        val again = testDeviceEnroll(server, MemoryDeviceKeyVault()).enroll(e.kit.connectInfo(), e.kit.secretKeyDisplay, password, "d2").ok()
        assertContentEquals(e.account.personalSecretKey, again.personalSecretKey)
        assertContentEquals(e.account.adminSignSeed, again.adminSignSeed, "初代管理者の署名鍵も失われない")
    }

    @Test
    fun whenOutcomeCannotBeConfirmedKeysAreKeptAndRetrySucceeds() = runSync<Unit> {
        val f = connected()
        // redeem は届いて処理されたが応答を失い、確認の /v1/me も通らない
        server.loseResponse = ::isRedeem
        server.failBefore = { it.path == "/v1/me" }
        assertEquals(OnboardingError.RegistrationUnconfirmed, f.submitPassword("母", "iPhone", password).err())
        assertEquals(1, server.members.size, "サーバーは登録済み(招待は消費済み)")
        val deviceId = server.devices.keys.single()
        assertTrue(vault.contains(deviceId), "端末鍵を捨てていない")
        val st = assertIs<OnboardingState.Connected>(f.state)
        assertTrue(st.registrationUnconfirmed)
        // 保留中は、別のパスワードでの登録し直し・招待の読み直し・戻るを受けない(鍵を作り直さない・捨てない)
        assertEquals(OnboardingError.RegistrationUnconfirmed, f.submitPassword("母", "iPhone", "other password").err())
        assertEquals(OnboardingError.RegistrationUnconfirmed, f.scanInvite(inviteQr("admin")).err())
        f.back()
        assertTrue((f.state as OnboardingState.Connected).registrationUnconfirmed)
        assertEquals(OnboardingError.RegistrationUnconfirmed, f.retryRegistration().err(), "通信が戻るまでは保留のまま")
        assertTrue(vault.contains(deviceId))

        server.loseResponse = null
        server.failBefore = null
        f.retryRegistration().ok()
        val e = finishKit(f)
        assertEquals(deviceId, e.account.deviceId)
        assertEquals(1, server.members.size, "二重に登録しない")
        assertEquals(server.members.keys.single(), e.account.memberId)
        val again = testDeviceEnroll(server, MemoryDeviceKeyVault()).enroll(e.kit.connectInfo(), e.kit.secretKeyDisplay, password, "d2").ok()
        assertContentEquals(e.account.personalSecretKey, again.personalSecretKey, "最初のパスワードで作った鍵のまま")
    }

    @Test
    fun whenRedeemNeverReachedTheServerRetryResendsTheSameRequest() = runSync<Unit> {
        val f = connected("member", ak = ByteArray(32) { 4 })
        server.failBefore = ::isRedeem // 届いていない
        assertEquals(OnboardingError.RegistrationUnconfirmed, f.submitPassword("子", "iPad", password).err())
        assertTrue(server.members.isEmpty())
        server.failBefore = null
        f.retryRegistration().ok()
        val e = finishKit(f)
        assertEquals(setOf(e.account.memberId), server.members.keys)
        assertEquals("pending", e.account.status)
        assertContentEquals(ByteArray(32) { 4 }, e.kit.adminSignPk, "招待 QR の ak がキットに載る")
    }

    @Test
    fun whenRetryProvesNotRegisteredAndInviteIsGoneKeysAreDiscarded() = runSync<Unit> {
        val f = connected()
        server.failBefore = ::isRedeem
        assertEquals(OnboardingError.RegistrationUnconfirmed, f.submitPassword("母", "iPhone", password).err())
        server.failBefore = null
        server.invites.clear() // 招待が取り消された(未登録が確定する)
        assertEquals(OnboardingError.InviteRejected, f.retryRegistration().err())
        assertFalse((f.state as OnboardingState.Connected).registrationUnconfirmed, "保留は解ける")
        assertTrue(server.members.isEmpty())
        val sent = server.requests.last { isRedeem(it) }.headers.getValue("X-GK-Device")
        assertFalse(vault.contains(sent), "未登録が確定したら端末鍵を残さない")
    }

    @Test
    fun definiteRedeemFailureStillDiscardsKeys() = runSync<Unit> {
        val f = connected()
        server.invites.clear()
        assertEquals(OnboardingError.InviteRejected, f.submitPassword("母", "iPhone", password).err())
        assertFalse((f.state as OnboardingState.Connected).registrationUnconfirmed)
        assertFalse(vault.contains(server.requests.last { isRedeem(it) }.headers.getValue("X-GK-Device")))
    }

    // ---- 11: redeem の応答を送信値と照合する ----

    @Test
    fun redeemResponseMustMatchWhatWasSent() = runSync<Unit> {
        fun tamper(from: String, to: (String) -> String) {
            server.rewrite = { r, res ->
                if (isRedeem(r)) {
                    val body = res.body.decodeToString()
                    val v = Regex("\"$from\":\"([^\"]*)\"").find(body)!!.groupValues[1]
                    HttpResponseData(res.status, res.headers, body.replace("\"$from\":\"$v\"", "\"$from\":\"${to(v)}\"").encodeToByteArray())
                } else res
            }
        }
        // admin 招待で登録したのに member と答える
        tamper("role") { "member" }
        val e1 = connected().submitPassword("母", "iPhone", password).err()
        assertIs<ApiError.MalformedResponse>((e1 as OnboardingError.Api).error)
        // 別の個人保管庫 ID を答える
        server.members.clear(); server.devices.clear()
        tamper("personal_vault_id") { "99999999-9999-4999-8999-999999999999" }
        val e2 = connected().submitPassword("母", "iPhone", password).err()
        assertIs<ApiError.MalformedResponse>((e2 as OnboardingError.Api).error)
    }

    // ---- 9: 資格情報の変更の応答を失う ----

    private fun isPutCredentials(r: RecordedRequest) = r.method == "PUT" && r.path == "/v1/me/credentials"

    @Test
    fun lostPasswordChangeResponseIsConfirmedBySalt() = runSync<Unit> {
        val e = server.onboard(vault, "admin", password)
        server.loseResponse = ::isPutCredentials
        val uc = testCredentialChange(server, vault)
        assertEquals(OnboardingResult.Ok(Unit), uc.changePassword(e.kit.connectInfo(), e.kit.secretKeyDisplay, e.account.deviceId, password, newPw), "適用済みと確かめられたら成功")
        server.loseResponse = null
        assertEquals(OnboardingError.WrongCredentials, uc.changePassword(e.kit.connectInfo(), e.kit.secretKeyDisplay, e.account.deviceId, password, "x y z").err(), "新しいパスワードが有効")
    }

    @Test
    fun passwordChangeThatCannotBeConfirmedIsReportedAsUnconfirmed() = runSync<Unit> {
        val e = server.onboard(vault, "member", password)
        val uc = testCredentialChange(server, vault)
        // 届かなかった(未適用)場合も、応答だけ失った場合も、確かめられなければ「不明」
        server.failBefore = ::isPutCredentials
        assertEquals(OnboardingError.PasswordChangeUnconfirmed, uc.changePassword(e.kit.connectInfo(), e.kit.secretKeyDisplay, e.account.deviceId, password, newPw).err())
        server.failBefore = null
        var meCalls = 0
        server.loseResponse = ::isPutCredentials
        server.failBefore = { it.path == "/v1/me" && ++meCalls > 1 } // 変更前の /v1/me は通し、確認の /v1/me だけ落とす
        assertEquals(OnboardingError.PasswordChangeUnconfirmed, uc.changePassword(e.kit.connectInfo(), e.kit.secretKeyDisplay, e.account.deviceId, password, newPw).err())
        server.failBefore = null; server.loseResponse = null
        // どちらが有効かは、もう一度試すと分かる(旧パスワードは通らない = 新しい方が有効)
        assertEquals(OnboardingError.WrongCredentials, uc.changePassword(e.kit.connectInfo(), e.kit.secretKeyDisplay, e.account.deviceId, password, "p q r").err())
        assertEquals(OnboardingResult.Ok(Unit), uc.changePassword(e.kit.connectInfo(), e.kit.secretKeyDisplay, e.account.deviceId, newPw, "p q r"))
    }

    @Test
    fun lostRecoveryCodeChangeKeepsTheNewKit() = runSync<Unit> {
        val e = server.onboard(vault, "admin", password)
        val uc = testCredentialChange(server, vault)
        // 応答だけ失った: その場で確かめられれば新しいキットを返す
        server.loseResponse = ::isPutCredentials
        val kit2 = uc.regenerateRecoveryCode(e.kit.connectInfo(), e.kit.secretKeyDisplay, e.account.deviceId, password).ok()
        assertFalse(kit2.recoveryCodeDisplay == e.kit.recoveryCodeDisplay)
        assertContentEquals(e.kit.adminSignPk, kit2.adminSignPk, "ak は引き継ぐ")

        // 応答を失い、確認も通らない: 新しいキットを載せた「不明」を返す(捨てない)
        server.failBefore = { it.path == "/v1/auth/recovery-challenge" }
        val unknown = uc.regenerateRecoveryCode(e.kit.connectInfo(), e.kit.secretKeyDisplay, e.account.deviceId, password).err()
        val candidate = assertIs<OnboardingError.RecoveryCodeChangeUnconfirmed>(unknown).candidate
        assertFalse(unknown.toString().contains(candidate.recoveryCodeDisplay), "エラーの文字列に RC を出さない")
        assertIs<OnboardingResult.Err>(uc.confirmRecoveryCode(candidate), "通信が戻るまでは確かめられない")
        server.failBefore = null; server.loseResponse = null
        assertEquals(true, uc.confirmRecoveryCode(candidate).ok(), "新しい復旧コードが有効")
        assertEquals(false, uc.confirmRecoveryCode(kit2).ok(), "一つ前のキットはもう無効")
        // 有効と確かめたキットで実際に復旧できる
        val rec = RecoverUseCase(server, MemoryDeviceKeyVault(), kdfParams = FastKdf)
        assertContentEquals(e.account.personalSecretKey, rec.recover(candidate.connectInfo(), candidate.secretKeyDisplay, candidate.recoveryCodeDisplay, newPw, "d").ok().personalSecretKey)
    }

    @Test
    fun recoveryCodeChangeThatNeverArrivedLeavesTheOldCodeActive() = runSync<Unit> {
        val e = server.onboard(vault, "member", password)
        val uc = testCredentialChange(server, vault)
        server.failBefore = ::isPutCredentials
        val candidate = assertIs<OnboardingError.RecoveryCodeChangeUnconfirmed>(
            uc.regenerateRecoveryCode(e.kit.connectInfo(), e.kit.secretKeyDisplay, e.account.deviceId, password).err(),
        ).candidate
        server.failBefore = null
        assertEquals(false, uc.confirmRecoveryCode(candidate).ok(), "届いていないので古い復旧コードのまま")
        assertEquals(true, uc.confirmRecoveryCode(e.kit).ok())
    }

    // ---- 7: kdf_params の上下限 ----

    @Test
    fun serverKdfParamsOutsidePolicyAreRejectedBeforeDerivation() = runSync<Unit> {
        val e = server.onboard(vault, "member", password)
        val m = server.members.getValue(e.kit.accountId)
        val strict = DeviceEnrollUseCase(server, MemoryDeviceKeyVault()) // 本番の検査
        val strictChange = CredentialChangeUseCase(server, vault)
        val huge = KdfParams(3UL, 64L * 1024 * 1024 * 1024) // 64 GiB: 端末を止める値
        val weak = FastKdf // 方針上の下限より弱い(格下げ)
        for (bad in listOf(huge, weak, KdfParams(1_000_000UL, 256L * 1024 * 1024))) {
            m.kdfParams = bad
            val before = server.requests.size
            val expected = OnboardingError.KdfParamsOutOfRange(bad.opsLimit.toLong(), bad.memLimitBytes)
            assertEquals(expected, strict.enroll(e.kit.connectInfo(), e.kit.secretKeyDisplay, password, "d").err())
            assertEquals(listOf("/v1/hello", "/v1/auth/challenge"), server.requests.drop(before).map { it.path }, "鍵導出にも enroll-device にも進まない")
            assertEquals(expected, strictChange.changePassword(e.kit.connectInfo(), e.kit.secretKeyDisplay, e.account.deviceId, password, newPw).err())
        }
        assertEquals(0, server.requests.count { it.method == "PUT" })
        // テスト用の方針でも上限は効く
        m.kdfParams = huge
        assertIs<OnboardingError.KdfParamsOutOfRange>(testDeviceEnroll(server, MemoryDeviceKeyVault()).enroll(e.kit.connectInfo(), e.kit.secretKeyDisplay, password, "d").err())
    }

    // ---- 10: role=admin なのに admin_sign_wrap が無い / キットの ak ----

    @Test
    fun adminWithoutAdminSignWrapIsAnError() = runSync<Unit> {
        val e = server.onboard(vault, "admin", password)
        val m = server.members.getValue(e.kit.accountId)
        val wrap = m.adminSignWrap
        m.adminSignWrap = null // サーバーが管理者の署名鍵の包みを返さない
        val v2 = MemoryDeviceKeyVault()
        val r = testDeviceEnroll(server, v2).enroll(e.kit.connectInfo(), e.kit.secretKeyDisplay, password, "d").err()
        assertIs<OnboardingError.CorruptedKeys>(r)
        assertTrue(server.devices.keys.none { v2.contains(it) }, "端末鍵を残さない")
        assertIs<OnboardingError.CorruptedKeys>(
            testCredentialChange(server, vault).changePassword(e.kit.connectInfo(), e.kit.secretKeyDisplay, e.account.deviceId, password, newPw).err(),
        )
        assertEquals(0, server.requests.count { it.method == "PUT" }, "管理者の署名鍵を失う変更は送らない")
        m.adminSignWrap = wrap

        // 復旧: recovery_wrap に管理者の署名鍵の種が入っていない
        val rc = RecoveryCodeCodec.decode(e.kit.recoveryCodeDisplay)!!
        val rcKeys = Kdf.deriveRecoveryKeys(rc, SecretKeyCodec.decode(e.kit.secretKeyDisplay)!!, e.kit.accountId)
        m.recoveryWrap = RecoveryEnvelope.wrap(rcKeys.wrapKey, e.kit.accountId, e.account.personalSecretKey, null)
        server.lenientAdminWrap = true
        val v3 = MemoryDeviceKeyVault()
        val rr = RecoverUseCase(server, v3, kdfParams = FastKdf).recover(e.kit.connectInfo(), e.kit.secretKeyDisplay, e.kit.recoveryCodeDisplay, newPw, "d").err()
        assertIs<OnboardingError.CorruptedKeys>(rr)
        assertTrue(server.devices.keys.none { v3.contains(it) })
    }

    @Test
    fun kitCarriesTheTrustAnchorForNewDeviceAndRecovery() = runSync<Unit> {
        // 初代管理者: 自分の署名公開鍵がキットの ak
        val admin = server.onboard(vault, "admin", password)
        val adminPk = Signer.keyPairFromSeed(admin.account.adminSignSeed!!).publicKey
        assertContentEquals(adminPk, admin.kit.adminSignPk)
        assertContentEquals(adminPk, admin.kit.connectInfo().adminSignPk)

        // 一般メンバー: 招待 QR の ak がキットに載り、新端末登録・復旧で信頼の起点として返る(ほかに得る手段が無い)
        val member = server.onboard(MemoryDeviceKeyVault(), "member", password, adminSignPk = adminPk)
        assertContentEquals(adminPk, member.kit.adminSignPk)
        val info = member.kit.connectInfo()
        val enrolled = testDeviceEnroll(server, MemoryDeviceKeyVault()).enroll(info, member.kit.secretKeyDisplay, password, "d2").ok()
        assertContentEquals(adminPk, enrolled.trustedAdminSignPk)
        assertNull(enrolled.adminSignSeed)
        val recovered = RecoverUseCase(server, MemoryDeviceKeyVault(), kdfParams = FastKdf)
            .recover(info, member.kit.secretKeyDisplay, member.kit.recoveryCodeDisplay, newPw, "d3").ok()
        assertContentEquals(adminPk, recovered.trustedAdminSignPk)

        // 管理者のキットの ak が、復元した署名鍵と違えば失敗(キットのすり替え)
        val forged = admin.kit.connectInfo().copy(adminSignPk = ByteArray(32) { 1 })
        assertIs<OnboardingError.CorruptedKeys>(testDeviceEnroll(server, MemoryDeviceKeyVault()).enroll(forged, admin.kit.secretKeyDisplay, password, "d").err())
    }

    // ---- 12: 渡していない鍵は捨てるときにゼロ化する ----

    @Test
    fun cancelWipesKeysThatWereNeverHandedOver() = runSync<Unit> {
        val f = connected()
        f.submitPassword("母", "iPhone", password).ok()
        val kit = (f.state as OnboardingState.SavingKit).save.kit
        f.markKitSaved(KitSaveMethod.PRINTED)
        f.confirmKit(kit.secretKeyDisplay, kit.recoveryCodeDisplay)
        check(f.next())
        f.cancel() // 鍵を受け取る前に捨てた
        val a = assertNotNull(f.account())
        assertTrue(a.personalSecretKey.all { it == 0.toByte() }, "個人秘密鍵がゼロ化されている")
        assertTrue(a.adminSignSeed!!.all { it == 0.toByte() })

        // 受け取ったあとの cancel は、呼び出し側のものになった鍵を消さない
        server.members.clear(); server.devices.clear()
        val g = connected()
        g.submitPassword("母", "iPhone", password).ok()
        val taken = finishKit(g).account
        g.cancel()
        assertFalse(taken.personalSecretKey.all { it == 0.toByte() })
    }
}
