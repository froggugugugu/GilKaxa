package gkx.app.wiring

import gkx.app.onboarding.KitSaveMethod
import gkx.app.onboarding.OnboardingResult
import gkx.app.onboarding.OnboardingState
import gkx.app.onboarding.TOKEN
import gkx.app.onboarding.inviteQr
import gkx.app.onboarding.runSync
import gkx.app.vault.TestDirs
import gkx.sync.SyncStatus
import gkx.sync.UpdateKind
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** 自動同期のきっかけ(仮想時間で決定論的に進める)。 */
@OptIn(ExperimentalCoroutinesApi::class)
class AutoSyncTest {
    private val timing = AutoSyncTiming(editDebounceMillis = 1_500, retryBaseMillis = 30_000, retryMaxMillis = 120_000)

    /** 同期の代わり。呼ばれた時刻を記録し、[next] の状態を返す。 */
    private class FakeEngine(private val scope: TestScope) {
        var status: SyncStatus = SyncStatus.NeverSynced
        var next: SyncStatus = SyncStatus.Idle(1)
        var locked = false
        val calls = ArrayList<Long>()
        suspend fun sync(): SyncStatus {
            calls += scope.testScheduler.currentTime
            status = next
            return next
        }
    }

    private fun TestScope.autoSync(e: FakeEngine) =
        AutoSync(StandardTestDispatcher(testScheduler), timing, { e.status }, { e.locked }) { e.sync() }

    // ---- AutoSync 単体 ----

    @Test
    fun requestNowRunsImmediatelyOnce() = runTest {
        val e = FakeEngine(this)
        val a = autoSync(e)
        a.requestNow()
        runCurrent()
        assertEquals(listOf(0L), e.calls)
        advanceTimeBy(10 * 60_000)
        assertEquals(1, e.calls.size, "同期済みなら時間での再試行はしない")
        a.stop()
    }

    @Test
    fun editsAreDebouncedIntoOneSync() = runTest {
        val e = FakeEngine(this)
        val a = autoSync(e)
        a.requestSoon()
        advanceTimeBy(1_000); runCurrent()
        a.requestSoon() // 待ち直す
        advanceTimeBy(1_000); runCurrent()
        a.requestSoon()
        advanceTimeBy(1_499); runCurrent()
        assertTrue(e.calls.isEmpty(), "最後の書き込みからデバウンスの時間が経つまで同期しない")
        advanceTimeBy(1); runCurrent()
        assertEquals(listOf(3_500L), e.calls, "連続した 3 回の書き込みが 1 回の同期にまとまる")
        advanceUntilIdle()
        assertEquals(1, e.calls.size)
        a.stop()
    }

    @Test
    fun offlineRetriesWithCappedBackoffUntilBackOnline() = runTest {
        val e = FakeEngine(this)
        e.next = SyncStatus.Offline("offline")
        val a = autoSync(e)
        a.requestNow()
        runCurrent()
        advanceTimeBy(30_000 + 60_000 + 120_000 + 120_000); runCurrent()
        assertEquals(listOf(0L, 30_000L, 90_000L, 210_000L, 330_000L), e.calls, "30 秒から 2 倍ずつ、上限(120 秒)で止まる")
        e.next = SyncStatus.Idle(2) // 接続が戻った
        advanceTimeBy(120_000); runCurrent()
        assertEquals(450_000L, e.calls.last())
        advanceTimeBy(60 * 60_000); runCurrent()
        assertEquals(6, e.calls.size, "同期できたら再試行は止まる")
        // 次にオフラインになったら、間隔は最初(30 秒)から
        e.next = SyncStatus.Offline("offline")
        val t = testScheduler.currentTime
        a.requestNow(); runCurrent()
        advanceTimeBy(30_000); runCurrent()
        assertEquals(listOf(t, t + 30_000), e.calls.takeLast(2))
        a.stop()
    }

    @Test
    fun failedAndDeferredAreRetriedButRejectedOnlyIsNot() = runTest {
        for ((s, retry) in listOf(
            SyncStatus.Failed("x") to true,
            SyncStatus.Incomplete(1, rejected = 0, deferred = 1) to true,
            SyncStatus.Incomplete(1, rejected = 2, deferred = 0) to false,
            SyncStatus.AwaitingApproval to false,
            SyncStatus.MemberDisabled to false,
            SyncStatus.RestorePending to false,
            SyncStatus.AuthFailed("ts_out_of_window") to false,
        )) {
            val e = FakeEngine(this)
            e.next = s
            val a = autoSync(e)
            a.requestNow(); runCurrent()
            advanceTimeBy(30_000); runCurrent()
            assertEquals(if (retry) 2 else 1, e.calls.size, "$s")
            a.stop()
        }
    }

    @Test
    fun waitingStatesStillSyncOnTriggers() = runTest {
        // 承認待ち・復元の確認待ちは、時間では再試行しないが、前面への復帰などのきっかけでは試す(承認・宣言を知るため)
        for (s in listOf(SyncStatus.AwaitingApproval, SyncStatus.RestorePending, SyncStatus.MemberDisabled)) {
            val e = FakeEngine(this)
            e.status = s
            e.next = s
            val a = autoSync(e)
            a.requestNow(); runCurrent()
            assertEquals(1, e.calls.size, "$s")
            a.stop()
        }
    }

