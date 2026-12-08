package gkx.sync

import gkx.domain.RestoreRejectReason
import gkx.platform.ManualClock
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** サーバー復元後の再同期(ARCH 付録 B.3a、T73)。模擬サーバーで検出・巻き戻し・退避・取り消しを確かめる。 */
class RestoreSyncTest {
    private val nowSec = 1_800_000_000L

    private class Client(
        device: String,
        val server: Transport,
        val store: MemoryStore = MemoryStore(),
        restore: RestoreGuard = TestGuard,
        nowMillis: Long = 1_800_000_000_000,
    ) {
        val clock = ManualClock(nowMillis)
        val engine = SyncEngine(ApiClient(server, RecordingSigner(device), CountingNonces(), clock), store, clock, FakeRebaser, restore)
        suspend fun sync() = engine.syncOnce()
    }

    /**
     * 系統 RID0 で seq 1〜2(バックアップの時点)、その後 seq 3〜5 を書いた端末 A。
     * seq 3 = I1 v2「a2」、seq 4 = I3 v1「c1」、seq 5 = I2 v2(削除)。A のカーソルは 5。
     */
    private suspend fun lineage(): Pair<MockServer, Client> {
        val server = MockServer()
        val a = Client("dev-a", server)
        a.store.localEdit(I1, "a1"); a.store.localEdit(I2, "b1"); a.sync()
        a.store.localEdit(I1, "a2"); a.store.localEdit(item(3), "c1"); a.store.localDelete(I2); a.sync()
        a.sync()
        assertEquals(5L, a.store.cursor())
        assertEquals(RID0, a.store.restore.restoreId, "初回の同期でサーバーの系統を採用している")
        return server to a
    }

    private fun MemoryStore.snapshot() = listOf(cursor(), restore, orphans.size, listOf(I1, I2, item(3)).map { historyTexts(it) })

    private fun requestsAfter(server: MockServer, from: Int) = server.requests.drop(from).map { "${it.method} ${it.pathAndQuery.substringBefore('?')}" }

    // ---- 正当な復元(宣言あり) ----

    @Test
    fun validDeclarationRewindsPullsAndKeepsLaterVersionsInOrphans() = runTest {
        val (server, a) = lineage()
        server.restoreFromBackup(2, RID1)
        server.declaration = server.declarationJson(baseRestoreId = RID0, headSeq = 2, declaredAt = nowSec)
        a.store.localEdit(I1, "offline") // 復元の前後に溜まっていた未送信の編集(土台は v2)

        val r = a.sync()
        assertIs<SyncStatus.Idle>(r.status, "warnings=${r.warnings}")
        assertEquals(3, r.rewound, "seq 3〜5 の確定版を退避した")
        assertEquals(RestoreRewind(RID1, cutSeq = 2, newCursor = 2, newRestoreHeadSeq = 2, newDeclaredAtFloor = nowSec), a.store.lastRewind)
        assertEquals(RestoreSyncState(RID1, 2, nowSec, RID1, ResyncPhase.REPLAN), a.store.restore, "pull が済み、送り直しの計画待ち")
        assertEquals(ResyncPhase.REPLAN, r.resyncPhase)
        assertEquals(3, r.orphansRemaining)

        // 復元点より後の版は 1 件も消えていない(退避にある)
        val orphaned = a.store.orphans.map { Triple(it.itemId, it.v.version, if (it.v.deleted) "<deleted>" else FakeBlob.open(it.v.blob, it.v.version)) }
        assertEquals(setOf(Triple(I1, 2L, "a2"), Triple(item(3), 1L, "c1"), Triple(I2, 2L, "<deleted>")), orphaned.toSet())
        assertTrue(a.store.orphans.all { it.restoreId == RID1 })
        // 未送信の編集は消えず、サーバーの最新(v1)を土台に作り直して送られた
        assertEquals(1, r.pushed)
        assertEquals(listOf("a1", "offline"), a.store.historyTexts(I1))
        assertEquals("offline", FakeBlob.open(server.ledger.history(I1).first().blob, 2))
        assertEquals(listOf("b1"), a.store.historyTexts(I2), "復元点の状態(削除の前)に戻っている")
        assertTrue(a.store.historyTexts(item(3)).isEmpty())
    }

