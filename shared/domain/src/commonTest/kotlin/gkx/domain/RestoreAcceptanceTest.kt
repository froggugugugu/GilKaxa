package gkx.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `protocol/vectors/restore_acceptance.json`(18 件)。出典: README「restore_acceptance」/ ARCH 付録 B.3a。 */
class RestoreAcceptanceTest {
    private fun decide(i: J): RestoreDecision {
        val l = i["local"]
        val s = i["server"]
        val d = i["declaration"]
        val local = RestoreLocalState(l["server_id"].str, l["restore_id"].str, l["restore_head_seq"].long, l["declared_at_floor"].long, l["cursor"].long)
        val server = RestoreServerState(s["restore_id"].str, s["head_seq"].long)
        val decl = if (d.raw is JsonNull || d.raw == null) null else RestoreDeclarationInput(
            d["server_id"].str, d["restore_id"].str, d["base_restore_id"].str, d["head_seq"].long, d["declared_at"].long, d["signature_valid"].bool,
        )
        return RestoreAcceptance.decide(local, server, decl, l["now"].long)
    }

    @Test
    fun allVectors() {
        val counts = mutableMapOf<String, Int>()
        val list = vectors(VectorFiles.restoreAcceptance)
        for (v in list) {
            val id = v["id"].str
            val e = v["expected"]
            val got = decide(v["input"])
            val action = e["action"].str
            counts[action] = (counts[action] ?: 0) + 1
            when (action) {
                "proceed" -> assertEquals(RestoreDecision.Proceed, got, id)
                "pending" -> {
                    assertEquals(RestoreDecision.Pending, got, id)
                    assertEquals(e["reason"].str, RestoreDecision.Pending.REASON, id)
                }
                "reject" -> {
                    assertTrue(got is RestoreDecision.Reject, "$id: $got")
                    assertEquals(e["reason"].str, got.reason.wire, id)
                }
                "accept" -> assertEquals(
                    RestoreDecision.Accept(e["cut_seq"].long, e["new_cursor"].long, e["new_restore_head_seq"].long, e["new_declared_at_floor"].long),
                    got, id,
                )
                else -> error("未知の action $action")
            }
            assertEquals(got, decide(v["input"]), "$id: 決定論")
        }
        assertEquals(18, list.size)
        assertEquals(mapOf("proceed" to 1, "pending" to 2, "accept" to 5, "reject" to 10), counts)
    }

    @Test
    fun rejectReasons_haveDistinctWireNames() {
        val wires = RestoreRejectReason.entries.map { it.wire }
        assertEquals(7, wires.size)
        assertEquals(7, wires.toSet().size)
    }

    @Test
    fun restoreIdCanonical() {
        assertTrue(isCanonicalRestoreId("02a042af0c45928a2d88232371451b7d"))
        assertFalse(isCanonicalRestoreId("02A042AF0C45928A2D88232371451B7D"))
        assertFalse(isCanonicalRestoreId("d4ce0595-6bdf-46cc-9a09-ac0442dd6789"))
    }
}
