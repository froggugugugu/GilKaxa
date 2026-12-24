package gkx.app.wiring

import gkx.app.admin.AdminError
import gkx.app.admin.AdminResult
import gkx.app.admin.SelfCheckInfo
import gkx.app.admin.SelfCheckItemInfo
import gkx.app.admin.ServerHealth
import gkx.app.onboarding.KitSaveMethod
import gkx.app.onboarding.OnboardingResult
import gkx.app.onboarding.OnboardingState
import gkx.app.onboarding.TOKEN
import gkx.app.onboarding.inviteQr
import gkx.app.onboarding.runSync
import gkx.app.vault.TestDirs
import gkx.platform.ManualClock
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** FR-028 #3: 管理者がアプリを開いたとき(解錠の直後・前面への復帰)に、サーバーの異常を読む。 */
@OptIn(ExperimentalCoroutinesApi::class)
class ServerHealthMonitorTest {
    private fun health(vararg badIds: String) = ServerHealth.from(
        SelfCheckInfo(1_800_000_000, badIds.isEmpty(), badIds.map { SelfCheckItemInfo(it, false, "${it}_bad", "異常です。", "直してください。") }),
    )

    private class Source {
        var next: AdminResult<ServerHealth> = AdminResult.Ok(ServerHealth.NOT_REPORTED)
        var throws = false
        var locked = false
        var calls = 0
        suspend fun fetch(): AdminResult<ServerHealth> {
            calls++
            if (throws) throw IllegalStateException("x")
            return next
        }
    }

    private fun TestScope.monitor(s: Source, clock: ManualClock = ManualClock(1_800_000_000_000)) =
        ServerHealthMonitor(StandardTestDispatcher(testScheduler), clock, { s.locked }, 60_000) { s.fetch() }

    // ---- 見張り単体 ----

    @Test
    fun refreshReadsOnceAndShowsProblems() = runTest {
        val s = Source().apply { next = AdminResult.Ok(health("tailscale", "disk")) }
        val m = monitor(s)
        assertFalse(m.current.reported, "読む前は結果なし")
        m.refresh()
        m.refresh() // 読んでいる途中の 2 回目は重ねない
        runCurrent()
        assertEquals(1, s.calls)
        assertEquals(2, m.current.problemCount)
        m.stop()
    }

    @Test
    fun allOkAndNotReportedShowNoProblems() = runTest {
        val s = Source().apply { next = AdminResult.Ok(health()) }
        val m = monitor(s)
        m.refresh(); runCurrent()
        assertTrue(m.current.allOk)
        assertEquals(0, m.current.problemCount)
        m.stop()

        val s2 = Source() // 結果の無いサーバー
        val m2 = monitor(s2)
        m2.refresh(); runCurrent()
        assertFalse(m2.current.reported)
        assertEquals(0, m2.current.problemCount)
        m2.stop()
    }

    @Test
    fun refreshIsNotRepeatedWithinTheMinimumInterval() = runTest {
        val clock = ManualClock(1_800_000_000_000)
        val s = Source().apply { next = AdminResult.Ok(health("disk")) }
        val m = monitor(s, clock)
        m.refresh(); runCurrent()
        clock.advanceBy(59_999)
        m.refresh(); runCurrent()
        assertEquals(1, s.calls, "前面への復帰が続いても、短い間隔では読まない")
        clock.advanceBy(1)
        m.refresh(); runCurrent()
        assertEquals(2, s.calls)
        assertEquals(2, m.automaticReads)
        m.stop()
    }

    @Test
    fun failureClearsTheMarkWithoutAnError() = runTest {
        val clock = ManualClock(1_800_000_000_000)
        val s = Source().apply { next = AdminResult.Ok(health("disk")) }
        val m = monitor(s, clock)
        m.refresh(); runCurrent()
        assertEquals(1, m.current.problemCount)
        // オフライン・サーバーの失敗: 古い結果を今の状態のように残さない
        clock.advanceBy(60_000)
        s.next = AdminResult.Err(AdminError.NotFound)
        m.refresh(); runCurrent()
        assertFalse(m.current.reported)
        // 例外でも落ちない
        clock.advanceBy(60_000)
        s.next = AdminResult.Ok(health("disk"))
        m.refresh(); runCurrent()
        assertEquals(1, m.current.problemCount)
        clock.advanceBy(60_000)
        s.throws = true
        m.refresh(); runCurrent()
        assertFalse(m.current.reported)
        m.stop()
    }