    @Test
    fun haltedStatesNeverSyncAutomatically() = runTest {
        for (s in listOf(
            SyncStatus.AuthFailed("device_revoked"),
            SyncStatus.TlsPinMismatch,
            SyncStatus.UpdateRequired(UpdateKind.APP, 3, 3),
            SyncStatus.RollbackSuspected("x"),
        )) {
            val e = FakeEngine(this)
            e.status = s
            val a = autoSync(e)
            a.requestNow(); a.requestSoon()
            advanceTimeBy(10 * 60_000); runCurrent()
            assertTrue(e.calls.isEmpty(), "$s では自動で同期しない")
            // 手動の同期で状態が変われば、自動に戻る
            e.status = SyncStatus.Idle(1)
            a.requestNow(); runCurrent()
            assertEquals(1, e.calls.size, "$s から戻った後")
            a.stop()
        }
    }

    @Test
    fun revokedResultStopsRetrying() = runTest {
        val e = FakeEngine(this)
        e.next = SyncStatus.Offline("offline")
        val a = autoSync(e)
        a.requestNow(); runCurrent()
        e.next = SyncStatus.AuthFailed("device_revoked") // 無効化された
        advanceTimeBy(30_000); runCurrent()
        assertEquals(2, e.calls.size)
        a.requestNow(); a.requestSoon()
        advanceTimeBy(60 * 60_000); runCurrent()
        assertEquals(2, e.calls.size, "無効化の後は、きっかけがあっても自動では同期しない")
        a.stop()
    }

    @Test
    fun triggersDuringSyncAreCoalesced() = runTest {
        val e = FakeEngine(this)
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val a = AutoSync(StandardTestDispatcher(testScheduler), timing, { e.status }, { e.locked }) {
            e.calls += testScheduler.currentTime
            if (e.calls.size == 1) gate.await()
            SyncStatus.Idle(1)
        }
        a.requestNow(); runCurrent()
        assertEquals(1, e.calls.size)
        repeat(5) { a.requestNow(); a.requestSoon() } // 同期中に届いたきっかけ
        runCurrent()
        assertEquals(1, e.calls.size, "同期中は 2 本目を走らせない")
        gate.complete(Unit)
        runCurrent()
        advanceUntilIdle()
        assertEquals(2, e.calls.size, "同期中のきっかけは 1 回にまとめて、デバウンスの後に走らせる")
        a.stop()
    }

    @Test
    fun lockedVaultDoesNotSyncAndStopsTheLoop() = runTest {
        val e = FakeEngine(this)
        e.locked = true
        val a = autoSync(e)
        a.requestNow(); runCurrent()
        assertTrue(e.calls.isEmpty())
        assertFalse(a.isActive, "ロックを見つけたら止まる")
        a.requestNow(); runCurrent()
        assertTrue(e.calls.isEmpty())
    }

    @Test
    fun stopCancelsPendingRetry() = runTest {
        val e = FakeEngine(this)
        e.next = SyncStatus.Offline("offline")
        val a = autoSync(e)
        a.requestNow(); runCurrent()
        a.stop()
        advanceTimeBy(60 * 60_000); runCurrent()
        assertEquals(1, e.calls.size)
        assertFalse(a.isActive)
    }

    // ---- 組み立て(AppRuntime / UnlockedVault)を通したきっかけ ----

    private val password = "correct horse battery staple"

    private fun TestScope.launchRuntime(server: WiringServer): AppRuntime =
        testFactory(
            TestDirs.newTempDir(), server, InMemoryDeviceKeyVault(), autoSync = timing,
            autoSyncDispatcher = StandardTestDispatcher(testScheduler),
        ).launch()

    private fun onboardAdmin(rt: AppRuntime, server: WiringServer): Pair<UnlockedVault, gkx.app.onboarding.RecoveryKit> {
        val setup = assertIs<AppState.NotEnrolled>(rt.currentState).setup
        server.auth.invites[TOKEN] = "admin"
        val flow = setup.onboarding
        assertIs<OnboardingResult.Ok<Unit>>(runSync { flow.scanInvite(inviteQr("admin", token = TOKEN, sid = WIRING_SID)) })
        assertIs<OnboardingResult.Ok<Unit>>(runSync { flow.submitPassword("母", "iPhone", password) })
        val kit = (flow.state as OnboardingState.SavingKit).save.kit
        flow.markKitSaved(KitSaveMethod.PRINTED)
        flow.confirmKit(kit.secretKeyDisplay, kit.recoveryCodeDisplay)
        assertTrue(flow.next())
        return assertIs<AppResult.Ok<UnlockedVault>>(setup.finishOnboarding()).value to kit
    }

    private fun login(name: String) = ItemForm.login(name, "u", "p", "", "")

