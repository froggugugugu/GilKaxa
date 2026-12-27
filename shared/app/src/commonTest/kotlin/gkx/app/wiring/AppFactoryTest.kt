package gkx.app.wiring

import gkx.crypto.RecoveryCodeCodec
import gkx.app.admin.AdminResult
import gkx.app.onboarding.KitSaveMethod
import gkx.app.onboarding.MEMBER_TOKEN
import gkx.app.onboarding.OnboardingError
import gkx.app.onboarding.OnboardingResult
import gkx.app.onboarding.OnboardingState
import gkx.app.onboarding.RecoveryKit
import gkx.app.onboarding.TOKEN
import gkx.app.onboarding.inviteQr
import gkx.app.onboarding.runSync
import gkx.app.vault.SessionLockedException
import gkx.app.vault.TestDirs
import gkx.domain.LoginItem
import gkx.domain.MemberRole
import gkx.storage.LocalDb
import gkx.storage.createSqlDriver
import gkx.sync.SyncStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppFactoryTest {
    private val password = "correct horse battery staple"

    /** 招待 QR → パスワード → キット保存 → 完了。完了後のキットを返す。 */
    private fun onboard(
        setup: AppSetup,
        server: WiringServer,
        role: String,
        enableBiometrics: Boolean = false,
    ): Pair<UnlockedVault, RecoveryKit> {
        val token = if (role == "admin") TOKEN else MEMBER_TOKEN
        server.auth.invites[token] = role
        val flow = setup.onboarding
        val qr = inviteQr(role, token = token, sid = WIRING_SID, ak = if (role == "member") ByteArray(32) { 3 } else null)
        assertIs<OnboardingResult.Ok<Unit>>(runSync { flow.scanInvite(qr) })
        assertIs<OnboardingResult.Ok<Unit>>(runSync { flow.submitPassword("母", "iPhone", password) })
        val kit = (flow.state as OnboardingState.SavingKit).save.kit
        flow.markKitSaved(KitSaveMethod.PRINTED)
        flow.confirmKit(kit.secretKeyDisplay, kit.recoveryCodeDisplay)
        assertTrue(flow.next())
        val vault = assertIs<AppResult.Ok<UnlockedVault>>(setup.finishOnboarding(enableBiometrics)).value
        return vault to kit
    }

    @Test
    fun onboardRestartUnlockCreateSyncLock() {
        val dir = TestDirs.newTempDir()
        val server = WiringServer()
        val deviceKeys = InMemoryDeviceKeyVault() // 再起動をまたいで残る端末鍵(Keychain の代わり)

        // 1) 初回起動: 未導入
        val first = testFactory(dir, server, deviceKeys).launch()
        val seen = ArrayList<AppState>()
        val watch = first.watchState { seen += it }
        val setup = assertIs<AppState.NotEnrolled>(first.currentState).setup

        // 2) 導入 → 解錠中。初回の同期で個人保管庫が届く
        val (vault, kit) = onboard(setup, server, "admin")
        assertIs<AppState.Unlocked>(first.currentState)
        assertIs<SyncStatus.Idle>(runSync { vault.syncNow() }.status)
        vault.items.personalVaultId() // 個人保管庫が届いている(無ければ NoPersonalVaultException)
        assertEquals(0, vault.items.list().size)
        first.close()
        watch.cancel()
        assertIs<AppState.Closed>(seen.last())
        assertTrue(seen.any { it is AppState.NotEnrolled } && seen.any { it is AppState.Unlocked })

        // 系統(付録 B.3a)が同期の前に DB へ入っている
        LocalDb.open(createSqlDriver(dir, AppFactory.DB_FILE_NAME), { "$dir/x.bak" }).also { db ->
            assertEquals(server.auth.restoreId, db.restoreState().restoreId)
            db.close()
        }

        // 3) 再起動(DB を開き直す)→ 導入済みでロック中と判定
        val second = testFactory(dir, server, deviceKeys).launch()
        val gate = assertIs<AppState.Locked>(second.currentState).gate
        assertTrue(gate.isAdmin)
        assertEquals(vault.memberId, gate.memberId)
        assertEquals(false, gate.isBiometricAvailable)

        // パスワード違いは解錠しない
        val wrong = runSync { gate.unlockWithPassword(kit.secretKeyDisplay, "wrong password", false) }
        assertEquals(AppError.Onboarding(OnboardingError.WrongCredentials), assertIs<AppResult.Err>(wrong).error)
        assertIs<AppState.Locked>(second.currentState)

        // 4) 解錠 → アイテムの作成 → 同期
        val unlocked = assertIs<AppResult.Ok<UnlockedVault>>(runSync { gate.unlockWithPassword(kit.secretKeyDisplay, password, false) }).value
        assertIs<AppState.Unlocked>(second.currentState)
        val itemId = unlocked.items.create(LoginItem("銀行", "haha", "s3cret"))
        val report = runSync { unlocked.syncNow() }
        assertIs<SyncStatus.Idle>(report.status)
        assertEquals(1, report.pushed)
        assertEquals(1, server.putCount)
        assertEquals("銀行", unlocked.items.get(unlocked.items.personalVaultId(), itemId)?.content?.name)

        // 5) ロック → 鍵は捨てられ、状態はロック中に戻る
        unlocked.lock()
        assertTrue(unlocked.isLocked)
        assertIs<AppState.Locked>(second.currentState)
        assertFailsWith<SessionLockedException> { unlocked.items.list() }
        second.close()
        assertEquals(server.linksOpened, server.linksClosed)
    }

    @Test
    fun adminUseCasesOnlyForAdmin() {
        // 管理者
        val adminServer = WiringServer()
        val adminKeys = InMemoryDeviceKeyVault()
        val adminDir = TestDirs.newTempDir()
        val admin = testFactory(adminDir, adminServer, adminKeys).launch()
        val (adminVault, adminKit) = onboard(assertIs<AppState.NotEnrolled>(admin.currentState).setup, adminServer, "admin")
        assertEquals(MemberRole.ADMIN, adminVault.role)
        val tools = assertNotNull(adminVault.admin)
        val invite = assertIs<AdminResult.Ok<gkx.app.admin.MemberInvite>>(runSync { tools.members.inviteMember() }).value
        assertTrue(invite.qr.contains("ak="), "member 招待に管理者署名公開鍵が載る")
        admin.close()
        // 解錠し直しても管理者
        val adminAgain = testFactory(adminDir, adminServer, adminKeys).launch()
        val gate = assertIs<AppState.Locked>(adminAgain.currentState).gate
        val v2 = assertIs<AppResult.Ok<UnlockedVault>>(runSync { gate.unlockWithPassword(adminKit.secretKeyDisplay, password, false) }).value
        assertNotNull(v2.admin)
        adminAgain.close()

        // メンバー
        val server = WiringServer()
        val keys = InMemoryDeviceKeyVault()
        val dir = TestDirs.newTempDir()
        val member = testFactory(dir, server, keys).launch()
        val (vault, kit) = onboard(assertIs<AppState.NotEnrolled>(member.currentState).setup, server, "member")
        assertEquals(MemberRole.MEMBER, vault.role)
        assertNull(vault.admin)
        member.close()
        val again = testFactory(dir, server, keys).launch()
        val memberGate = assertIs<AppState.Locked>(again.currentState).gate
        assertEquals(false, memberGate.isAdmin)
        val unlocked = assertIs<AppResult.Ok<UnlockedVault>>(runSync { memberGate.unlockWithPassword(kit.secretKeyDisplay, password, false) }).value
        assertNull(unlocked.admin)
        assertEquals(false, unlocked.isAdmin)
        again.close()
    }

    @Test
    fun missingDeviceKeyIsDetected() {
        val dir = TestDirs.newTempDir()
        val server = WiringServer()
        val first = testFactory(dir, server, InMemoryDeviceKeyVault()).launch()
        onboard(assertIs<AppState.NotEnrolled>(first.currentState).setup, server, "admin")
        first.close()
        // 端末鍵が消えた(別の保管先)→ 解錠できない状態として判定
        val second = testFactory(dir, server, InMemoryDeviceKeyVault()).launch()
        assertIs<AppState.DeviceKeyMissing>(second.currentState)
        second.close()
    }

    @Test
    fun biometricGateUnlocksOfflineAfterOptIn() {
        val dir = TestDirs.newTempDir()
        val server = WiringServer()
        val keys = InMemoryDeviceKeyVault()
        val bio = FakeBiometrics()
        val first = testFactory(dir, server, keys, biometrics = bio).launch()
        val (_, kit) = onboard(assertIs<AppState.NotEnrolled>(first.currentState).setup, server, "admin")
        first.close()

        val rt = testFactory(dir, server, keys, biometrics = bio).launch()
        val gate = assertIs<AppState.Locked>(rt.currentState).gate
        assertEquals(AppError.BiometricUnavailable, assertIs<AppResult.Err>(runSync { gate.unlockWithBiometrics() }).error)
        val v = assertIs<AppResult.Ok<UnlockedVault>>(runSync { gate.unlockWithPassword(kit.secretKeyDisplay, password, true) }).value
        v.lock()

        server.online = false // 生体の解錠は通信しない
        val gate2 = assertIs<AppState.Locked>(rt.currentState).gate
        bio.cancel = true
        assertEquals(AppError.BiometricCancelled, assertIs<AppResult.Err>(runSync { gate2.unlockWithBiometrics() }).error)
        bio.cancel = false
        val v2 = assertIs<AppResult.Ok<UnlockedVault>>(runSync { gate2.unlockWithBiometrics() }).value
        assertNotNull(v2.admin)
        assertIs<AppState.Unlocked>(rt.currentState)
        rt.close()
    }

    @Test
    fun onboardingKeepsSecretKeyAndFaceIdSoPasswordUnlockNeedsOnlyThePassword() {
        val dir = TestDirs.newTempDir()
        val server = WiringServer()
        val keys = InMemoryDeviceKeyVault()
        val bio = FakeBiometrics()
        val sks = InMemorySecretKeyStore()
        val first = testFactory(dir, server, keys, biometrics = bio, secretKeys = sks).launch()
        val (vault, kit) = onboard(assertIs<AppState.NotEnrolled>(first.currentState).setup, server, "admin", enableBiometrics = true)
        assertEquals(kit.secretKeyDisplay, sks.load(vault.memberId))
        first.close()

        // 再起動: 導入の直後から Face ID が使え、SK は端末にある
        val rt = testFactory(dir, server, keys, biometrics = bio, secretKeys = sks).launch()
        val gate = assertIs<AppState.Locked>(rt.currentState).gate
        assertTrue(gate.isBiometricAvailable)
        assertTrue(gate.hasSavedSecretKey)
        // SK を空にするとパスワードだけで解錠する。違うパスワードは解錠しない
        val wrong = runSync { gate.unlockWithPassword("", "wrong password", false) }
        assertEquals(AppError.Onboarding(OnboardingError.WrongCredentials), assertIs<AppResult.Err>(wrong).error)
        assertIs<AppResult.Ok<UnlockedVault>>(runSync { gate.unlockWithPassword("", password, false) }).value.lock()
        // Face ID でも開く
        assertIs<AppResult.Ok<UnlockedVault>>(runSync { assertIs<AppState.Locked>(rt.currentState).gate.unlockWithBiometrics() })
        rt.close()
    }

    @Test
    fun typedSecretKeyIsKeptOnlyAfterASuccessfulUnlock() {
        val dir = TestDirs.newTempDir()
        val server = WiringServer()
        val keys = InMemoryDeviceKeyVault()
        val first = testFactory(dir, server, keys).launch()
        val (vault, kit) = onboard(assertIs<AppState.NotEnrolled>(first.currentState).setup, server, "admin")
        first.close()

        // SK を置いていない端末(この変更より前に導入した端末)
        val sks = InMemorySecretKeyStore()
        val rt = testFactory(dir, server, keys, secretKeys = sks).launch()
        val gate = assertIs<AppState.Locked>(rt.currentState).gate
        assertEquals(false, gate.hasSavedSecretKey)
        assertEquals(false, gate.isBiometricAvailable, "finishOnboarding() は生体の口に預けない")
        val noSk = runSync { gate.unlockWithPassword("  ", password, false) }
        assertEquals(AppError.Onboarding(OnboardingError.InvalidSecretKey), assertIs<AppResult.Err>(noSk).error)
        // 解錠できなかった SK は置かない
        runSync { gate.unlockWithPassword(kit.secretKeyDisplay, "wrong password", false) }
        assertNull(sks.load(vault.memberId))
        // 入力の揺れ(小文字・区切りなし)があっても、置くのはキットと同じ表示形
        val typed = kit.secretKeyDisplay.replace("-", "").lowercase()
        assertIs<AppResult.Ok<UnlockedVault>>(runSync { gate.unlockWithPassword(typed, password, false) }).value.lock()
        assertEquals(kit.secretKeyDisplay, sks.load(vault.memberId))
        assertTrue(assertIs<AppState.Locked>(rt.currentState).gate.hasSavedSecretKey)
        rt.close()
    }

    @Test
    fun kitEnrollmentKeepsSecretKeyAndFaceId() {
        val server = WiringServer()
        val first = testFactory(TestDirs.newTempDir(), server, InMemoryDeviceKeyVault()).launch()
        val (_, kit) = onboard(assertIs<AppState.NotEnrolled>(first.currentState).setup, server, "admin")
        first.close()

        val bio = FakeBiometrics()
        val sks = InMemorySecretKeyStore()
        val ipad = testFactory(TestDirs.newTempDir(), server, InMemoryDeviceKeyVault(), biometrics = bio, secretKeys = sks).launch()
        val setup = assertIs<AppState.NotEnrolled>(ipad.currentState).setup
        val v = assertIs<AppResult.Ok<UnlockedVault>>(
            runSync { setup.enrollWithKit(kit.connectQrPayload(), kit.secretKeyDisplay, password, "iPad", true) },
        ).value
        assertEquals(kit.secretKeyDisplay, sks.load(v.memberId))
        assertTrue(bio.isAvailable(v.memberId))
        ipad.close()
    }

    @Test
    fun enrollAnotherDeviceWithKit() {
        val server = WiringServer()
        val first = testFactory(TestDirs.newTempDir(), server, InMemoryDeviceKeyVault()).launch()
        val (_, kit) = onboard(assertIs<AppState.NotEnrolled>(first.currentState).setup, server, "admin")
        first.close()

        val dir = TestDirs.newTempDir()
        val keys = InMemoryDeviceKeyVault()
        val ipad = testFactory(dir, server, keys).launch()
        val setup = assertIs<AppState.NotEnrolled>(ipad.currentState).setup
        val bad = runSync { setup.enrollWithKit(kit.connectQrPayload(), kit.secretKeyDisplay, "wrong", "iPad") }
        assertEquals(AppError.Onboarding(OnboardingError.WrongCredentials), assertIs<AppResult.Err>(bad).error)
        val v = assertIs<AppResult.Ok<UnlockedVault>>(runSync { setup.enrollWithKit(kit.connectQrPayload(), kit.secretKeyDisplay, password, "iPad") }).value
        assertNotNull(v.admin)
        assertIs<SyncStatus.Idle>(runSync { v.syncNow() }.status)
        v.items.personalVaultId()
        ipad.close()
        val again = testFactory(dir, server, keys).launch()
        assertIs<AppState.Locked>(again.currentState)
        again.close()
    }

    @Test
    fun recoverWithKitAfterForgettingThePassword() {
        val server = WiringServer()
        val first = testFactory(TestDirs.newTempDir(), server, InMemoryDeviceKeyVault()).launch()
        val (_, kit) = onboard(assertIs<AppState.NotEnrolled>(first.currentState).setup, server, "admin")
        first.close()

        val dir = TestDirs.newTempDir()
        val keys = InMemoryDeviceKeyVault()
        val phone = testFactory(dir, server, keys).launch()
        val setup = assertIs<AppState.NotEnrolled>(phone.currentState).setup
        val newPassword = "a brand new passphrase"
        // 形式は正しいが違う復旧コードは、理由を区別しない 1 種類の失敗(RecoveryFailed)。状態は未導入のまま
        val wrongRc = RecoveryCodeCodec.encode(ByteArray(RecoveryCodeCodec.RECOVERY_CODE_BYTES) { 7 })
        assertNotEquals(kit.recoveryCodeDisplay, wrongRc)
        val bad = runSync { setup.recoverWithKit(kit.connectQrPayload(), kit.secretKeyDisplay, wrongRc, newPassword, "新しい iPhone") }
        assertEquals(AppError.Onboarding(OnboardingError.RecoveryFailed), assertIs<AppResult.Err>(bad).error)
        assertIs<AppState.NotEnrolled>(phone.currentState)
        // 形式の誤り(チェック文字が合わない)は別の失敗
        val malformed = runSync { setup.recoverWithKit(kit.connectQrPayload(), kit.secretKeyDisplay, "XXXX", newPassword, "d") }
        assertEquals(AppError.Onboarding(OnboardingError.InvalidRecoveryCode), assertIs<AppResult.Err>(malformed).error)
        assertNull(setup.connectQrServerUrl("gkx://nope"))
        assertTrue(setup.connectQrServerUrl(kit.connectQrPayload())!!.startsWith("https://"))
        val badQr = runSync { setup.recoverWithKit("gkx://nope", kit.secretKeyDisplay, kit.recoveryCodeDisplay, newPassword, "x") }
        assertEquals(AppError.Onboarding(OnboardingError.InvalidInput("connect_qr")), assertIs<AppResult.Err>(badQr).error)

        val v = assertIs<AppResult.Ok<UnlockedVault>>(
            runSync { setup.recoverWithKit(kit.connectQrPayload(), kit.secretKeyDisplay, kit.recoveryCodeDisplay, newPassword, "新しい iPhone") },
        ).value
        assertNotNull(v.admin, "管理者の復旧で管理者署名鍵も戻る")
        assertIs<AppState.Unlocked>(phone.currentState)
        assertIs<SyncStatus.Idle>(runSync { v.syncNow() }.status)
        v.lock()

        // 新しいパスワードで解錠でき、古いパスワードでは解錠できない
        val gate = assertIs<AppState.Locked>(phone.currentState).gate
        val old = runSync { gate.unlockWithPassword(kit.secretKeyDisplay, password, false) }
        assertEquals(AppError.Onboarding(OnboardingError.WrongCredentials), assertIs<AppResult.Err>(old).error)
        assertIs<AppResult.Ok<UnlockedVault>>(runSync { gate.unlockWithPassword(kit.secretKeyDisplay, newPassword, false) })
        phone.close()

        // 再起動後も導入済み(接続情報が保存されている)
        val again = testFactory(dir, server, keys).launch()
        assertIs<AppState.Locked>(again.currentState)
        again.close()
    }

    @Test
    fun recoverWithKitIsRejectedWhenAlreadyEnrolled() {
        val server = WiringServer()
        val rt = testFactory(TestDirs.newTempDir(), server, InMemoryDeviceKeyVault()).launch()
        val setup = assertIs<AppState.NotEnrolled>(rt.currentState).setup
        val (vault, kit) = onboard(setup, server, "admin")
        val r = runSync { setup.recoverWithKit(kit.connectQrPayload(), kit.secretKeyDisplay, kit.recoveryCodeDisplay, "pw2", "d") }
        assertEquals(AppError.InvalidState("not_enrolling"), assertIs<AppResult.Err>(r).error)
        vault.lock()
        rt.close()
    }

    @Test
    fun finishOnboardingBeforeKitConfirmedIsRejected() {
        val rt = testFactory(TestDirs.newTempDir(), WiringServer(), InMemoryDeviceKeyVault()).launch()
        val setup = assertIs<AppState.NotEnrolled>(rt.currentState).setup
        assertEquals(AppError.InvalidState("onboarding_not_done"), assertIs<AppResult.Err>(setup.finishOnboarding()).error)
        rt.close()
    }

    @Test
    fun accountRecordRoundTrip() {
        val r = AccountRecord(
            "00000000-0000-4000-9000-00000000000a", "00000000-0000-4000-9000-00000000000b", gkx.app.onboarding.InviteRole.MEMBER,
            "https://gk.example/", "FP=", WIRING_SID, ByteArray(32) { 1 }, ByteArray(32) { 2 }, null, 1_800_000_000,
        )
        val back = AccountRecord.parse(r.toJson())
        assertEquals(r.toJson(), back.toJson())
        assertFailsWith<gkx.sync.JsonException> { AccountRecord.parse("{\"v\":2}") }
    }

    // ---- 自動入力拡張用の読み取り専用の入口(T109。ADR-018) ----

    @Test
    fun autoFillReaderListsMatchingLoginsAndNeverWrites() {
        val dir = TestDirs.newTempDir()
        val server = WiringServer()
        val bio = FakeBiometrics()
        // 未導入: 接続情報が無い
        assertEquals(AutoFillUnavailable.NOT_ENROLLED, assertIs<AutoFillOpenResult.Unavailable>(AutoFillReader.open(dir)).reason)

        val rt = testFactory(dir, server, InMemoryDeviceKeyVault(), biometrics = bio).launch()
        val (vault, _) = onboard(assertIs<AppState.NotEnrolled>(rt.currentState).setup, server, "admin", enableBiometrics = true)
        assertIs<SyncStatus.Idle>(runSync { vault.syncNow() }.status)
        val uri = "otpauth://totp/x?secret=GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ"
        val bank = assertIs<AppResult.Ok<String>>(vault.createItem(ItemForm.login("銀行", "hanako", "bank-pw", "https://bank.example/login", "", uri))).value
        assertIs<AppResult.Ok<String>>(vault.createItem(ItemForm.login("通販", "hanako", "shop-pw", "https://shop.example", "")))
        assertIs<AppResult.Ok<String>>(vault.createItem(ItemForm.login("URL なし", "u", "p", "", "")))
        assertIs<AppResult.Ok<String>>(vault.createItem(ItemForm.secureNote("メモ", "body")))
        assertIs<SyncStatus.Idle>(runSync { vault.syncNow() }.status)
        val personal = assertNotNull(vault.personalVaultIdOrNull())
        val memberId = vault.memberId
        // OS の候補ストアに載せる一覧: URL のあるログインだけ。パスワードは含まない
        val identities = vault.autoFillIdentities()
        assertEquals(listOf("https://bank.example/login", "https://shop.example"), identities.map { it.site }.sorted())
        assertTrue(identities.all { it.username == "hanako" })
        assertEquals(identities.map { it.recordId }.sorted(), identities.map { it.recordId })
        val bankRecord = identities.single { it.site.contains("bank") }.recordId
        // ワンタイムコードの設定があるかだけを載せる(設定の中身は載せない)
        assertEquals(listOf(true, false), identities.sortedBy { it.site }.map { it.hasOneTimeCode })
        assertEquals(AutoFillIdentity.recordId(personal, bank), bankRecord)
        vault.lock()
        assertTrue(vault.autoFillIdentities().isEmpty())
        rt.close()

        // 拡張(別のプロセスに相当): 同じ置き場を読むだけ
        val reader = assertIs<AutoFillOpenResult.Ready>(AutoFillReader.open(dir)).reader
        assertEquals(memberId, reader.memberId)
        assertNotNull(reader.lastSyncedAtMillis, "本体が最後に同期した時刻を読める")
        // 違う鍵・壊れた鍵では開かない
        assertNull(reader.unlock(ByteArray(32) { 7 }))
        assertNull(reader.unlock(ByteArray(3)))
        val secrets = assertNotNull(runSync { bio.load(memberId) })
        val session = assertNotNull(reader.unlock(secrets.personalSecretKey))

        val forBank = session.candidates(listOf("https://www.bank.example/account"))
        assertEquals(listOf("銀行", "URL なし", "通販"), forBank.map { it.name })
        assertEquals(listOf(true, false, false), forBank.map { it.matchesSite })
        assertEquals("hanako", forBank[0].username)
        assertEquals(personal, forBank[0].vaultId)
        assertEquals(bank, forBank[0].itemId)
        assertTrue(session.candidates(listOf("https://evil-bank.example")).none { it.matchesSite })
        assertTrue(session.candidates(emptyList()).none { it.matchesSite })

        val c = assertNotNull(session.credential(personal, bank))
        assertEquals("hanako", c.username)
        assertEquals("bank-pw", c.password)
        assertEquals(6, assertNotNull(c.totpCode).length)
        assertEquals("AutoFillCredential(<redacted>)", c.toString())
        assertNull(session.credential(personal, "00000000-0000-4000-8000-00000000ffff"))
        // OS の候補から戻ってきた識別子で引く。形が違う識別子は null
        assertEquals("bank-pw", assertNotNull(session.credential(bankRecord)).password)
        for (bad in listOf("", "x", "$personal/", "$personal/$bank/extra", "../$bank", "$personal/${bank.uppercase()}")) assertNull(session.credential(bad), bad)
        assertNull(assertNotNull(session.credential(personal, forBank[2].itemId)).totpCode)
        // ワンタイムコードだけを引く(コードの欄への入力)。設定が無いログイン・形が違う識別子は null
        assertEquals(listOf(true, false, false), forBank.map { it.hasOneTimeCode })
        // 時刻で変わるので形だけを見る(値は OtpVectorsTest と TotpTest)
        for (code in listOf(session.oneTimeCode(bankRecord), session.oneTimeCode(personal, bank))) {
            assertTrue(assertNotNull(code).let { it.length == 6 && it.all(Char::isDigit) })
        }
        assertNull(session.oneTimeCode(personal, forBank[2].itemId))
        assertNull(session.oneTimeCode("$personal/"))
        // メモは値を返さない
        assertNull(session.candidates(emptyList()).firstOrNull { it.name == "メモ" })

        // 閉じたら鍵はゼロ化され、何も返さない
        session.close()
        assertTrue(secrets.personalSecretKey.all { it == 0.toByte() })
        assertTrue(session.candidates(listOf("https://bank.example")).isEmpty())
        assertNull(session.credential(personal, bank))
        assertNull(session.oneTimeCode(bankRecord))
        reader.close()

        // 拡張は何も書いていない: 本体を開き直すと、送信待ちは空のまま・アイテムは 4 件のまま
        val again = testFactory(dir, server, InMemoryDeviceKeyVault(), biometrics = bio).launch()
        assertIs<AppState.DeviceKeyMissing>(again.currentState) // 端末鍵はテストごとのメモリ(本番は Keychain)。DB と接続情報は読めている
        again.close()
        assertEquals(4, server.putCount)
    }
}