    // ---- 宣言なし → 確認待ち ----

    @Test
    fun missingDeclarationIsRestorePendingWithoutAnyPullOrPushAndOutboxStays() = runTest {
        val (server, a) = lineage()
        server.restoreFromBackup(2, RID1)
        a.store.localEdit(I1, "offline")
        val before = a.store.snapshot()
        val from = server.requests.size

        val r = a.sync()
        assertEquals(SyncStatus.RestorePending, r.status)
        assertEquals(SyncStatus.RestorePending, a.engine.status.value)
        assertEquals(listOf("GET /v1/hello", "GET /v1/restore-declaration"), requestsAfter(server, from), "pull(/v1/sync)も push も出さない")
        assertEquals(1, a.store.pendingChanges().size, "Outbox は残る")
        assertEquals(before, a.store.snapshot(), "何も変えない")

        // ローカルの編集は続けられる
        a.store.localEdit(I2, "while-pending")
        assertEquals(SyncStatus.RestorePending, a.sync().status)
        assertEquals(2, a.store.pendingChanges().size)

        // 管理者が宣言すると、次の同期で巻き戻して進む
        server.declaration = server.declarationJson(baseRestoreId = RID0, headSeq = 2, declaredAt = nowSec)
        val r2 = a.sync()
        assertIs<SyncStatus.Idle>(r2.status, "warnings=${r2.warnings}")
        assertEquals(3, r2.rewound)
        assertEquals(2, r2.pushed)
    }

    // ---- 偽の宣言 → RollbackSuspected、何も変えない ----

    @Test
    fun forgedDeclarationsAreRollbackSuspectedWithDistinctReasonsAndChangeNothing() = runTest {
        val floor = nowSec - 86_400 // 初回の同期で採用した下限
        val cases = listOf<Pair<RestoreRejectReason, (MockServer) -> String>>(
            RestoreRejectReason.BAD_SIGNATURE to { s -> s.declarationJson(headSeq = 2, declaredAt = nowSec, sig = ByteArray(64) { 2 }) },
            RestoreRejectReason.RESTORE_ID_MISMATCH to { s -> s.declarationJson(restoreId = RID2, headSeq = 2, declaredAt = nowSec) },
            RestoreRejectReason.SERVER_ID_MISMATCH to { s -> s.declarationJson(serverId = OTHER_SERVER_ID, headSeq = 2, declaredAt = nowSec) },
            RestoreRejectReason.DECLARATION_REPLAYED to { s -> s.declarationJson(headSeq = 2, declaredAt = floor) },
            RestoreRejectReason.DECLARED_AT_IN_FUTURE to { s -> s.declarationJson(headSeq = 2, declaredAt = nowSec + 86_401) },
            RestoreRejectReason.OLDER_THAN_DECLARED to { s -> s.declarationJson(headSeq = 3, declaredAt = nowSec) },
        )
        for ((reason, decl) in cases) {
            val (server, a) = lineage()
            server.restoreFromBackup(2, RID1)
            server.declaration = decl(server)
            a.store.localEdit(I1, "offline")
            val before = a.store.snapshot()
            val from = server.requests.size
            val r = a.sync()
            val st = assertIs<SyncStatus.RollbackSuspected>(r.status, reason.wire)
            assertEquals(reason, st.kind, reason.wire)
            assertEquals(before, a.store.snapshot(), "${reason.wire}: 何も変えない")
            assertEquals(0, a.store.rewindCalls)
            assertTrue(requestsAfter(server, from).none { it.startsWith("PUT") || it.startsWith("DELETE") }, "${reason.wire}: push しない")
            assertEquals(1, a.store.pendingChanges().size)
            assertEquals(reason, assertIs<SyncStatus.RollbackSuspected>(a.sync().status).kind, "自動の再試行では解消しない")
        }
    }

