package gkx.app.wiring

import gkx.app.device.DeviceKeyVault
import gkx.app.onboarding.KitSaveMethod
import gkx.app.onboarding.OnboardingError
import gkx.app.onboarding.OnboardingResult
import gkx.app.onboarding.OnboardingState
import gkx.app.onboarding.TOKEN
import gkx.app.onboarding.inviteQr
import gkx.app.onboarding.runSync
import gkx.app.recovery.RecoveryError
import gkx.app.recovery.RecoveryResult
import gkx.app.vault.TestDirs
import gkx.sync.SignedCaller
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * 端末鍵の保管先(iOS・macOS は Keychain)が使えないとき、例外を外へ出さずに失敗として返す
 * (Swift は Kotlin の例外を受けられず、プロセスが落ちる。署名なしの Mac のビルドで導入を進めると起きた)。
 */
class DeviceKeyStoreFailureTest {
    /** Keychain の実装と同じく `IllegalStateException` を投げる保管先。[broken] の操作だけ失敗する。 */
    private class FlakyVault(private val inner: DeviceKeyVault = InMemoryDeviceKeyVault()) : DeviceKeyVault {
        val broken = HashSet<String>()
        private fun <T> op(name: String, block: () -> T): T = if (name in broken) error("Keychain を使えない(OSStatus -34018)") else block()
        override fun createKey(deviceId: String): ByteArray = op("create") { inner.createKey(deviceId) }
        override fun contains(deviceId: String): Boolean = op("contains") { inner.contains(deviceId) }
        override fun sign(deviceId: String, message: ByteArray): ByteArray = op("sign") { inner.sign(deviceId, message) }
        override fun remove(deviceId: String) = op("remove") { inner.remove(deviceId) }
    }

    private val password = "correct horse battery staple"

    private fun start(vault: FlakyVault): Triple<AppSetup, WiringServer, AppRuntime> {
        val server = WiringServer()
        server.auth.invites[TOKEN] = "admin"
        val rt = testFactory(TestDirs.newTempDir(), server, vault).launch()
        val setup = assertIs<AppState.NotEnrolled>(rt.currentState).setup
        assertIs<OnboardingResult.Ok<Unit>>(runSync { setup.onboarding.scanInvite(inviteQr("admin", token = TOKEN, sid = WIRING_SID, ak = null)) })
        return Triple(setup, server, rt)
    }

    private fun finish(setup: AppSetup): UnlockedVault {
        val flow = setup.onboarding
        val kit = (flow.state as OnboardingState.SavingKit).save.kit
        flow.markKitSaved(KitSaveMethod.PRINTED)
        flow.confirmKit(kit.secretKeyDisplay, kit.recoveryCodeDisplay)
        assertTrue(flow.next())
        return assertIs<AppResult.Ok<UnlockedVault>>(setup.finishOnboarding()).value
    }

    @Test
    fun onboardingReportsAFailureWhenTheDeviceKeyCannotBeStoredAndCanBeRetried() {
        // 作れない。後始末の削除も失敗する(Keychain がまったく使えない)
        val vault = FlakyVault().apply { broken += listOf("create", "remove") }
        val (setup, server, rt) = start(vault)
        val flow = setup.onboarding
        val r = runSync { flow.submitPassword("母", "Mac", password) }
        assertEquals(OnboardingError.DeviceKeyUnavailable, assertIs<OnboardingResult.Err>(r).error)
        assertIs<OnboardingState.Connected>(flow.state, "状態は変えない(パスワードの入力へ戻れる)")
        assertTrue(server.auth.invites.containsKey(TOKEN), "サーバーへは何も送っていない(招待は使われていない)")
        // Keychain が使えるようになれば、同じ画面からやり直せる
        vault.broken.clear()
        assertIs<OnboardingResult.Ok<Unit>>(runSync { flow.submitPassword("母", "Mac", password) })
        assertEquals(SyncStatusKind.IDLE, finish(setup).let { v -> runSync { v.syncNow() }; v.currentSyncStatus.kind })
        rt.close()
    }

    @Test
    fun signingFailureBecomesAnAuthFailureInsteadOfAnException() {
        val vault = FlakyVault()
        val (setup, _, rt) = start(vault)
        assertIs<OnboardingResult.Ok<Unit>>(runSync { setup.onboarding.submitPassword("母", "Mac", password) })
        val v = finish(setup)
        runSync { v.syncNow() }
        assertEquals(SyncStatusKind.IDLE, v.currentSyncStatus.kind)

        // 解錠中に Keychain を読めなくなった: 同期も、署名つきの呼び出しも、例外にならない
        vault.broken += "sign"
        runSync { v.syncNow() }
        assertEquals(SyncStatusKind.AUTH_FAILED to SignedCaller.DEVICE_KEY_UNAVAILABLE, v.currentSyncStatus.let { it.kind to it.detail })
        assertIs<RecoveryResult.Err>(runSync { v.familyRecoveryOverview() })
        assertIs<RecoveryResult.Err>(runSync { rt.familyRecoveryStatus() })
        // 読めるようになれば戻る
        vault.broken.clear()
        runSync { v.syncNow() }
        assertEquals(SyncStatusKind.IDLE, v.currentSyncStatus.kind)

        // 鍵の有無を読めないとき、見張りは「見張れない」を返す(起動時・前面への復帰で自動で呼ばれる)
        vault.broken += "contains"
        assertEquals(RecoveryError.NotEnrolled, assertIs<RecoveryResult.Err>(runSync { rt.familyRecoveryStatus() }).error)
        rt.close()
    }

    @Test
    fun launchReportsALaunchFailureWhenTheKeyStoreCannotBeRead() {
        val vault = FlakyVault()
        val dir = TestDirs.newTempDir()
        val server = WiringServer().also { it.auth.invites[TOKEN] = "admin" }
        var rt = testFactory(dir, server, vault).launch()
        val setup = assertIs<AppState.NotEnrolled>(rt.currentState).setup
        assertIs<OnboardingResult.Ok<Unit>>(runSync { setup.onboarding.scanInvite(inviteQr("admin", token = TOKEN, sid = WIRING_SID, ak = null)) })
        assertIs<OnboardingResult.Ok<Unit>>(runSync { setup.onboarding.submitPassword("母", "Mac", password) })
        finish(setup).lock()
        rt.close()
        // 「鍵が無い」とは区別する(無いことにすると、導入のやり直しへ進んでしまう)
        vault.broken += "contains"
        val e = kotlin.test.assertFailsWith<LaunchException> { testFactory(dir, server, vault).launch() }
        assertEquals(LaunchStage.ACCOUNT, e.stage)
        vault.broken.clear()
        rt = testFactory(dir, server, vault).launch()
        assertIs<AppState.Locked>(rt.currentState)
        rt.close()
    }
}
