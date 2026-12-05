package gkx.sync

import gkx.platform.ManualClock
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * 送り直しの計画の差し込み口 [ResyncPlanner](付録 B.3a の 3、T74)。同期エンジンが pull の後・push の前に呼ぶこと、
 * ロック中なら push もしないこと、済めば段階を戻すことを確かめる(計画の中身は app 層の `RestoreResyncPlanner`)。
 */
class RestoreReplanHookTest {
    private val nowSec = 1_800_000_000L

    private class RecordingPlanner(val server: MockServer, var result: ReplanResult = ReplanResult.Done(1, 0, 0)) : ResyncPlanner {
        val calls = ArrayList<Int>()
        override fun replan(): ReplanResult {
            calls += server.requests.size
            return result
        }
    }

    private suspend fun restored(planner: RecordingPlanner?, server: MockServer): Pair<MemoryStore, SyncEngine> {
        val store = MemoryStore()
        val clock = ManualClock(1_800_000_000_000)
        val engine = SyncEngine(ApiClient(server, RecordingSigner("dev-a"), CountingNonces(), clock), store, clock, FakeRebaser, TestGuard, planner = planner)
        store.localEdit(I1, "a1"); engine.syncOnce()
        store.localEdit(I1, "a2"); engine.syncOnce()
        server.restoreFromBackup(1, RID1)
        server.declaration = server.declarationJson(baseRestoreId = RID0, headSeq = 1, declaredAt = nowSec)
        store.localEdit(I1, "offline")
        return store to engine
    }

    @Test
    fun plannerRunsAfterPullAndBeforePushThenPhaseReturnsToNone() = runTest {
        val server = MockServer()
        val planner = RecordingPlanner(server)
        val (store, engine) = restored(planner, server)
        val from = server.requests.size
        val r = engine.syncOnce()
        assertIs<SyncStatus.Idle>(r.status, "warnings=${r.warnings}")
        assertEquals(1, planner.calls.size, "REPLAN の同期で 1 回だけ呼ぶ")
        val before = server.requests.subList(from, planner.calls.single()).map { "${it.method} ${it.pathAndQuery.substringBefore('?')}" }
        val after = server.requests.drop(planner.calls.single()).map { it.method }
        assertEquals("GET /v1/sync", before.last(), "pull の後に呼ぶ")
        assertTrue(after.contains("PUT"), "push は計画の後")
        assertTrue(before.none { it.startsWith("PUT") }, "計画の前には送らない")
        assertEquals(ResyncPhase.NONE, store.restore.phase)
        assertEquals(1, r.resent)

        // 通常の同期では呼ばない
        engine.syncOnce()
        assertEquals(1, planner.calls.size)
    }

    @Test
    fun lockedPlannerKeepsReplanAndSendsNothing() = runTest {
        val server = MockServer()
        val planner = RecordingPlanner(server, ReplanResult.Locked)
        val (store, engine) = restored(planner, server)
        val from = server.requests.size
        val r = engine.syncOnce()
        val s = assertIs<SyncStatus.Incomplete>(r.status)
        assertEquals(1, s.deferred, "未送信の変更は次回に回す")
        assertEquals(0, r.pushed)
        assertTrue(server.requests.drop(from).none { it.method == "PUT" || it.method == "DELETE" }, "送信を 1 件も出さない")
        assertEquals(ResyncPhase.REPLAN, store.restore.phase, "解除後の同期で続きから")
        assertEquals(1, store.pendingChanges().size, "Outbox は残る")

        planner.result = ReplanResult.Done(0, 0, 1)
        val r2 = engine.syncOnce()
        assertIs<SyncStatus.Idle>(r2.status, "warnings=${r2.warnings}")
        assertEquals(2, planner.calls.size)
        assertEquals(1, r2.pushed)
        assertEquals(ResyncPhase.NONE, store.restore.phase)
    }

    @Test
    fun withoutPlannerPhaseStaysReplanAndPushProceedsAsBefore() = runTest {
        val server = MockServer()
        val (store, engine) = restored(null, server)
        val r = engine.syncOnce()
        assertIs<SyncStatus.Idle>(r.status)
        assertEquals(1, r.pushed)
        assertEquals(ResyncPhase.REPLAN, store.restore.phase)
    }
}