    @Test
    fun verifierExceptionIsTreatedAsBadSignature() = runTest {
        val (server, a0) = lineage()
        server.restoreFromBackup(2, RID1)
        server.declaration = server.declarationJson(headSeq = 2, declaredAt = nowSec)
        val throwing = RestoreGuard(SERVER_ID) { throw IllegalArgumentException("形式が不正な ID") }
        val a = Client("dev-a", server, a0.store, throwing)
        assertEquals(RestoreRejectReason.BAD_SIGNATURE, assertIs<SyncStatus.RollbackSuspected>(a.sync().status).kind)
        assertEquals(0, a.store.rewindCalls)
    }

    @Test
    fun malformedRestoreIdsFromServerStopTheSync() = runTest {
        val (server, a0) = lineage()
        server.restoreFromBackup(2, RID1)
        server.declaration = server.declarationJson(headSeq = 2, declaredAt = nowSec).replace(RID0, RID0.uppercase())
        val r = a0.sync()
        assertIs<SyncStatus.Failed>(r.status, "宣言の base_restore_id が正規形でない")
        assertEquals(0, a0.store.rewindCalls)
        // hello の restore_id / server_id が正規形でない
        for (bad in listOf(RID1.uppercase(), "short")) {
            val rewriting = Transport { req ->
                val res = server.send(req)
                if (req.pathAndQuery == "/v1/hello") HttpResponseData(res.status, res.headers, res.body.decodeToString().replace(RID1, bad).encodeToByteArray()) else res
            }
            val a = Client("dev-a", rewriting, a0.store)
            assertIs<SyncStatus.Failed>(a.sync().status, bad)
        }
        val badServerId = Transport { req ->
            val res = server.send(req)
            if (req.pathAndQuery == "/v1/hello") HttpResponseData(res.status, res.headers, res.body.decodeToString().replace(SERVER_ID, "srv-1").encodeToByteArray()) else res
        }
        assertIs<SyncStatus.Failed>(Client("dev-a", badServerId, a0.store).sync().status)
        assertEquals(0, a0.store.rewindCalls)
    }

    // ---- 同じ系統の巻き戻し(宣言なしで head_seq が戻る)→ 従来どおり ----

    @Test
    fun rollbackWithinSameLineageIsStillRollbackSuspectedEvenWithADeclaration() = runTest {
        val (server, a) = lineage()
        server.restoreFromBackup(2, RID0) // restore_id を変えずに古い状態を見せる(侵害されたサーバー)
        val before = a.store.snapshot()
        val r = a.sync()
        assertEquals(RestoreRejectReason.HEAD_SEQ_REGRESS, assertIs<SyncStatus.RollbackSuspected>(r.status).kind)
        assertEquals(before, a.store.snapshot())
        // 正しい署名の宣言が添えられていても巻き戻さない
        server.declaration = server.declarationJson(restoreId = RID0, headSeq = 2, declaredAt = nowSec)
        assertEquals(RestoreRejectReason.HEAD_SEQ_REGRESS, assertIs<SyncStatus.RollbackSuspected>(a.sync().status).kind)
        assertEquals(0, a.store.rewindCalls)
        assertEquals(before, a.store.snapshot())
    }

    @Test
    fun sameLineageBelowAcceptedRestoreHeadIsDetectedForADeviceBehind() = runTest {
        val server = MockServer()
        repeat(3) { server.serverPut("dev-x", item(it + 1), 0, FakeBlob.seal("s$it", 1)) }
        val store = MemoryStore()
        store.restore = RestoreSyncState(RID0, restoreHeadSeq = 5, declaredAtFloor = nowSec - 10, declarationRecordedFor = RID0)
        store.cursorValue = 1 // カーソルは復元点より手前
        val r = Client("dev-b", server, store).sync()
        assertEquals(RestoreRejectReason.HEAD_SEQ_REGRESS, assertIs<SyncStatus.RollbackSuspected>(r.status).kind)
        assertEquals(1L, store.cursor())
    }

    // ---- 別の系統(cut = 0)→ 全件を取り直し、同じ版は退避から戻る ----

