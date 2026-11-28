package gkx.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RollbackDetectorTest {
    @Test
    fun rollbackDetectionVectors() {
        var n = 0
        for (v in vectors(VectorFiles.rollbackDetection)) {
            val i = v["input"]
            val expected = when (v["expected"]["action"].str) {
                "apply" -> SyncAction.APPLY
                "warn_rollback" -> SyncAction.WARN_ROLLBACK
                else -> error("未知の action")
            }
            val actual = RollbackDetector.check(
                i["known_item_version"].long, i["known_cursor"].long, i["received_version"].long, i["received_seq"].long,
            )
            assertEquals(expected, actual, v["id"].str)
            n++
        }
        assertEquals(6, n)
    }

    @Test
    fun historyAppliesInOrderAndRejectsRollback() {
        val h = ItemHistory()
        var cursor = 0L
        fun v(version: Long, seq: Long, b: Int = version.toInt()) = ItemVersion(version, seq, byteArrayOf(b.toByte()))

        for ((ver, seq) in listOf(1L to 1L, 2L to 3L, 3L to 4L)) {
            assertEquals(ApplyOutcome.Applied, h.offer(v(ver, seq), cursor))
            cursor = seq
        }
        assertEquals(3, h.knownVersion)
        // 版の逆行: 適用しない
        assertIs<ApplyOutcome.RollbackWarning>(h.offer(v(2, 5, 99), cursor))
        // seq の逆行
        assertIs<ApplyOutcome.RollbackWarning>(h.offer(v(4, 2), cursor))
        assertEquals(listOf(1L, 2L, 3L), h.all.map { it.version }, "警告した版は履歴に入らない")
        // 同じ版の再配信は重複(冪等)、内容違いは警告
        assertEquals(ApplyOutcome.Duplicate, h.offer(v(3, 4), cursor))
        assertIs<ApplyOutcome.RollbackWarning>(h.offer(v(3, 4, 77), cursor))
        // 版が飛んでも進んでいれば適用
        assertEquals(ApplyOutcome.Applied, h.offer(v(7, 10), cursor))
        assertEquals(7, h.knownVersion)
    }

    @Test
    fun sameInputSequenceGivesSameResult() {
        fun run(): List<String> {
            val h = ItemHistory()
            var cursor = 0L
            val out = mutableListOf<String>()
            val inputs = listOf(1L to 1L, 3L to 2L, 2L to 3L, 4L to 1L, 4L to 5L, 4L to 5L)
            for ((ver, seq) in inputs) {
                val o = h.offer(ItemVersion(ver, seq, byteArrayOf(ver.toByte())), cursor)
                if (o == ApplyOutcome.Applied) cursor = seq
                out += o::class.simpleName.orEmpty() + ":" + h.all.map { it.version }
            }
            return out
        }
        assertEquals(run(), run())
    }

    @Test
    fun unknownItemAcceptsVersion1() {
        assertNull(ItemHistory().head)
        assertEquals(ApplyOutcome.Applied, ItemHistory().offer(ItemVersion(1, 101, ByteArray(1)), 100))
    }
}

class ConflictPolicyTest {
    private fun v(version: Long, seq: Long, time: Long? = null) = ItemVersion(version, seq, byteArrayOf(version.toByte()), createdAt = time)

    @Test
    fun conflictRebasesOnLatestAndKeepsOverwrittenVersionInHistory() {
        val latest = v(2, 2)
        val res = LastWriterWins.onConflict(latest)
        assertIs<ConflictResolution.RebaseOnLatest>(res)
        assertEquals(2, res.newBaseVersion)
        // 最新版は履歴に取り込まれる(上書きされた版も消えない)
        val h = ItemHistory()
        h.offer(v(1, 1), 0)
        assertEquals(ApplyOutcome.Applied, h.absorbLatest(res.latest, 1))
        assertEquals(listOf(1L, 2L), h.all.map { it.version })
    }

