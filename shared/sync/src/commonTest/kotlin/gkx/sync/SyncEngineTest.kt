package gkx.sync

import gkx.domain.VaultRole
import gkx.platform.ManualClock
import kotlinx.coroutines.test.runTest
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalEncodingApi::class)
class SyncEngineTest {
    private class Client(
        val device: String,
        val server: Transport,
        proto: Int = 1,
        pageLimit: Int = 200,
        rebaser: PayloadRebaser = FakeRebaser,
        maxConflictRetries: Int = 5,
        val store: MemoryStore = MemoryStore(),
        restore: RestoreGuard = TestGuard,
    ) {
        val clock = ManualClock(1_800_000_000_000)
        val api = ApiClient(server, RecordingSigner(device), CountingNonces(), clock, proto = proto)
        val engine = SyncEngine(api, store, clock, rebaser, restore, maxConflictRetries = maxConflictRetries, pageLimit = pageLimit, clientProto = proto)
        suspend fun sync() = engine.syncOnce()
    }

    @Test
    fun pushesPendingAndPullsOthersEdits() = runTest {
        val server = MockServer()
        val a = Client("dev-a", server)
        val b = Client("dev-b", server)
        a.store.localEdit(item(1), "hello")
        val ra = a.sync()
        assertIs<SyncStatus.Idle>(ra.status)
        assertEquals(1, ra.pushed)
        assertEquals(0, a.store.pending.size, "送信が通ったらキューから外れる")
        assertEquals("hello", a.store.view(item(1)))

        val rb = b.sync()
        assertEquals(1, rb.pulled)
        assertEquals("hello", b.store.view(item(1)), "AD の版が一致して開ける")
        assertEquals(1L, b.store.cursor())
    }

    @Test
    fun offlineEditsStayQueuedAndAreSentAfterRecovery() = runTest {
        val server = MockServer()
        val a = Client("dev-a", server)
        server.online = false
        a.store.localEdit(item(1), "v1")
        a.store.localEdit(item(1), "v2")
        val off = a.sync()
        assertIs<SyncStatus.Offline>(off.status)
        assertIs<SyncStatus.Offline>(a.engine.status.value)
        assertEquals(2, a.store.pending.size, "オフライン中の編集はキューに残る")

        server.online = true
        val on = a.sync()
        assertIs<SyncStatus.Idle>(on.status)
        assertEquals(2, on.pushed)
        assertEquals(0, a.store.pending.size)
        assertEquals(listOf("v1", "v2"), a.store.historyTexts(item(1)))
        assertEquals(listOf(1L, 2L), server.ledger.history(item(1)).map { it.version }.reversed())
    }

    @Test
    fun twoClientsConvergeToSameContentAndOverwrittenVersionStaysInHistory() = runTest {
        val server = MockServer()
        val a = Client("dev-a", server)
        val b = Client("dev-b", server)
        a.store.localEdit(item(1), "base")
        a.sync(); b.sync()

        // 同時編集。A が先に送り、B は A の更新を取り込んだ後に自分の編集(古い土台)を送る → 409 → 再投稿
        a.store.localEdit(item(1), "from-A")
        b.store.localEdit(item(1), "from-B")
        a.sync()
        val rb = b.sync()
        assertEquals(1, rb.conflictsResolved, "土台が古い B の送信は 409 になり LWW で再投稿される")
        a.sync()

        val expected = listOf("base", "from-A", "from-B")
        assertEquals(expected, a.store.historyTexts(item(1)))
        assertEquals(expected, b.store.historyTexts(item(1)))
        assertEquals("from-B", a.store.view(item(1)))
        assertEquals("from-B", b.store.view(item(1)), "2 台が同じ内容に収束する")
        assertEquals(listOf(1L, 2L, 3L), b.store.versionNumbers(item(1)))
        assertEquals(3, server.ledger.history(item(1)).size)
        assertEquals(0, a.store.pending.size + b.store.pending.size)
    }