    @Test
    fun otherLineageRefetchesEverythingAndSameVersionsAreReclaimed() = runTest {
        val (server, a) = lineage()
        server.restoreFromBackup(2, RID1)
        server.declaration = server.declarationJson(restoreId = RID1, baseRestoreId = RID0, headSeq = 2, declaredAt = nowSec)
        assertIs<SyncStatus.Idle>(a.sync().status)
        assertEquals(3, a.store.orphans.size)
        // 系統 RID0 で取ったバックアップ(seq 2 まで)に、もう一度戻す。端末は RID1 に居るので共通部分を seq で判断できない
        server.restoreFromBackup(2, RID2)
        server.declaration = server.declarationJson(restoreId = RID2, baseRestoreId = RID0, headSeq = 2, declaredAt = nowSec + 10)
        val r = a.sync()
        assertIs<SyncStatus.Idle>(r.status, "warnings=${r.warnings}")
        assertEquals(0L, a.store.lastRewind!!.cutSeq)
        assertEquals(0L, a.store.lastRewind!!.newCursor)
        assertEquals(2, r.rewound, "手元の確定版(seq 1, 2)を全部退避して")
        assertEquals(2, r.pulled, "全件を取り直し")
        assertEquals(2, r.reclaimed, "同じ版番号・同じ暗号文の版は退避から戻る")
        assertEquals(3, r.orphansRemaining, "前回の退避はそのまま")
        assertEquals(listOf("a1"), a.store.historyTexts(I1))
        assertEquals(listOf("b1"), a.store.historyTexts(I2))
        assertEquals(2L, a.store.cursor())
        assertEquals(RestoreSyncState(RID2, 2, nowSec + 10, RID2, ResyncPhase.REPLAN), a.store.restore)
    }

    @Test
    fun differentContentWithSameVersionIsNotReclaimed() = runTest {
        val (server, a) = lineage()
        server.restoreFromBackup(2, RID1)
        // 復元後に別の端末が先に I1 v2 を書いた(A の退避した v2 とは別の内容)
        server.serverPut("dev-x", I1, 1, FakeBlob.seal("x2", 2))
        server.declaration = server.declarationJson(headSeq = 2, declaredAt = nowSec)
        val r = a.sync()
        assertIs<SyncStatus.Idle>(r.status)
        assertEquals(0, r.reclaimed)
        assertEquals(listOf("a1", "x2"), a.store.historyTexts(I1), "サーバーの版が現行値")
        assertTrue(a.store.orphans.any { it.itemId == I1 && FakeBlob.open(it.v.blob, 2) == "a2" }, "自分の版は退避に残る")
    }

    // ---- 受け入れの後で中断しても続きから進み、二重に退避しない ----

    @Test
    fun interruptionAfterAcceptanceResumesWithoutDoubleOrphaning() = runTest {
        val (server, a0) = lineage()
        server.restoreFromBackup(2, RID1)
        server.declaration = server.declarationJson(headSeq = 2, declaredAt = nowSec)
        var syncCalls = 0
        val flaky = Transport { req ->
            // 1 件目の /v1/sync は判定用(head_seq を得る)。2 件目(巻き戻した後の pull)で通信が切れる
            if (req.pathAndQuery.startsWith("/v1/sync") && ++syncCalls == 2) throw RuntimeException("offline")
            server.send(req)
        }
        val a = Client("dev-a", flaky, a0.store)
        val r1 = a.sync()
        assertIs<SyncStatus.Offline>(r1.status)
        assertEquals(3, r1.rewound)
        assertEquals(ResyncPhase.PULLING, a.store.restore.phase, "段階を保存している")
        assertEquals(ResyncPhase.PULLING, r1.resyncPhase)
        assertEquals(2L, a.store.cursor())

        val r2 = a0.sync()
        assertIs<SyncStatus.Idle>(r2.status)
        assertEquals(0, r2.rewound, "受け入れは繰り返さない")
        assertEquals(1, a.store.rewindCalls)
        assertEquals(3, a.store.orphans.size, "二重に退避しない")
        assertEquals(ResyncPhase.REPLAN, a.store.restore.phase)
    }