    @Test
    fun equalTimeIsOrderedByServerSeq() {
        val a = v(1, seq = 5, time = 1000)
        val b = v(2, seq = 6, time = 1000)
        assertEquals(b, LastWriterWins.winner(a, b))
        assertEquals(b, LastWriterWins.winner(b, a), "引数の順に依存しない")
        assertEquals(listOf(a, b), LastWriterWins.ordered(listOf(b, a)))
        // 時刻が優先、同値のときだけ seq
        val older = v(3, seq = 9, time = 999)
        assertEquals(listOf(older, a, b), LastWriterWins.ordered(listOf(b, older, a)))
        // 時刻不明(null)同士は seq のみ
        assertTrue(LastWriterWins.compare(v(1, 1).stamp, v(2, 2).stamp) < 0)
    }

    @Test
    fun orderingIsDeterministicForAnyInputOrder() {
        val vs = (1L..6L).map { v(it, seq = it, time = if (it % 2 == 0L) 50 else 10) }
        val expected = LastWriterWins.ordered(vs).map { it.seq }
        assertEquals(expected, LastWriterWins.ordered(vs.reversed()).map { it.seq })
        assertEquals(expected, LastWriterWins.ordered(vs.shuffled(kotlin.random.Random(1))).map { it.seq })
        assertEquals(listOf(1L, 3L, 5L, 2L, 4L, 6L), expected)
    }
}

class PermissionsTest {
    @Test
    fun viewerCannotWriteOrDelete() {
        assertTrue(Permissions.allows(VaultRole.VIEWER, VaultAction.READ))
        assertTrue(!Permissions.allows(VaultRole.VIEWER, VaultAction.WRITE))
        assertTrue(!Permissions.allows(VaultRole.VIEWER, VaultAction.DELETE))
        VaultAction.entries.forEach { assertTrue(Permissions.allows(VaultRole.EDITOR, it)) }
        assertEquals(VaultRole.VIEWER, VaultRole.fromWire("viewer"))
        assertNull(VaultRole.fromWire("owner"))
    }

    @Test
    fun onlyAdminManagesFamily() {
        assertTrue(Permissions.canManageFamily(MemberRole.ADMIN))
        assertTrue(!Permissions.canManageFamily(MemberRole.MEMBER))
    }
}

class VersionLedgerTest {
    private fun role(s: String) = VaultRole.fromWire(s)!!

    /** version_sequence.json の全ベクタを参照モデルに流し、各ステップの結果と最終履歴を照合する。 */
    @Test
    fun versionSequenceVectors() {
        var n = 0
        for (v in vectors(VectorFiles.versionSequence)) {
            val id = v["id"].str
            val ledger = VersionLedger()
            for ((idx, s) in v["input"]["steps"].list.withIndex()) {
                val e = s["expected"]
                val outcome = when (s["op"].str) {
                    "put" -> ledger.put(role(s["actor_role"].str), s["item"].str, s["base_version"].long, s["blob_hex"].bytes)
                    "delete" -> ledger.delete(role(s["actor_role"].str), s["item"].str, s["base_version"].long)
                    else -> error("未知の op")
                }
                val at = "$id step$idx"
                when (e["status"].long.toInt()) {
                    200 -> {
                        assertIs<VersionLedger.Outcome.Ok>(outcome, at)
                        assertEquals(e["version"].long, outcome.version, "$at version")
                        assertEquals(e["seq"].long, outcome.seq, "$at seq")
                    }
                    409 -> {
                        assertIs<VersionLedger.Outcome.Conflict>(outcome, at)
                        val l = e["latest"]
                        assertEquals(l["version"].long, outcome.latest.version, "$at latest.version")
                        assertEquals(l["seq"].long, outcome.latest.seq, "$at latest.seq")
                        assertEquals(l["blob_hex"].str, outcome.latest.blob.hex(), "$at latest.blob")
                        assertEquals(l["deleted"].bool, outcome.latest.deleted, "$at latest.deleted")
                    }
                    403 -> assertEquals(VersionLedger.Outcome.Forbidden, outcome, at)
                    404 -> assertEquals(VersionLedger.Outcome.NotFound, outcome, at)
                    else -> error("未知の status")
                }
            }
            assertEquals(v["expected"]["final_seq"].long, ledger.seq, "$id final_seq")
            val histories = (v["expected"]["histories"].raw as JsonObject).fields.keys
            for (item in histories) {
                val expected = v["expected"]["histories"][item].list
                val actual = ledger.history(item)
                assertEquals(expected.size, actual.size, "$id $item 件数")
                expected.zip(actual).forEach { (e, a) ->
                    assertEquals(e["version"].long, a.version, "$id $item version")
                    assertEquals(e["seq"].long, a.seq, "$id $item seq")
                    assertEquals(e["blob_hex"].str, a.blob.hex(), "$id $item blob")
                    assertEquals(e["deleted"].bool, a.deleted, "$id $item deleted")
                }
            }
            n++
        }
        assertEquals(5, n)
    }