    @Test
    fun conflictAbsorbsLatestThenRepostsAndKeepsOverwrittenVersion() = runTest {
        val server = MockServer()
        val b = Client("dev-b", server)
        b.store.localEdit(item(1), "base")
        b.sync()
        // B の pull のあと push の前に、別端末(A)が書き込む(競合の再現)
        b.store.localEdit(item(1), "from-B")
        server.beforeWrite = { req ->
            if (req.method == "PUT" && server.ledger.history(item(1)).size == 1) {
                server.serverPut("dev-a", item(1), 1, FakeBlob.seal("from-A", 2))
            }
        }
        val r = b.sync()
        assertEquals(1, r.conflictsResolved)
        assertEquals(1, r.pushed)
        // 409 の最新(A の版 2)が B の履歴に入り、B の編集は版 3 として送られる。A の版は上書きされず残る
        assertEquals(listOf("base", "from-A", "from-B"), b.store.historyTexts(item(1)))
        assertEquals(listOf("from-B", "from-A", "base"), server.ledger.history(item(1)).map { FakeBlob.text(it.blob) })
        // 再暗号化された版 3 は AD(版番号)が一致する
        assertEquals("from-B", b.store.view(item(1)))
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
        b.store.localEdit(item(1), "base"); b.sync()
        b.store.localEdit(item(1), "b1")
        b.store.localEdit(item(1), "b2")
        var injected = false
        server.beforeWrite = {
            if (!injected) { injected = true; server.serverPut("dev-a", item(1), 1, FakeBlob.seal("from-A", 2)) }
        }
        val r = b.sync()
        assertEquals(2, r.pushed)
        assertEquals(listOf("base", "from-A", "b1", "b2"), b.store.historyTexts(item(1)), "後続の編集も新しい版番号で再暗号化されて並ぶ")
        assertEquals(listOf(1L, 2L, 3L, 4L), b.store.versionNumbers(item(1)))
    }