    @Test
    fun enrollmentAndUnlockSyncWithoutSyncNow() = runTest {
        val server = WiringServer()
        val rt = launchRuntime(server)
        val (vault, kit) = onboardAdmin(rt, server)
        assertIs<SyncStatus.NeverSynced>(vault.syncStatus.value)
        runCurrent()
        assertIs<SyncStatus.Idle>(vault.syncStatus.value, "導入の直後に自動で同期する")
        assertTrue(vault.personalVaultIdOrNull() != null, "初回の同期で個人保管庫が届く")

        // ロック → 解錠の直後にも同期する
        vault.lock()
        runCurrent()
        val calls = server.syncCalls
        val gate = assertIs<AppState.Locked>(rt.currentState).gate
        val again = assertIs<AppResult.Ok<UnlockedVault>>(runSync { gate.unlockWithPassword(kit.secretKeyDisplay, password, false) }).value
        runCurrent()
        assertEquals(calls + 1, server.syncCalls, "解錠の直後に 1 回同期する")
        assertIs<SyncStatus.Idle>(again.syncStatus.value)
        rt.close()
    }

    @Test
    fun editsAreSentAfterDebounce() = runTest {
        val server = WiringServer()
        val rt = launchRuntime(server)
        val (vault, _) = onboardAdmin(rt, server)
        runCurrent()
        assertIs<AppResult.Ok<String>>(vault.createItem(login("銀行")))
        val id = assertIs<AppResult.Ok<String>>(vault.createItem(login("Wi-Fi"))).value
        assertIs<AppResult.Ok<Unit>>(vault.updateItem(vault.personalVaultIdOrNull()!!, id, login("Wi-Fi 2")))
        val before = server.syncCalls
        advanceTimeBy(1_000); runCurrent()
        assertEquals(0, server.putCount, "デバウンスのあいだは送らない")
        advanceTimeBy(500); runCurrent()
        assertEquals(3, server.putCount, "作成 2 件と編集 1 件を送る")
        assertEquals(before + 1, server.syncCalls, "3 回の書き込みが 1 回の同期にまとまる")
        assertIs<SyncStatus.Idle>(vault.syncStatus.value)
        // 失敗した書き込み(入力の誤り)では同期しない
        val calls = server.syncCalls
        assertIs<AppResult.Err>(vault.createItem(login(" ")))
        advanceUntilIdle()
        assertEquals(calls, server.syncCalls)
        rt.close()
    }

    @Test
    fun offlineEditIsSentAutomaticallyAfterReconnect() = runTest {
        val server = WiringServer()
        val rt = launchRuntime(server)
        val (vault, _) = onboardAdmin(rt, server)
        runCurrent()
        server.online = false
        assertIs<AppResult.Ok<String>>(vault.createItem(login("オフラインで追加")))
        advanceTimeBy(1_500); runCurrent()
        assertIs<SyncStatus.Offline>(vault.syncStatus.value)
        assertEquals(0, server.putCount)

        // (1) 時間での再試行で送られる
        server.online = true
        advanceTimeBy(30_000); runCurrent()
        assertIs<SyncStatus.Idle>(vault.syncStatus.value)
        assertEquals(1, server.putCount)

        // (2) 接続の復帰の知らせで、待たずに送られる
        server.online = false
        assertIs<AppResult.Ok<String>>(vault.createItem(login("もう 1 件")))
        advanceTimeBy(1_500); runCurrent()
        assertIs<SyncStatus.Offline>(vault.syncStatus.value)
        server.online = true
        rt.onNetworkAvailable()
        runCurrent()
        assertIs<SyncStatus.Idle>(vault.syncStatus.value)
        assertEquals(2, server.putCount)
        rt.close()
    }

    @Test
    fun foregroundSyncsOnlyWhileUnlocked() = runTest {
        val server = WiringServer()
        val rt = launchRuntime(server)
        val (vault, _) = onboardAdmin(rt, server)
        runCurrent()
        val calls = server.syncCalls
        rt.onForeground()
        runCurrent()
        assertEquals(calls + 1, server.syncCalls, "前面に戻ったら同期する")

        vault.lock()
        rt.onForeground()
        rt.onNetworkAvailable()
        advanceUntilIdle()
        assertEquals(calls + 1, server.syncCalls, "ロック中は同期しない")
        assertFalse(vault.autoSync!!.isActive, "ロックで自動同期は止まる")
        rt.close()
    }

    @Test
    fun revokedDeviceShowsDedicatedStatusAndStopsAutoSync() = runTest {
        val server = WiringServer()
        val rt = launchRuntime(server)
        val (vault, _) = onboardAdmin(rt, server)
        runCurrent()
        server.revoked = true
        rt.onForeground()
        runCurrent()
        assertEquals(SyncStatusKind.DEVICE_REVOKED, vault.currentSyncStatus.kind)
        assertEquals("device_revoked", vault.currentSyncStatus.detail)
        val calls = server.syncCalls
        assertIs<AppResult.Ok<String>>(vault.createItem(login("無効化の後")))
        rt.onForeground()
        rt.onNetworkAvailable()
        advanceTimeBy(60 * 60_000); runCurrent()
        assertEquals(calls, server.syncCalls, "無効化された端末は自動では同期しない")
        rt.close()
    }
}