    @Test
    fun readAlwaysFetchesAndUpdatesTheMark() = runTest {
        val s = Source().apply { next = AdminResult.Ok(health("disk")) }
        val m = monitor(s)
        m.refresh(); runCurrent()
        // 管理画面の読み込み: 間隔に関係なく読み、印もそろう
        s.next = AdminResult.Ok(health())
        val r = assertIs<AdminResult.Ok<ServerHealth>>(m.read())
        assertTrue(r.value.allOk)
        assertEquals(2, s.calls)
        assertTrue(m.current.allOk)
        // 直後の自動の読み取りは間隔の中なので走らない
        m.refresh(); runCurrent()
        assertEquals(2, s.calls)
        s.next = AdminResult.Err(AdminError.NotAdmin)
        assertIs<AdminResult.Err>(m.read())
        assertFalse(m.current.reported)
        m.stop()
    }

    @Test
    fun watchDeliversTheCurrentValueAndChanges() = runTest {
        val s = Source().apply { next = AdminResult.Ok(health("disk")) }
        val m = monitor(s)
        val seen = ArrayList<Int>()
        val w = m.watch { seen += it.problemCount }
        runCurrent()
        m.refresh(); runCurrent()
        assertEquals(listOf(0, 1), seen)
        w.cancel()
        m.stop()
    }

    @Test
    fun lockedMonitorDoesNotReadAndStopClearsTheResult() = runTest {
        val s = Source().apply { next = AdminResult.Ok(health("disk")) }
        val m = monitor(s)
        m.refresh(); runCurrent()
        assertEquals(1, m.current.problemCount)
        m.stop()
        assertFalse(m.current.reported, "ロックで消える")
        m.refresh(); runCurrent()
        assertEquals(1, s.calls, "止めた後は読まない")

        val s2 = Source().apply { next = AdminResult.Ok(health("disk")); locked = true }
        val m2 = monitor(s2)
        m2.refresh(); runCurrent()
        assertEquals(0, s2.calls, "ロック中は読まない")
        // 読んでいる途中にロックされたら、結果を捨てる
        val s3 = Source().apply { next = AdminResult.Ok(health("disk")) }
        val m3 = monitor(s3)
        m3.refresh()
        s3.locked = true
        runCurrent()
        assertFalse(m3.current.reported)
        m2.stop(); m3.stop()
    }

    // ---- 組み立て(AppRuntime)を通したきっかけ ----

    private val password = "correct horse battery staple"
    private val timing = AutoSyncTiming()

    /** 名簿の登録の試み(解錠ごとに 1 度)が読む回数。 */
    private val ROSTER_TRY = 1
    private val badCheck =
        "{\"checked_at\":1800000000,\"ok\":false,\"items\":[{\"id\":\"tailscale\",\"ok\":false,\"code\":\"tailscale_no_address\",\"message\":\"つながっていません。\",\"fix\":\"手順書を見てください。\"}]}"

    private fun TestScope.launchRuntime(server: WiringServer, clock: ManualClock, auto: Boolean = true): AppRuntime =
        testFactory(
            TestDirs.newTempDir(), server, InMemoryDeviceKeyVault(), clock, autoSync = if (auto) timing else null,
            autoSyncDispatcher = StandardTestDispatcher(testScheduler),
        ).launch()

    private fun onboard(rt: AppRuntime, server: WiringServer, role: String): Pair<UnlockedVault, gkx.app.onboarding.RecoveryKit> {
        val setup = assertIs<AppState.NotEnrolled>(rt.currentState).setup
        server.auth.invites[TOKEN] = role
        val flow = setup.onboarding
        assertIs<OnboardingResult.Ok<Unit>>(runSync { flow.scanInvite(inviteQr(role, token = TOKEN, sid = WIRING_SID, ak = if (role == "member") ByteArray(32) { 3 } else null)) })
        assertIs<OnboardingResult.Ok<Unit>>(runSync { flow.submitPassword("母", "iPhone", password) })
        val kit = (flow.state as OnboardingState.SavingKit).save.kit
        flow.markKitSaved(KitSaveMethod.PRINTED)
        flow.confirmKit(kit.secretKeyDisplay, kit.recoveryCodeDisplay)
        assertTrue(flow.next())
        return assertIs<AppResult.Ok<UnlockedVault>>(setup.finishOnboarding()).value to kit
    }