    @Test
    fun noOrphansLeftMeansPhaseReturnsToNone() = runTest {
        val server = MockServer()
        val a = Client("dev-a", server)
        a.store.localEdit(I1, "a1"); a.sync(); a.sync()
        server.restoreFromBackup(1, RID1) // 復元点より後の変更が無い
        server.declaration = server.declarationJson(headSeq = 1, declaredAt = nowSec)
        val r = a.sync()
        assertIs<SyncStatus.Idle>(r.status)
        assertEquals(0, r.rewound)
        assertEquals(ResyncPhase.NONE, a.store.restore.phase)
        assertEquals(RID1, a.store.restore.restoreId)
    }

    // ---- 系統の変化を pull の途中で検出する ----

    @Test
    fun lineageChangeSeenOnlyInSyncPageIsNotApplied() = runTest {
        val (server, a0) = lineage()
        server.restoreFromBackup(2, RID1)
        server.serverPut("dev-x", item(9), 0, FakeBlob.seal("new", 1))
        // hello だけは古い restore_id を返す(hello と sync の間に復元された状況)
        val staleHello = Transport { req ->
            val res = server.send(req)
            if (req.pathAndQuery == "/v1/hello") HttpResponseData(res.status, res.headers, res.body.decodeToString().replace(RID1, RID0).encodeToByteArray()) else res
        }
        val a = Client("dev-a", staleHello, a0.store)
        val before = a.store.snapshot()
        assertEquals(SyncStatus.RestorePending, a.sync().status)
        assertEquals(before, a.store.snapshot(), "系統の違うページは適用しない")
        assertTrue(a.store.historyTexts(item(9)).isEmpty())
        server.declaration = server.declarationJson(headSeq = 2, declaredAt = nowSec)
        val r = a.sync()
        assertIs<SyncStatus.Idle>(r.status)
        assertEquals(3, r.rewound)
        assertEquals(listOf("new"), a.store.historyTexts(item(9)))
    }

    // ---- 保存値が未設定の端末 ----

    @Test
    fun unsetDeviceAdoptsServerLineageOnlyWhenHeadIsNotBehind() = runTest {
        val server = MockServer()
        server.restoreId = RID1
        server.serverPut("dev-x", I1, 0, FakeBlob.seal("x", 1))
        // 新しい端末(カーソル 0): そのまま採用し、下限は「今 − 1 日」
        val fresh = Client("dev-new", server)
        assertIs<SyncStatus.Idle>(fresh.sync().status)
        assertEquals(RestoreSyncState(RID1, 0, nowSec - 86_400, null, ResyncPhase.NONE), fresh.store.restore)
        // この機能より前のビルドの端末: カーソルがサーバーより先なら採用しない(従来の巻き戻し検出)
        val old = MemoryStore().apply { cursorValue = 5 }
        val r = Client("dev-old", server, old).sync()
        assertEquals(RestoreRejectReason.HEAD_SEQ_REGRESS, assertIs<SyncStatus.RollbackSuspected>(r.status).kind)
        assertNull(old.restore.restoreId)
        assertEquals(5L, old.cursor())
    }

    // ---- 同じ系統で宣言を後から記録する(復元の直後・宣言の前に登録した端末)----

