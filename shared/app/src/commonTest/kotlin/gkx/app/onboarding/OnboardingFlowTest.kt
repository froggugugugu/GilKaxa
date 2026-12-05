package gkx.app.onboarding

import gkx.app.common.b64
import gkx.app.device.MemoryDeviceKeyVault
import gkx.crypto.Kdf
import gkx.crypto.KeyEnvelope
import gkx.crypto.PasswordNormalizer
import gkx.crypto.RecoveryCodeCodec
import gkx.crypto.RecoveryEnvelope
import gkx.crypto.SealedBox
import gkx.crypto.SecretKeyCodec
import gkx.crypto.Signer
import gkx.sync.Transport
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OnboardingFlowTest {
    private val server = FakeServer()
    private val vault = MemoryDeviceKeyVault()
    private val password = "correct horse battery staple ✓"

    private fun flow() = OnboardingFlow(EnrollUseCase(server, vault, kdfParams = FastKdf))

    private fun <T> OnboardingResult<T>.ok(): T = (this as? OnboardingResult.Ok)?.value ?: error("失敗: $this")
    private fun <T> OnboardingResult<T>.err(): OnboardingError = (this as OnboardingResult.Err).error

    private suspend fun registerAdmin(f: OnboardingFlow = flow(), qr: String = inviteQr("admin")): OnboardingFlow {
        server.invites[TOKEN] = "admin"
        f.scanInvite(qr).ok()
        return f
    }

    @Test
    fun orderIsInviteThenPasswordThenKitAndCannotSkipKitConfirmation() = runSync<Unit> {
        server.invites[TOKEN] = "admin"
        val f = flow()
        assertIs<OnboardingState.AwaitingInvite>(f.state)
        assertTrue(f.state.unrecoverableIfBothLost)
        assertFalse(f.next(), "招待前は進めない")
        assertIs<OnboardingResult.Err>(f.submitPassword("母", "iPhone", password), "招待の前にパスワードは受けない")

        f.scanInvite(inviteQr("admin")).ok()
        val connected = assertIs<OnboardingState.Connected>(f.state)
        assertEquals(InviteRole.ADMIN, connected.invite.role)
        assertEquals("https://gk.example.ts.net/" to FP, server.connectedTo, "QR の URL と指紋で接続を固定する")
        assertFalse(f.next())

        f.submitPassword("母", "iPhone", password).ok()
        val saving = assertIs<OnboardingState.SavingKit>(f.state)
        assertTrue(saving.unrecoverableIfBothLost)
        assertTrue(saving.save.unrecoverableIfBothLost)
        assertFalse(f.next(), "キット提示だけでは進めない")
        f.markKitSaved(KitSaveMethod.PRINTED)
        assertFalse(f.next(), "保存申告だけでは進めない")
        f.confirmKit("0000-0000", "0000-0000")
        assertFalse(f.next(), "SK と RC の再入力が違えば進めない")
        assertIs<OnboardingState.SavingKit>(f.state)
        assertNull(f.account(), "完了前は鍵を渡さない")

        val sk = saving.save.kit.secretKeyDisplay
        val rcText = saving.save.kit.recoveryCodeDisplay
        f.confirmKit(sk, "0000-0000")
        assertFalse(f.next(), "SK だけ合っていても進めない")
        f.confirmKit(sk, rcText)
        f.back() // 戻ると確認が取り消される
        assertFalse(f.next())
        f.confirmKit(sk, rcText)
        assertTrue(f.next())
        val done = assertIs<OnboardingState.Done>(f.state)
        assertEquals("active", done.status)
        assertFalse(f.next(), "二重に進まない")
        assertNotNull(f.account())
    }

    @Test
    fun kitContainsSecretKeyAndFlagButServerSeesNoSecrets() = runSync<Unit> {
        val f = registerAdmin()
        f.submitPassword("母", "iPhone", password).ok()
        val saving = f.state as OnboardingState.SavingKit
        val kit = saving.save.kit
        val skBytes = SecretKeyCodec.decode(kit.secretKeyDisplay)!!
        assertTrue(kit.printableText().contains(kit.secretKeyDisplay))
        assertEquals("https://gk.example.ts.net/", kit.serverUrl)
        assertEquals(FP, kit.spkiFingerprint)
        assertEquals(saving.memberId, kit.accountId)
        assertTrue(kit.unrecoverableIfBothLost)

        // 検査する秘密を全部集める(SK・パスワード・AK・wrapKey・authSeed・個人秘密鍵・管理者署名の種)
        val m = server.members.getValue(kit.accountId)
        val pw = PasswordNormalizer.toKeyBytes(password)
        val keys = Kdf.deriveAccountKeys(pw, skBytes, kit.accountId, m.kdfSalt, m.kdfParams)
        f.markKitSaved(KitSaveMethod.FILE)
        f.confirmKit(kit.secretKeyDisplay, kit.recoveryCodeDisplay)
        f.next()
        val account = f.account()!!
        val rcBytes = RecoveryCodeCodec.decode(kit.recoveryCodeDisplay)!!
        val rcKeys = Kdf.deriveRecoveryKeys(rcBytes, skBytes, kit.accountId)
        val secrets = mapOf(
            "RC" to rcBytes, "RC表記" to kit.recoveryCodeDisplay.encodeToByteArray(),
            "RC表記(ハイフン無し)" to kit.recoveryCodeDisplay.replace("-", "").encodeToByteArray(),
            "RCm" to rcKeys.master, "K_rcsk_wrap" to rcKeys.wrapKey, "K_rc_wrap" to Kdf.recoveryWrapKey(rcKeys.master), "K_rc_auth" to rcKeys.authSeed,
            "SK" to skBytes, "password" to pw, "password(raw)" to password.encodeToByteArray(), "AK" to keys.ak, "wrapKey" to keys.wrapKey,
            "authSeed" to keys.authSeed, "personal_sk" to account.personalSecretKey, "admin_seed" to account.adminSignSeed!!,
            "SK表記" to kit.secretKeyDisplay.encodeToByteArray(), "SK表記(ハイフン無し)" to kit.secretKeyDisplay.replace("-", "").encodeToByteArray(),
        )
        assertTrue(server.requests.isNotEmpty())
        // 陽性対照: 検査が働くこと(公開鍵は redeem の本文に Base64 で載る)
        assertTrue(server.requests.any { contains(it.wireBytes(), b64(account.personalPublicKey).encodeToByteArray()) })
        // 陽性対照: recovery_wrap / recovery_auth_pk は redeem で送られる(RC そのものではなく、RC から導いた暗号文と公開鍵だけ)
        assertTrue(server.requests.any { contains(it.wireBytes(), b64(m.recoveryWrap).encodeToByteArray()) })
        assertTrue(server.requests.any { contains(it.wireBytes(), b64(m.recoveryAuthPk).encodeToByteArray()) })
        assertEquals(104, m.recoveryWrap.size, "admin は個人鍵 + 署名鍵の種")
        assertContentEquals(Signer.keyPairFromSeed(rcKeys.authSeed).publicKey, m.recoveryAuthPk)
        val opened = RecoveryEnvelope.unwrap(rcKeys.wrapKey, kit.accountId, m.recoveryWrap)!!
        assertContentEquals(account.personalSecretKey, opened.personalSecretKey)
        assertContentEquals(account.adminSignSeed, opened.adminSignSeed)
        assertFalse(SecretKeyCodec.decode(kit.secretKeyDisplay)!!.contentEquals(rcBytes), "RC は SK とは別の乱数")
        for (req in server.requests) {
            val wire = req.wireBytes()
            for ((name, s) in secrets) {
                for ((form, needle) in listOf("raw" to s, "base64" to b64(s).encodeToByteArray(), "hex" to hexOf(s).encodeToByteArray())) {
                    assertFalse(contains(wire, needle), "$name($form) が ${req.method} ${req.path} に含まれている")
                }
            }
        }
        // 送ったのは公開鍵・E_wrap・ソルト等だけ。E_wrap は wrapKey でしか開かない。
        assertEquals(
            b64(account.personalSecretKey),
            b64(KeyEnvelope.unwrapPersonalKey(keys.wrapKey, kit.accountId, m.eWrap)!!),
        )
        assertContentEquals(SealedBox.publicKeyOf(account.personalSecretKey), account.personalPublicKey)
    }

    @Test
    fun adminRedeemSendsAdminSignWrapAndMemberDoesNot() = runSync<Unit> {
        val f = registerAdmin()
        f.submitPassword("母", "iPhone", password).ok()
        val redeem = server.requests.single { it.path.startsWith("/v1/invites/") }
        assertEquals(
            b64(server.members.values.single().adminSignWrap!!),
            Regex("\"admin_sign_wrap\":\"([^\"]+)\"").find(redeem.body.decodeToString())!!.groupValues[1],
        )
        assertEquals(KeyEnvelope.SIZE, server.members.values.single().adminSignWrap!!.size)
        assertEquals("POST", redeem.method)
        assertEquals(true, redeem.headers.containsKey("X-GK-Sig"), "redeem は端末署名つき")

        // member 招待
        val ak = ByteArray(32) { 7 }
        server.invites["bWVtYmVyLXRva2VuLTAwMDAwMDAx"] = "member"
        val g = flow()
        g.scanInvite(inviteQr("member", token = "bWVtYmVyLXRva2VuLTAwMDAwMDAx", ak = ak)).ok()
        g.submitPassword("子", "iPad", "another-password").ok()
        val member = server.members.values.single { it.role == "member" }
        assertNull(member.adminSignWrap)
        assertEquals("pending", member.status)
        assertFalse(server.requests.last().body.decodeToString().contains("admin_sign_wrap"))
        val s = g.state as OnboardingState.SavingKit
        assertEquals(InviteRole.MEMBER, s.role)
        g.markKitSaved(KitSaveMethod.OTHER); g.confirmKit(s.save.kit.secretKeyDisplay, s.save.kit.recoveryCodeDisplay); g.next()
        assertContentEquals(ak, g.account()!!.trustedAdminSignPk, "member の信頼の起点は QR の ak")
        assertNull(g.account()!!.adminSignSeed)
    }

    @Test
    fun adminAccountHoldsSigningKeyAndTrustedPublicKey() = runSync<Unit> {
        val f = registerAdmin()
        f.submitPassword("母", "iPhone", password).ok()
        val s = f.state as OnboardingState.SavingKit
        f.markKitSaved(KitSaveMethod.PRINTED); f.confirmKit(s.save.kit.secretKeyDisplay, s.save.kit.recoveryCodeDisplay); f.next()
        val a = f.account()!!
        val kp = Signer.keyPairFromSeed(a.adminSignSeed!!)
        assertContentEquals(kp.publicKey, a.trustedAdminSignPk)
        assertEquals(true, vault.contains(a.deviceId))
    }

    @Test
    fun invalidAndHostileInvitesAreRejectedBeforeAnyNetwork() = runSync<Unit> {
        val f = flow()
        assertEquals(OnboardingError.InvalidInvite(InviteQrError.MISSING_FINGERPRINT), f.scanInvite(inviteQr().replace("fp=${urlEnc(FP)}&", "")).err())
        assertEquals(OnboardingError.InvalidInvite(InviteQrError.UNSUPPORTED_VERSION), f.scanInvite(inviteQr().replace("v=1", "v=7")).err())
        assertEquals(0, server.requests.size)
        assertIs<OnboardingState.AwaitingInvite>(f.state)
    }

    @Test
    fun serverIdMismatchAndProtocolMismatchStopTheFlow() = runSync<Unit> {
        assertEquals(OnboardingError.ServerIdMismatch("other", "srv-1"), flow().scanInvite(inviteQr(sid = "other")).err())
        assertEquals(1, server.closed, "失敗した接続は閉じる")

        server.minProto = 2; server.proto = 3
        assertEquals(OnboardingError.AppUpdateRequired(3, 2), flow().scanInvite(inviteQr()).err())
        server.minProto = 0; server.proto = 0
        assertEquals(OnboardingError.ServerUpdateRequired(0, 0), flow().scanInvite(inviteQr()).err())
    }

    @Test
    fun redeemFailuresRollBackTheDeviceKeyAndKeepTheStateRetryable() = runSync<Unit> {
        val f = flow()
        f.scanInvite(inviteQr()).ok() // 招待を登録していない → 403
        assertEquals(OnboardingError.InviteRejected, f.submitPassword("母", "iPhone", password).err())
        assertIs<OnboardingState.Connected>(f.state)
        // 失敗した端末鍵は残さない
        assertEquals(0, server.devices.size)
        assertEquals(false, vault.contains(server.requests.last().headers["X-GK-Device"]!!))

        // 空パスワード・空の名前
        assertEquals(OnboardingError.EmptyPassword, f.submitPassword("母", "iPhone", "  \n").err())
        assertEquals(OnboardingError.InvalidInput("display_name"), f.submitPassword(" ", "iPhone", password).err())
        // 再試行で成功する
        server.invites[TOKEN] = "admin"
        f.submitPassword("母", "iPhone", password).ok()
        assertIs<OnboardingState.SavingKit>(f.state)
    }

    @Test
    fun secondAdminIsRefused() = runSync<Unit> {
        registerAdmin().submitPassword("母", "iPhone", password).ok()
        server.invites["YWRtaW4tdG9rZW4tMDAwMDAwMDAwMg"] = "admin"
        val g = flow()
        g.scanInvite(inviteQr("admin", token = "YWRtaW4tdG9rZW4tMDAwMDAwMDAwMg")).ok()
        assertEquals(OnboardingError.AdminExists, g.submitPassword("父", "iPad", password).err())
    }

    @Test
    fun backBeforeRegistrationReturnsToInviteAndCancelWipes() = runSync<Unit> {
        val f = flow()
        f.scanInvite(inviteQr()).ok()
        f.back()
        assertIs<OnboardingState.AwaitingInvite>(f.state)
        assertEquals(1, server.closed)
        f.back() // 先頭で戻っても壊れない
        assertIs<OnboardingState.AwaitingInvite>(f.state)
    }

    @Test
    fun networkErrorsSurface() = runSync<Unit> {
        val failing = ServerConnector { _, _ ->
            val a = OnboardingApi(Transport { throw RuntimeException("offline") }, gkx.app.device.RandomNonceSource(), gkx.platform.ManualClock(0))
            object : ServerConnection { override val api = a; override fun close() {} }
        }
        val e = EnrollUseCase(failing, vault, kdfParams = FastKdf).connect(inviteQr())
        assertIs<OnboardingError.Network>((e as OnboardingResult.Err).error)
        val pinned = ServerConnector { _, _ ->
            val a = OnboardingApi(Transport { throw IllegalStateException("pin") }, gkx.app.device.RandomNonceSource(), gkx.platform.ManualClock(0), isPinFailure = { true })
            object : ServerConnection { override val api = a; override fun close() {} }
        }
        assertEquals(OnboardingError.TlsPinMismatch, (EnrollUseCase(pinned, vault).connect(inviteQr()) as OnboardingResult.Err).error)
    }
}