    @Test
    fun adminReadsAfterUnlockAndOnForegroundAndLockClearsIt() = runTest {
        val clock = ManualClock(1_800_000_000_000)
        val server = WiringServer().apply { selfCheckJson = badCheck }
        val rt = launchRuntime(server, clock)
        val (vault, kit) = onboard(rt, server, "admin")
        val monitor = assertNotNull(vault.admin).health
        runCurrent()
        // このサーバーは名簿を持たないので、管理者の端末は解錠ごとに 1 度だけ、最初の同期の後に名簿の登録を試みる
        // (メンバーの一覧を読む = /v1/admin/status が 1 回増える。ADR-020 判断 3)
        assertEquals(1 + ROSTER_TRY, server.adminStatusCalls, "導入・解錠の直後に 1 回読む")
        assertEquals("Tailscale の接続", monitor.current.problems.single().title)

        // 前面への復帰: 間隔の中では読まない。間隔が明けたら読む
        rt.onForeground(); runCurrent()
        assertEquals(1 + ROSTER_TRY, server.adminStatusCalls)
        clock.advanceBy(60_000)
        server.selfCheckJson = null
        rt.onForeground(); runCurrent()
        assertEquals(2 + ROSTER_TRY, server.adminStatusCalls)
        assertFalse(monitor.current.reported)

        // オフライン: 印を出さず、落ちない
        clock.advanceBy(60_000)
        server.selfCheckJson = badCheck
        server.online = false
        rt.onForeground(); runCurrent()
        assertFalse(monitor.current.reported)
        server.online = true

        // 管理画面の読み込みで印がそろう
        assertIs<AdminResult.Ok<ServerHealth>>(runSync { monitor.read() })
        assertEquals(1, monitor.current.problemCount)

        // ロックで消え、次の解錠でまた読む
        vault.lock(); runCurrent()
        assertFalse(monitor.current.reported)
        val calls = server.adminStatusCalls
        val gate = assertIs<AppState.Locked>(rt.currentState).gate
        val again = assertIs<AppResult.Ok<UnlockedVault>>(runSync { gate.unlockWithPassword(kit.secretKeyDisplay, password, false) }).value
        runCurrent()
        assertEquals(calls + 1 + ROSTER_TRY, server.adminStatusCalls)
        assertEquals(1, assertNotNull(again.admin).health.current.problemCount)
        rt.close()
    }

    @Test
    fun readingDoesNotExtendTheAutoLock() = runTest {
        val clock = ManualClock(1_800_000_000_000)
        val server = WiringServer().apply { selfCheckJson = badCheck }
        val rt = launchRuntime(server, clock)
        val (vault, _) = onboard(rt, server, "admin")
        runCurrent()
        clock.advanceBy(4 * 60_000) // 自動ロックは 5 分
        rt.onForeground(); runCurrent()
        assertEquals(2 + ROSTER_TRY, server.adminStatusCalls)
        assertFalse(vault.isLocked)
        clock.advanceBy(60_000)
        assertTrue(vault.isLocked, "前面への復帰での読み取りは、利用者の操作として数えない")
        rt.close()
    }

    @Test
    fun memberNeverCallsTheAdminStatus() = runTest {
        val clock = ManualClock(1_800_000_000_000)
        val server = WiringServer().apply { selfCheckJson = badCheck }
        val rt = launchRuntime(server, clock)
        val (vault, _) = onboard(rt, server, "member")
        assertNull(vault.admin)
        runCurrent()
        clock.advanceBy(120_000)
        rt.onForeground(); runCurrent()
        assertEquals(0, server.adminStatusCalls, "管理者でない端末は /v1/admin/status を呼ばない")
        rt.close()
    }

    @Test
    fun withoutAutoSyncNothingIsReadAutomatically() = runTest {
        val clock = ManualClock(1_800_000_000_000)
        val server = WiringServer().apply { selfCheckJson = badCheck }
        val rt = launchRuntime(server, clock, auto = false)
        val (vault, _) = onboard(rt, server, "admin")
        runCurrent()
        rt.onForeground(); runCurrent()
        assertEquals(0, server.adminStatusCalls, "自動同期の無い組み立て(JVM の既定)では自動で通信しない")
        assertIs<AdminResult.Ok<ServerHealth>>(runSync { assertNotNull(vault.admin).health.read() })
        assertEquals(1, server.adminStatusCalls)
        rt.close()
    }
}
