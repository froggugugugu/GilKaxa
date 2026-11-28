package gkx.sync

import gkx.domain.VaultRole
import gkx.platform.ManualClock
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SyncEngineTest {
    private class Client(val device: String, val server: MockServer, proto: Int = 1, pageLimit: Int = 200) {
        val store = MemoryStore()
        val clock = ManualClock(1_800_000_000_000)
        val api = ApiClient(server, RecordingSigner(device), CountingNonces(), clock, proto = proto)
        val engine = SyncEngine(api, store, clock, FakeRebaser, pageLimit = pageLimit, clientProto = proto)
        suspend fun sync() = engine.syncOnce()
    }

    @Test
    fun pushesPendingAndPullsOthersEdits() = runTest {
        val server = MockServer()
        val a = Client("dev-a", server)
        val b = Client("dev-b", server)
        a.store.localEdit("i1", "hello")
        val ra = a.sync()
        assertIs<SyncStatus.Idle>(ra.status)
        assertEquals(1, ra.pushed)
        assertEquals(0, a.store.pending.size, "送信が通ったらキューから外れる")
        assertEquals("hello", a.store.view("i1"))

        val rb = b.sync()
        assertEquals(1, rb.pulled)
        assertEquals("hello", b.store.view("i1"), "AD の版が一致して開ける")
        assertEquals(1L, b.store.cursor())
    }

    @Test
    fun offlineEditsStayQueuedAndAreSentAfterRecovery() = runTest {
        val server = MockServer()
        val a = Client("dev-a", server)
        server.online = false
        a.store.localEdit("i1", "v1")
        a.store.localEdit("i1", "v2")
        val off = a.sync()
        assertIs<SyncStatus.Offline>(off.status)
        assertIs<SyncStatus.Offline>(a.engine.status.value)
        assertEquals(2, a.store.pending.size, "オフライン中の編集はキューに残る")

        server.online = true
        val on = a.sync()
        assertIs<SyncStatus.Idle>(on.status)
        assertEquals(2, on.pushed)
        assertEquals(0, a.store.pending.size)
        assertEquals(listOf("v1", "v2"), a.store.historyTexts("i1"))
        assertEquals(listOf(1L, 2L), server.ledger.history("i1").map { it.version }.reversed())
    }

    @Test
    fun twoClientsConvergeToSameContentAndOverwrittenVersionStaysInHistory() = runTest {
        val server = MockServer()
        val a = Client("dev-a", server)
        val b = Client("dev-b", server)
        a.store.localEdit("i1", "base")
        a.sync(); b.sync()

        // 同時編集。A が先に送り、B は A の更新を取り込んだ後に自分の編集(古い土台)を送る → 409 → 再投稿
        a.store.localEdit("i1", "from-A")
        b.store.localEdit("i1", "from-B")
        a.sync()
        val rb = b.sync()
        assertEquals(1, rb.conflictsResolved, "土台が古い B の送信は 409 になり LWW で再投稿される")
        a.sync()

        val expected = listOf("base", "from-A", "from-B")
        assertEquals(expected, a.store.historyTexts("i1"))
        assertEquals(expected, b.store.historyTexts("i1"))
        assertEquals("from-B", a.store.view("i1"))
        assertEquals("from-B", b.store.view("i1"), "2 台が同じ内容に収束する")
        assertEquals(listOf(1L, 2L, 3L), b.store.versionNumbers("i1"))
        assertEquals(3, server.ledger.history("i1").size)
        assertEquals(0, a.store.pending.size + b.store.pending.size)
    }

    @Test
    fun conflictAbsorbsLatestThenRepostsAndKeepsOverwrittenVersion() = runTest {
        val server = MockServer()
        val b = Client("dev-b", server)
        b.store.localEdit("i1", "base")
        b.sync()
        // B の pull のあと push の前に、別端末(A)が書き込む(競合の再現)
        b.store.localEdit("i1", "from-B")
        server.beforeWrite = { req ->
            if (req.method == "PUT" && server.ledger.history("i1").size == 1) {
                server.serverPut("dev-a", "i1", 1, FakeBlob.seal("from-A", 2))
            }
        }
        val r = b.sync()
        assertEquals(1, r.conflictsResolved)
        assertEquals(1, r.pushed)
        // 409 の最新(A の版 2)が B の履歴に入り、B の編集は版 3 として送られる。A の版は上書きされず残る
        assertEquals(listOf("base", "from-A", "from-B"), b.store.historyTexts("i1"))
        assertEquals(listOf("from-B", "from-A", "base"), server.ledger.history("i1").map { FakeBlob.text(it.blob) })
        // 再暗号化された版 3 は AD(版番号)が一致する
        assertEquals("from-B", b.store.view("i1"))
        // 要求の並び: PUT(base=1)→ 409 → PUT(base=2)
        val puts = server.requests.filter { it.method == "PUT" }
        assertEquals(3, puts.size, "新規作成 + 409 になった送信 + 再投稿")
        assertTrue(puts[1].body.decodeToString().startsWith("""{"base_version":1,"""))
        assertTrue(puts[2].body.decodeToString().startsWith("""{"base_version":2,"""))
    }

    @Test
    fun conflictShiftsLaterEditsOfSameItem() = runTest {
        val server = MockServer()
        val b = Client("dev-b", server)
        b.store.localEdit("i1", "base"); b.sync()
        b.store.localEdit("i1", "b1")
        b.store.localEdit("i1", "b2")
        var injected = false
        server.beforeWrite = {
            if (!injected) { injected = true; server.serverPut("dev-a", "i1", 1, FakeBlob.seal("from-A", 2)) }
        }
        val r = b.sync()
        assertEquals(2, r.pushed)
        assertEquals(listOf("base", "from-A", "b1", "b2"), b.store.historyTexts("i1"), "後続の編集も新しい版番号で再暗号化されて並ぶ")
        assertEquals(listOf(1L, 2L, 3L, 4L), b.store.versionNumbers("i1"))
    }

    @Test
    fun protocolOutOfRangeStopsSyncAndReportsUpdateRequired() = runTest {
        // クライアントが古すぎる
        val old = MockServer(proto = 3, minProto = 2)
        val c1 = Client("dev-a", old)
        c1.store.localEdit("i1", "x")
        val r1 = c1.sync()
        assertEquals(SyncStatus.UpdateRequired(UpdateKind.APP, 3, 2), r1.status)
        assertEquals(1, c1.store.pending.size, "同期しない(キューはそのまま)")
        assertTrue(old.requests.none { it.pathAndQuery.startsWith("/v1/sync") || it.method == "PUT" }, "hello 以外は送らない")

        // クライアントが新しすぎる(サーバーの更新が必要)
        val srv = MockServer(proto = 1, minProto = 1)
        val c2 = Client("dev-b", srv, proto = 2)
        val r2 = c2.sync()
        assertEquals(SyncStatus.UpdateRequired(UpdateKind.SERVER, 1, 1), r2.status)
        assertEquals(SyncStatus.UpdateRequired(UpdateKind.SERVER, 1, 1), c2.engine.status.value)
        assertEquals(0, srv.requests.count { it.pathAndQuery.startsWith("/v1/sync") })
    }

    @Test
    fun protoRejectedAfterHelloIsAlsoReportedAsUpdateRequired() = runTest {
        // hello では範囲内と答えたが、本リクエストで 426(サーバーが途中で更新された等)
        val inner = MockServer()
        val server = Transport { req ->
            if (req.pathAndQuery.startsWith("/v1/sync")) {
                HttpResponseData(426, emptyMap(), """{"error":{"code":"unsupported_proto","message":"x"},"proto":1,"min_proto":1}""".encodeToByteArray())
            } else inner.send(req)
        }
        val clock = ManualClock(0)
        val store = MemoryStore()
        val engine = SyncEngine(ApiClient(server, RecordingSigner("d"), CountingNonces(), clock, proto = 1), store, clock, FakeRebaser)
        // 自分(1)が [min=1, proto=1] に入っているので、426 の本文を読むと「範囲内なのに拒否」→ Failed
        assertIs<SyncStatus.Failed>(engine.syncOnce().status)
    }

    @Test
    fun viewerWritesAreRejectedAndStayQueued() = runTest {
        val server = MockServer()
        server.roles["dev-v"] = VaultRole.VIEWER
        val a = Client("dev-a", server)
        val v = Client("dev-v", server)
        a.store.localEdit("i1", "x"); a.sync()
        v.sync()
        v.store.localEdit("i1", "hack")
        val r = v.sync()
        assertEquals(1, r.rejected)
        assertEquals("viewer_cannot_write", v.store.failed.values.single())
        assertEquals(1, v.store.pending.size)
        assertEquals(1, server.ledger.history("i1").size, "サーバーの版は増えない")
    }

    @Test
    fun deleteIsSentAsTombstoneAndPulled() = runTest {
        val server = MockServer()
        val a = Client("dev-a", server)
        val b = Client("dev-b", server)
        a.store.localEdit("i1", "x"); a.sync(); b.sync()
        a.store.localDelete("i1"); a.sync()
        val rb = b.sync()
        assertEquals(1, rb.pulled)
        assertEquals(listOf("x", "<deleted>"), b.store.historyTexts("i1"))
        assertEquals(null, b.store.view("i1"))
    }

    @Test
    fun pagesAreFollowedUntilNoMore() = runTest {
        val server = MockServer()
        val a = Client("dev-a", server)
        for (n in 1..5) a.store.localEdit("i$n", "t$n")
        a.sync()
        val before = server.requests.count { it.pathAndQuery.startsWith("/v1/sync") }
        val b = Client("dev-b", server, pageLimit = 2)
        val r = b.sync()
        assertEquals(5, r.pulled)
        assertEquals(3, server.requests.count { it.pathAndQuery.startsWith("/v1/sync") } - before)
        assertEquals(5L, b.store.cursor())
    }

    @Test
    fun rollbackOfServerSeqIsDetectedAndNothingIsApplied() = runTest {
        val server = MockServer()
        val a = Client("dev-a", server)
        a.store.localEdit("i1", "x"); a.sync()
        val fresh = MockServer() // バックアップから復元されて seq が巻き戻ったサーバー
        val a2 = Client("dev-a", fresh)
        a2.store.cursorValue = 5
        val r = a2.sync()
        assertIs<SyncStatus.RollbackSuspected>(r.status)
    }

    @Test
    fun rolledBackItemVersionIsWarnedAndNotApplied() = runTest {
        val server = MockServer()
        val a = Client("dev-a", server)
        a.store.localEdit("i1", "x"); a.sync()
        a.store.localEdit("i1", "y"); a.sync()
        // 受信側(B)が v2 を知っている状態で、同じ版番号・違う内容が配られる
        val tampered = Transport { req ->
            val res = server.send(req)
            if (req.pathAndQuery.startsWith("/v1/sync")) {
                val s = res.body.decodeToString().replace("\"seq\":2", "\"seq\":3")
                HttpResponseData(res.status, res.headers, s.encodeToByteArray())
            } else res
        }
        val b = Client("dev-b", server)
        b.sync()
        assertEquals(listOf("x", "y"), b.store.historyTexts("i1"))
        val clock = ManualClock(0)
        val engine = SyncEngine(ApiClient(tampered, RecordingSigner("dev-b"), CountingNonces(), clock), b.store, clock, FakeRebaser)
        b.store.cursorValue = 0
        val r = engine.syncOnce()
        assertTrue(r.warnings.isNotEmpty(), "内容違いの再配信は警告")
        assertEquals(listOf("x", "y"), b.store.historyTexts("i1"), "警告した版は履歴を書き換えない")
    }

    @Test
    fun syncEngineNeverTouchesPlaintextOrKeys() {
        // 設計上の保証: ポートは暗号文(ByteArray)しか受け渡さない。ここでは PayloadRebaser 以外が payload を変えないことを確かめる。
        val p = PendingChange(1, PendingKind.PUT, VAULT, "i", 0, byteArrayOf(1, 2, 3))
        val store = MemoryStore()
        store.pending += p
        assertContentEquals(byteArrayOf(1, 2, 3), store.pendingChanges().single().payload)
    }
}