    @Test
    fun declarationForCurrentLineageRaisesFloorAndHeadWithoutRewinding() = runTest {
        val server = MockServer()
        server.restoreId = RID1
        repeat(3) { server.serverPut("dev-x", item(it + 1), 0, FakeBlob.seal("s$it", 1)) }
        val b = Client("dev-b", server)
        b.store.restore = RestoreSyncState(RID1, 0, nowSec - 86_400, null)
        assertIs<SyncStatus.Idle>(b.sync().status)

        // 偽の署名の宣言: 記録しない(警告だけ。同期は続ける)
        server.declaration = server.declarationJson(restoreId = RID1, headSeq = 3, declaredAt = nowSec + 5, sig = ByteArray(64) { 2 })
        val bad = b.sync()
        assertIs<SyncStatus.Idle>(bad.status)
        assertEquals(1, bad.warnings.size)
        assertEquals(RestoreSyncState(RID1, 0, nowSec - 86_400, null), b.store.restore)

        server.declaration = server.declarationJson(restoreId = RID1, headSeq = 3, declaredAt = nowSec + 5)
        val ok = b.sync()
        assertIs<SyncStatus.Idle>(ok.status)
        assertEquals(RestoreSyncState(RID1, 3, nowSec + 5, RID1), b.store.restore, "下限と restore_head_seq だけを引き上げる")
        assertEquals(0, b.store.rewindCalls)
        assertEquals(3L, b.store.cursor())
        // 記録済みなら取りに行かない
        val from = server.requests.size
        b.sync()
        assertTrue(requestsAfter(server, from).none { it.endsWith("/v1/restore-declaration") })
    }

    // ---- ベクタ restore_acceptance.json(18 件)を同期エンジン経由で ----

    @Test
    fun engineFollowsRestoreAcceptanceVectors() = runTest {
        val vectors = Json.parse(VectorFiles.restoreAcceptance).obj("v")["vectors"].list("vectors").map { it.obj("vec") }
        for (v in vectors) {
            val id = v.str("id")
            val input = v["input"].obj("input")
            val local = input["local"].obj("local")
            val srv = input["server"].obj("server")
            val decl = input["declaration"] as Map<*, *>?
            val expected = v["expected"].obj("expected")

            val server = MockServer()
            server.serverId = local.str("server_id")
            server.restoreId = srv.str("restore_id")
            repeat(srv.long("head_seq").toInt()) { server.serverPut("dev-x", item(it + 1), 0, FakeBlob.seal("s$it", 1)) }
            if (decl != null) {
                @Suppress("UNCHECKED_CAST")
                val d = decl as Map<String, Any?>
                server.declaration = server.declarationJson(
                    restoreId = d.str("restore_id"), baseRestoreId = d.str("base_restore_id"), headSeq = d.long("head_seq"),
                    declaredAt = d.long("declared_at"), serverId = d.str("server_id"),
                    sig = if (d.bool("signature_valid")) GOOD_SIG else ByteArray(64) { 2 },
                )
            }
            val store = MemoryStore()
            store.cursorValue = local.long("cursor")
            store.restore = RestoreSyncState(local.str("restore_id"), local.long("restore_head_seq"), local.long("declared_at_floor"), local.str("restore_id"))
            val client = Client("dev-v", server, store, RestoreGuard(local.str("server_id"), FakeVerifier()), local.long("now") * 1000)
            val from = server.requests.size
            val r = client.sync()
            when (expected.str("action")) {
                "proceed" -> {
                    assertIs<SyncStatus.Idle>(r.status, id)
                    assertEquals(0, store.rewindCalls, id)
                }
                "pending" -> {
                    assertEquals(SyncStatus.RestorePending, r.status, id)
                    assertTrue(requestsAfter(server, from).none { it.startsWith("GET /v1/sync") }, id)
                }
                "reject" -> {
                    assertEquals(expected.str("reason"), assertIs<SyncStatus.RollbackSuspected>(r.status, id).kind.wire, id)
                    assertEquals(0, store.rewindCalls, id)
                    assertEquals(local.long("cursor"), store.cursor(), id)
                }
                "accept" -> {
                    assertIs<SyncStatus.Idle>(r.status, id)
                    assertEquals(
                        RestoreRewind(
                            srv.str("restore_id"), expected.long("cut_seq"), expected.long("new_cursor"),
                            expected.long("new_restore_head_seq"), expected.long("new_declared_at_floor"),
                        ),
                        store.lastRewind, id,
                    )
                    assertEquals(srv.str("restore_id"), store.restore.restoreId, id)
                    assertEquals(srv.long("head_seq"), store.cursor(), "$id: 巻き戻した後、末尾まで pull する")
                }
                else -> error("未知の action: $id")
            }
        }
        assertEquals(18, vectors.size)
    }
}