    @Test
    fun protocolOutOfRangeStopsSyncAndReportsUpdateRequired() = runTest {
        // クライアントが古すぎる
        val old = MockServer(proto = 3, minProto = 2)
        val c1 = Client("dev-a", old)
        c1.store.localEdit(item(1), "x")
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

    /** hello では範囲内と答えたが、本リクエストで 426 を返すサーバー(途中で更新された等)。 */
    private fun rejectingAfterHello(proto: Int, minProto: Int): Transport {
        val inner = MockServer()
        return Transport { req ->
            if (req.pathAndQuery.startsWith("/v1/sync")) {
                HttpResponseData(426, emptyMap(), """{"error":{"code":"unsupported_proto","message":"x"},"proto":$proto,"min_proto":$minProto}""".encodeToByteArray())
            } else inner.send(req)
        }
    }

    @Test
    fun protoRejectedAfterHelloIsReportedAsUpdateRequired() = runTest {
        // 426 の本文の範囲 [2, 3] に自分(1)が入っていない → アプリの更新が必要
        val c = Client("dev-a", rejectingAfterHello(proto = 3, minProto = 2))
        c.store.localEdit(I1, "x")
        val r = c.sync()
        assertEquals(SyncStatus.UpdateRequired(UpdateKind.APP, 3, 2), r.status)
        assertEquals(SyncStatus.UpdateRequired(UpdateKind.APP, 3, 2), c.engine.status.value)
        assertEquals(1, c.store.pending.size, "キューはそのまま")
    }

    @Test
    fun protoRejectedAfterHelloButInRangeBodyIsFailed() = runTest {
        // 自分(1)が [min=1, proto=1] に入っているのに 426 → 矛盾した応答なので Failed(更新を促さない)
        val c = Client("dev-a", rejectingAfterHello(proto = 1, minProto = 1))
        assertIs<SyncStatus.Failed>(c.sync().status)
    }

    @Test
    fun viewerWritesAreRejectedAndStayQueued() = runTest {
        val server = MockServer()
        server.roles["dev-v"] = VaultRole.VIEWER
        val a = Client("dev-a", server)
        val v = Client("dev-v", server)
        a.store.localEdit(item(1), "x"); a.sync()
        v.sync()
        v.store.localEdit(item(1), "hack")
        val r = v.sync()
        assertEquals(1, r.rejected)
        assertEquals("viewer_cannot_write", v.store.failed.values.single())
        assertEquals(1, v.store.pending.size)
        // 拒否された変更が残っている間は Idle にしない(利用者が気づけるように)
        assertEquals(SyncStatus.Incomplete(v.clock.nowEpochMillis(), rejected = 1, deferred = 0), r.status)
        val again = v.sync()
        assertEquals(0, again.rejected, "退避した変更は再送しない")
        assertEquals(1, again.rejectedTotal)
        assertIs<SyncStatus.Incomplete>(again.status)
        assertIs<SyncStatus.Incomplete>(v.engine.status.value)
        assertEquals(1, server.ledger.history(item(1)).size, "サーバーの版は増えない")
    }

    @Test
    fun deleteIsSentAsTombstoneAndPulled() = runTest {
        val server = MockServer()
        val a = Client("dev-a", server)
        val b = Client("dev-b", server)
        a.store.localEdit(item(1), "x"); a.sync(); b.sync()
        a.store.localDelete(item(1)); a.sync()
        val rb = b.sync()
        assertEquals(1, rb.pulled)
        assertEquals(listOf("x", "<deleted>"), b.store.historyTexts(item(1)))
        assertEquals(null, b.store.view(item(1)))
    }

    @Test
    fun pagesAreFollowedUntilNoMore() = runTest {
        val server = MockServer()
        val a = Client("dev-a", server)
        for (n in 1..5) a.store.localEdit(item(n), "t$n")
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
        a.store.localEdit(item(1), "x"); a.sync()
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
        a.store.localEdit(item(1), "x"); a.sync()
        a.store.localEdit(item(1), "y"); a.sync()
        // 受信側(B)が v2 を知っている状態で、同じ版番号・同じ seq・違う内容が配られる
        val tampered = Transport { req ->
            val res = server.send(req)
            if (req.pathAndQuery.startsWith("/v1/sync")) {
                val from = Base64.encode(FakeBlob.seal("y", 2))
                val to = Base64.encode(FakeBlob.seal("z", 2))
                val body = res.body.decodeToString()
                check(from in body) { "すり替える版が応答に無い" }
                HttpResponseData(res.status, res.headers, body.replace(from, to).encodeToByteArray())
            } else res
        }
        val b = Client("dev-b", server)
        b.sync()
        assertEquals(listOf("x", "y"), b.store.historyTexts(item(1)))
        val clock = ManualClock(0)
        val engine = SyncEngine(ApiClient(tampered, RecordingSigner("dev-b"), CountingNonces(), clock), b.store, clock, FakeRebaser, TestGuard)
        b.store.cursorValue = 0
        val r = engine.syncOnce()
        assertEquals(1, r.warnings.size, "内容違いの再配信は警告")
        assertEquals(0, r.pulled)
        assertEquals(listOf("x", "y"), b.store.historyTexts(item(1)), "警告した版は履歴を書き換えない")
    }

    @Test
    fun payloadIsSentVerbatimAndRebaserIsOnlyCalledOnConflict() = runTest {
        // 同期は暗号文を作り変えない: 競合が無ければ rebaser を呼ばず、キューの暗号文をそのまま送り、受信した暗号文をそのまま保存する
        val server = MockServer()
        val rebaser = LockableRebaser()
        val a = Client("dev-a", server, rebaser = rebaser)
        val payload = byteArrayOf(0, 1, 2, 3, -1, -128, 127)
        a.store.pending += PendingChange(1, PendingKind.PUT, VAULT, I1, 0, payload)
        assertEquals(1, a.sync().pushed)
        assertEquals(0, rebaser.calls)
        val sent = Json.parse(server.requests.single { it.method == "PUT" }.body.decodeToString()).obj("body")
        assertContentEquals(payload, Base64.decode(sent.str("blob")), "送信した暗号文はキューの中身そのまま")
        assertContentEquals(payload, server.ledger.history(I1).single().blob)
        val b = Client("dev-b", server, rebaser = rebaser)
        b.sync()
        assertContentEquals(payload, b.store.itemHistory(VAULT, I1).single().blob, "受信した暗号文もそのまま保存する")
        assertEquals(0, rebaser.calls)
    }

    // ---- MUST-4: 例外・キャンセルでも Syncing のまま残らない ----

    @Test
    fun exceptionInsideSyncBecomesFailedStatusAndNeverStaysSyncing() = runTest {
        val server = MockServer()
        val store = object : SyncStore by MemoryStore() {
            override fun cursor(): Long = throw IllegalStateException("db is broken: secret-detail")
        }
        val clock = ManualClock(0)
        val engine = SyncEngine(ApiClient(server, RecordingSigner("d"), CountingNonces(), clock), store, clock, FakeRebaser, TestGuard)
        val r = engine.syncOnce()
        assertEquals(SyncStatus.Failed("internal_error:IllegalStateException"), r.status, "例外は投げずに状態へ写す(文面は写さない)")
        assertEquals(r.status, engine.status.value)
    }

    @Test
    fun exceptionFromRebaserBecomesFailedStatus() = runTest {
        val server = MockServer()
        val b = Client("dev-b", server, rebaser = { _, _ -> throw IllegalStateException("boom") })
        b.store.localEdit(I1, "base"); b.sync()
        b.store.localEdit(I1, "mine")
        server.beforeWrite = { server.beforeWrite = null; server.serverPut("dev-a", I1, 1, FakeBlob.seal("from-A", 2)) }
        val r = b.sync()
        assertIs<SyncStatus.Failed>(r.status)
        assertIs<SyncStatus.Failed>(b.engine.status.value)
        assertEquals(1, b.store.pending.size, "キューは残る")
    }

    @Test
    fun cancellationRestoresPreviousStatusAndRethrows() = runTest {
        val server = MockServer()
        var cancel = false
        val t = Transport { req -> if (cancel) throw kotlinx.coroutines.CancellationException("cancelled") else server.send(req) }
        val c = Client("dev-a", t)
        val first = c.sync()
        assertIs<SyncStatus.Idle>(first.status)
        cancel = true
        val thrown = runCatching { c.sync() }.exceptionOrNull()
        assertTrue(thrown is kotlinx.coroutines.CancellationException, "キャンセルは握りつぶさない")
        assertEquals(first.status, c.engine.status.value, "同期前の状態へ戻る(Syncing のまま残らない)")
        cancel = false
        assertIs<SyncStatus.Idle>(c.sync().status, "次の同期は普通に動く(ロックも解放されている)")
    }

    @Test
    fun lockedRebaseKeepsChangeQueuedAndOtherItemsAreStillSent() = runTest {
        val server = MockServer()
        val rebaser = LockableRebaser()
        val b = Client("dev-b", server, rebaser = rebaser)
        b.store.localEdit(I1, "base"); b.sync()
        b.store.localEdit(I1, "mine-1")
        b.store.localEdit(I1, "mine-2")
        b.store.localEdit(I2, "other")
        server.beforeWrite = { server.beforeWrite = null; server.serverPut("dev-a", I1, 1, FakeBlob.seal("from-A", 2)) }
        rebaser.locked = true
        val r = b.sync()
        // ロック中でも同期は続く(ARCH §6.3): 競合したアイテムは次回に回し、ほかのアイテムは送る
        assertEquals(SyncStatus.Incomplete(b.clock.nowEpochMillis(), rejected = 0, deferred = 2), r.status)
        assertEquals(1, r.pushed, "別のアイテムは送られる")
        assertEquals(2, r.deferred)
        assertTrue(b.store.failed.isEmpty(), "恒久退避にはしない")
        assertEquals(listOf(1L, 2L), b.store.pending.map { it.baseVersion }, "キューは書き換えない")
        assertEquals(listOf("base", "from-A"), b.store.historyTexts(I1), "409 の最新は履歴に入る")

        rebaser.locked = false
        val r2 = b.sync()
        assertIs<SyncStatus.Idle>(r2.status)
        assertEquals(2, r2.pushed)
        assertEquals(listOf("base", "from-A", "mine-1", "mine-2"), b.store.historyTexts(I1))
    }

    @Test
    fun unrebasableChangeIsRejectedButLaterItemsContinue() = runTest {
        val server = MockServer()
        val b = Client("dev-b", server, rebaser = { _, _ -> RebaseResult.Failed("no_vault_key") })
        b.store.localEdit(I1, "base"); b.sync()
        b.store.localEdit(I1, "mine")
        b.store.localEdit(I2, "other")
        server.beforeWrite = { server.beforeWrite = null; server.serverPut("dev-a", I1, 1, FakeBlob.seal("from-A", 2)) }
        val r = b.sync()
        assertEquals(1, r.rejected)
        assertEquals("rebase_failed:no_vault_key", b.store.failed.values.single())
        assertEquals(1, r.pushed)
        assertIs<SyncStatus.Incomplete>(r.status)
    }

    // ---- MUST-3: 承認待ち・無効化は一時的、恒久的な拒否は別扱い ----

    @Test
    fun editsMadeWhilePendingAreSentAfterApproval() = runTest {
        val server = MockServer()
        server.memberStatus["dev-new"] = "pending"
        val n = Client("dev-new", server)
        n.store.localEdit(I1, "written while pending")
        n.store.localEdit(I2, "second")
        val r1 = n.sync()
        assertEquals(SyncStatus.AwaitingApproval, r1.status)
        assertEquals(SyncStatus.AwaitingApproval, n.engine.status.value)
        assertEquals(0, r1.rejected)
        assertEquals(2, r1.deferred)
        assertTrue(n.store.failed.isEmpty(), "承認待ちは恒久退避にしない")
        assertEquals(2, n.store.pendingChanges().size, "キューに残る")
        assertEquals(1, server.requests.count { it.method == "PUT" }, "最初の 403 で送信を打ち切る")
        assertEquals(SyncStatus.AwaitingApproval, n.sync().status, "何度同期しても残る")

        server.memberStatus.remove("dev-new") // 管理者が承認した
        val r2 = n.sync()
        assertIs<SyncStatus.Idle>(r2.status)
        assertEquals(2, r2.pushed, "承認後の次の同期で自動的に送られる")
        assertEquals(0, n.store.pending.size)
        assertEquals("written while pending", FakeBlob.text(server.ledger.history(I1).single().blob))
    }

    @Test
    fun disabledMemberKeepsQueueAndReportsMemberDisabled() = runTest {
        val server = MockServer()
        val a = Client("dev-a", server)
        a.store.localEdit(I1, "x")
        server.memberStatus["dev-a"] = "disabled"
        val r = a.sync()
        assertEquals(SyncStatus.MemberDisabled, r.status)
        assertTrue(a.store.failed.isEmpty())
        assertEquals(1, a.store.pendingChanges().size)
        server.memberStatus.remove("dev-a")
        assertEquals(1, a.sync().pushed)
    }

    @Test
    fun forbiddenOnPullIsMappedForPendingAndDisabledMembers() = runTest {
        for ((code, want) in listOf("member_not_approved" to SyncStatus.AwaitingApproval, "member_disabled" to SyncStatus.MemberDisabled)) {
            val inner = MockServer()
            val t = Transport { req ->
                if (req.pathAndQuery.startsWith("/v1/sync")) HttpResponseData(403, emptyMap(), """{"error":{"code":"$code","message":"x"}}""".encodeToByteArray())
                else inner.send(req)
            }
            assertEquals(want, Client("dev-a", t).sync().status)
        }
    }

    @Test
    fun conflictRetryLimitDefersInsteadOfRejecting() = runTest {
        val server = MockServer()
        val b = Client("dev-b", server, maxConflictRetries = 1)
        b.store.localEdit(I1, "base"); b.sync()
        b.store.localEdit(I1, "mine")
        // 送るたびに別端末が先に書く(競合が続く)
        var busy = true
        server.beforeWrite = { if (busy) server.serverPut("dev-a", I1, server.ledger.history(I1).first().version, FakeBlob.seal("A", server.ledger.history(I1).first().version + 1)) }
        val r = b.sync()
        assertEquals(1, r.deferred)
        assertEquals(0, r.rejected)
        assertTrue(b.store.failed.isEmpty(), "一時的な競合の連続は恒久退避にしない")
        assertEquals(1, b.store.pendingChanges().size)
        assertIs<SyncStatus.Incomplete>(r.status)
        busy = false
        val r2 = b.sync()
        assertEquals(1, r2.pushed, "次の同期で送られる")
        assertIs<SyncStatus.Idle>(r2.status)
        assertEquals("mine", b.store.view(I1))
    }

    // ---- 段 2: PUT の冪等・pull の検証 ----

    @Test
    fun lostPutResponseDoesNotCreateDuplicateVersion() = runTest {
        val server = MockServer()
        val a = Client("dev-a", server)
        a.store.localEdit(I1, "base"); a.sync()
        a.store.localEdit(I1, "edit")
        server.loseNextWriteResponse = true
        assertIs<SyncStatus.Offline>(a.sync().status)
        assertEquals(1, a.store.pending.size, "応答を失ったので未送信のまま")
        assertEquals(2, server.ledger.history(I1).size, "サーバーは受理している")

        val r = a.sync()
        assertIs<SyncStatus.Idle>(r.status)
        assertEquals(0, r.conflictsResolved)
        assertEquals(0, a.store.pending.size, "確定済みとして外れる")
        assertEquals(2, server.ledger.history(I1).size, "同じ内容の版がもう 1 つできない")
        assertEquals(listOf("base", "edit"), a.store.historyTexts(I1))
    }

    @Test
    fun lostPutResponseIsRecognisedEvenAfterAnotherDeviceWroteOnTop() = runTest {
        val server = MockServer()
        val a = Client("dev-a", server)
        a.store.localEdit(I1, "base"); a.sync()
        a.store.localEdit(I1, "edit")
        server.loseNextWriteResponse = true
        a.sync()
        server.serverPut("dev-b", I1, 2, FakeBlob.seal("from-B", 3))
        val r = a.sync()
        assertEquals(0, a.store.pending.size)
        assertEquals(0, r.conflictsResolved, "自分の版は確定済みなので再投稿しない")
        assertEquals(3, server.ledger.history(I1).size)
        assertEquals("from-B", a.store.view(I1))
    }

    @Test
    fun lostDeleteResponseIsNotResent() = runTest {
        val server = MockServer()
        val a = Client("dev-a", server)
        a.store.localEdit(I1, "base"); a.sync()
        a.store.localDelete(I1)
        server.loseNextWriteResponse = true
        a.sync()
        val r = a.sync()
        assertIs<SyncStatus.Idle>(r.status)
        assertEquals(0, a.store.pending.size)
        assertEquals(2, server.ledger.history(I1).size)
    }

    /** `/v1/sync` の応答の本文を書き換えるサーバー。 */
    private fun rewritingSync(server: MockServer, rewrite: (String) -> String) = Transport { req ->
        val res = server.send(req)
        if (req.pathAndQuery.startsWith("/v1/sync")) HttpResponseData(res.status, res.headers, rewrite(res.body.decodeToString()).encodeToByteArray()) else res
    }

    private suspend fun seeded(): MockServer {
        val server = MockServer()
        val a = Client("dev-a", server)
        a.store.localEdit(I1, "x"); a.sync()
        a.store.localEdit(I1, "y"); a.sync()
        return server
    }

    @Test
    fun pullRejectsChangeSeqThatDiffersFromItemSeq() = runTest {
        val server = seeded()
        // 変更の seq は 2 のまま、版の seq だけ別の値にする
        val b = Client("dev-b", rewritingSync(server) { it.replace("\"version\":2,\"seq\":2", "\"version\":2,\"seq\":1") })
        val r = b.sync()
        assertIs<SyncStatus.Failed>(r.status)
        assertEquals(0L, b.store.cursor(), "ページ全体を適用しない")
        assertTrue(b.store.historyTexts(I1).isEmpty())
    }

    @Test
    fun pullRejectsSeqOutsideSinceAndCursor() = runTest {
        val server = seeded()
        // cursor(2) より大きい seq
        val over = Client("dev-b", rewritingSync(server) { it.replace("{\"seq\":2,", "{\"seq\":9,").replace("\"version\":2,\"seq\":2", "\"version\":2,\"seq\":9") })
        assertIs<SyncStatus.Failed>(over.sync().status)
        assertEquals(0L, over.store.cursor())
        // since(1)以下の seq を混ぜる(適用済みの範囲への差し込み)
        val c = Client("dev-c", server)
        c.store.cursorValue = 1
        val stale = SyncEngine(
            ApiClient(rewritingSync(server) { it.replace("{\"seq\":2,", "{\"seq\":1,").replace("\"version\":2,\"seq\":2", "\"version\":2,\"seq\":1") }, RecordingSigner("dev-c"), CountingNonces(), c.clock),
            c.store, c.clock, FakeRebaser, TestGuard,
        )
        assertIs<SyncStatus.Failed>(stale.syncOnce().status)
        assertEquals(1L, c.store.cursor())
    }

    @Test
    fun pullRejectsCursorBeyondHeadSeq() = runTest {
        val server = seeded()
        val b = Client("dev-b", rewritingSync(server) { it.replace("\"cursor\":2", "\"cursor\":50") })
        assertIs<SyncStatus.Failed>(b.sync().status)
        assertEquals(0L, b.store.cursor(), "カーソルを先へ飛ばさせない")
    }

    @Test
    fun receivedVersionWhoseSeqIsUsedByAnotherItemIsNotApplied() = runTest {
        val server = MockServer()
        val a = Client("dev-a", server)
        a.store.localEdit(I1, "x"); a.sync()
        a.store.localEdit(I2, "y"); a.sync()
        val b = Client("dev-b", server)
        // 手元に「seq 2 は別のアイテムの版」という記録がある状態で、同じ seq の版が届く
        b.store.putItemVersion(VAULT, item(9), gkx.domain.ItemVersion(1, 2, FakeBlob.seal("known", 1), false, memberOf("dev-a"), 1))
        val r = b.sync()
        assertEquals(1, r.pulled)
        assertEquals(1, r.warnings.size, "seq の衝突は警告して適用しない")
        assertTrue(b.store.historyTexts(I2).isEmpty())
        assertEquals(listOf("known"), b.store.historyTexts(item(9)), "既存の版は上書きされない")
    }

    // ---- T142: 新規作成(土台 0)が、最新が削除のアイテムに当たったら封じ直さない ----

    @Test
    fun createOnDeletedItemIsRejectedInsteadOfRebasedOntoTheTombstone() = runTest {
        val server = MockServer()
        val a = Client("dev-a", server)
        a.store.localEdit(item(1), "v1")
        a.sync()
        a.store.localDelete(item(1))
        a.sync()

        val b = Client("dev-b", server)
        b.store.pending += PendingChange(100, PendingKind.PUT, VAULT, item(1), 0, FakeBlob.seal("revived", 1))
        b.store.pending += PendingChange(101, PendingKind.PUT, VAULT, item(1), 1, FakeBlob.seal("revived-2", 2))
        b.store.pending += PendingChange(102, PendingKind.PUT, VAULT, item(2), 0, FakeBlob.seal("other", 1))
        val r = b.sync()
        assertEquals(2, r.rejected, "同じアイテムの後続も一緒に退避する")
        assertEquals(1, r.pushed, "ほかのアイテムは送る")
        assertEquals(0, r.conflictsResolved)
        assertIs<SyncStatus.Incomplete>(r.status)
        assertEquals(mapOf(100L to "deleted_on_server", 101L to "deleted_on_server"), b.store.failed.toMap())
        assertEquals(2, server.ledger.history(item(1)).size, "版 3 はできない")
        assertEquals(null, b.store.view(item(1)))
    }

    @Test
    fun editWithNonZeroBaseOnDeletedItemStillFollowsLastWriterWins() = runTest {
        // 人間の決定(T142 案 a)の範囲は土台 0 だけ。編集(土台 1 以上)と削除の競合は従来どおり後勝ち
        val server = MockServer()
        val a = Client("dev-a", server)
        val b = Client("dev-b", server)
        a.store.localEdit(item(1), "v1")
        a.sync(); b.sync()
        a.store.localDelete(item(1))
        b.store.localEdit(item(1), "edited-offline")
        a.sync()
        val r = b.sync()
        assertEquals(0, r.rejected)
        assertEquals(1, r.pushed)
        assertEquals("edited-offline", b.store.view(item(1)))
    }

    @Test
    fun lostResponseOfCreateFollowedByDeleteIsNotReportedAsRejected() = runTest {
        // 自分の作成が確定済み(応答を失った)で、その後に削除された: 確定済みとして外すだけ(退避しない)
        val server = MockServer()
        val a = Client("dev-a", server)
        a.store.localEdit(item(1), "v1")
        server.loseNextWriteResponse = true
        a.sync()
        assertEquals(1, a.store.pending.size)
        val b = Client("dev-b", server)
        b.sync()
        b.store.localDelete(item(1))
        b.sync()
        val r = a.sync()
        assertEquals(0, r.rejected)
        assertEquals(0, a.store.pending.size)
        assertTrue(a.store.failed.isEmpty())
    }
}
