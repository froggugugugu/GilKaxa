package gkx.sync

import gkx.platform.ManualClock
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** 共有の保管庫まわりの同期(ADR-020): 鍵の世代・封じ直し・未知の変更。 */
class SharingSyncTest {
    private class Client(val server: Transport, val store: MemoryStore = MemoryStore()) {
        val clock = ManualClock(1_800_000_000_000)
        val api = ApiClient(server, RecordingSigner("dev-a"), CountingNonces(), clock)
        val engine = SyncEngine(api, store, clock, FakeRebaser, TestGuard)
        suspend fun sync() = engine.syncOnce()
    }

    private val restoreFields = "\"restore_epoch\":0,\"restore_id\":\"$RID0\",\"restore_declared\":false"

    private fun json(status: Int, body: String) = HttpResponseData(status, emptyMap(), body.encodeToByteArray())

    private fun vault(seq: Long, generation: Long) =
        """{"seq":$seq,"kind":"vault","vault_id":"$VAULT","vault":{"id":"$VAULT","kind":"shared","meta_blob":"","created_at":1,"owner_member":null,"key_generation":$generation,"rotation_pending":false}}"""

    /** `/v1/sync` だけ [changes](seq 順)を返し、ほかは [inner] に回す。 */
    private fun paging(inner: MockServer, changes: List<Pair<Long, String>>) = Transport { r ->
        if (r.pathAndQuery.startsWith("/v1/sync")) {
            val since = r.pathAndQuery.substringAfter("since=").substringBefore('&').toLong()
            val page = changes.filter { it.first > since }
            val head = changes.maxOf { it.first }
            json(200, """{"changes":[${page.joinToString(",") { it.second }}],"cursor":${maxOf(head, since)},"has_more":false,"head_seq":$head,$restoreFields,"members":[],"roster_version":0}""")
        } else inner.send(r)
    }

    @Test
    fun staleKeyGenerationKeepsTheChangeQueuedForTheNextSync() = runTest {
        val inner = MockServer()
        var stale = true
        val c = Client(Transport { r ->
            if (r.method == "PUT" && stale) json(409, """{"error":{"code":"stale_key_generation","message":"m"},"key_generation":2}""") else inner.send(r)
        })
        c.store.localEdit(I1, "x")
        val r1 = c.sync()
        val st = assertIs<SyncStatus.Incomplete>(r1.status)
        assertEquals(0 to 1, st.rejected to st.deferred, "拒否ではなく次回に回す")
        assertEquals(1, c.store.pending.size)
        assertTrue(c.store.failed.isEmpty())

        stale = false
        assertIs<SyncStatus.Idle>(c.sync().status)
        assertEquals("x", c.store.view(I1))
    }

    @Test
    fun vaultKeyGenerationNeverGoesBackAndUnknownChangesAreSkipped() = runTest {
        val inner = MockServer()
        val changes = listOf(
            1L to vault(1, 3),
            2L to """{"seq":2,"kind":"future_thing","vault_id":"$VAULT","future":{"x":1}}""",
            3L to vault(3, 2),
            4L to vault(4, 3),
        )
        val c = Client(paging(inner, changes))
        val r = c.sync()
        assertIs<SyncStatus.Idle>(r.status)
        assertEquals(listOf(3L, 3L), c.store.vaults.map { it.keyGeneration }, "世代が下がる変更は適用しない")
        assertEquals(2, r.warnings.size)
        assertTrue(r.warnings.any { "generation_rollback" in it })
        assertTrue(r.warnings.any { "future_thing" in it })
        assertEquals(4, c.store.cursorValue, "読み飛ばしてもカーソルは進む")
    }

    @Test
    fun resealOnlyChangeIsDroppedOnConflictInsteadOfOverwritingAnEdit() = runTest {
        val server = MockServer()
        val a = Client(server)
        a.store.localEdit(I1, "v1")
        a.sync()
        // 封じ直しだけの変更(内容は同じ)を積んだあと、別の端末が先に編集した
        a.store.pending += PendingChange(99, PendingKind.PUT, VAULT, I1, 1, FakeBlob.seal("v1", 2), keyGeneration = 2, resealed = true)
        assertIs<gkx.domain.VersionLedger.Outcome.Ok>(server.serverPut("dev-b", I1, 1, FakeBlob.seal("edited", 2)))
        // pull を止めて push だけが競合に当たる形にする(サーバーの同期の応答を空にする)
        val pushOnly = Client(Transport { r ->
            if (r.pathAndQuery.startsWith("/v1/sync")) {
                json(200, """{"changes":[],"cursor":${a.store.cursorValue},"has_more":false,"head_seq":2,$restoreFields,"members":[]}""")
            } else server.send(r)
        }, a.store)
        val r = pushOnly.sync()
        assertIs<SyncStatus.Idle>(r.status)
        assertTrue(a.store.pending.isEmpty(), "封じ直しは捨てる")
        assertTrue(a.store.failed.isEmpty())
        assertEquals("edited", a.store.view(I1), "相手の編集を取り込み、自分の古い内容で上書きしない")
        assertEquals(listOf(1L, 2L), a.store.versionNumbers(I1))
    }
}