    /** LWW のクライアントが 409 で最新を取り込み、再投稿して収束する(2 端末)。 */
    @Test
    fun twoClientsConvergeWithLww() {
        val ledger = VersionLedger()
        val a = ItemHistory()
        val b = ItemHistory()
        var cursorA = 0L
        var cursorB = 0L
        val first = ledger.put(VaultRole.EDITOR, "i1", 0, byteArrayOf(1)) as VersionLedger.Outcome.Ok
        a.offer(ItemVersion(first.version, first.seq, byteArrayOf(1)), cursorA); cursorA = first.seq
        b.offer(ItemVersion(first.version, first.seq, byteArrayOf(1)), cursorB); cursorB = first.seq

        val okA = ledger.put(VaultRole.EDITOR, "i1", a.knownVersion, byteArrayOf(2)) as VersionLedger.Outcome.Ok
        a.offer(ItemVersion(okA.version, okA.seq, byteArrayOf(2)), cursorA); cursorA = okA.seq
        // B は古い base で投稿 → 409 → 最新を取り込んで再投稿
        val conflict = ledger.put(VaultRole.EDITOR, "i1", b.knownVersion, byteArrayOf(3))
        assertIs<VersionLedger.Outcome.Conflict>(conflict)
        val res = LastWriterWins.onConflict(conflict.latest) as ConflictResolution.RebaseOnLatest
        assertEquals(ApplyOutcome.Applied, b.absorbLatest(res.latest, cursorB)); cursorB = res.latest.seq
        val okB = ledger.put(VaultRole.EDITOR, "i1", res.newBaseVersion, byteArrayOf(3)) as VersionLedger.Outcome.Ok
        b.offer(ItemVersion(okB.version, okB.seq, byteArrayOf(3)), cursorB); cursorB = okB.seq
        // A は pull して追いつく
        a.offer(ledger.history("i1").first(), cursorA)

        assertEquals(a.all, b.all)
        assertEquals(listOf(1L, 2L, 3L), a.all.map { it.version }, "上書きされた版 2 も履歴に残る")
    }

    @Test
    fun intermediateVersionsAfterAbsorbingFarAheadLatestAreStillApplied() {
        val h = ItemHistory()
        assertEquals(ApplyOutcome.Applied, h.offer(ItemVersion(1, 1, byteArrayOf(1)), 0))
        // 409 で最新(v5/seq5)だけ先に取り込む。カーソルは 1 のまま
        assertEquals(ApplyOutcome.Applied, h.absorbLatest(ItemVersion(5, 5, byteArrayOf(5)), 1))
        // 次の pull で中間版が届く(seq が小さい)。逆行ではない
        for (v in 2L..4L) assertEquals(ApplyOutcome.Applied, h.offer(ItemVersion(v, v, byteArrayOf(v.toByte())), 1), "v$v")
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), h.all.map { it.version })
        assertEquals(ApplyOutcome.Duplicate, h.offer(ItemVersion(5, 5, byteArrayOf(5)), 1))
    }
}
