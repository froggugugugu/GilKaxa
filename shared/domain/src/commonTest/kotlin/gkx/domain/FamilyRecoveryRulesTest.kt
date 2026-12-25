package gkx.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 家族リカバリーの判定のベクタ: `family_recovery_state.json`(全件)と `family_recovery_share.json` の `collect_verify`。 */
class FamilyRecoveryRulesTest {
    @Test
    fun state_transitionsMatchVectors() {
        val perAction = HashMap<String, Int>()
        for (v in vectors(VectorFiles.familyRecoveryState)) {
            assertEquals("transition", v["mode"].str)
            val i = v["input"]
            val e = v["expected"]
            val id = v["id"].str
            val action = RecoveryRequestAction.valueOf(i["action"].str.uppercase())
            val got = RecoveryRequestRule.apply(i["stored_state"].str, i["requested_at"].long, i["now"].long, action)
            assertEquals(e["effective_state"].str, got.effectiveState, "$id: 表示の状態")
            assertEquals(e["allowed"].bool, got.allowed, "$id: 通るか")
            assertEquals(e["next_state"].str, got.nextState, "$id: 次の状態")
            assertEquals(e["config_removed"].bool, got.configRemoved, "$id: 設定が消えるか")
            assertEquals(if (e.has("error")) e["error"].str else null, got.error, "$id: エラー")
            perAction[i["action"].str] = (perAction[i["action"].str] ?: 0) + 1
        }
        assertEquals(mapOf("collect" to 12, "cancel" to 6, "complete" to 6, "start" to 8, "view" to 3), perAction)
    }

    @Test
    fun state_unknownValueIsNotInProgress() {
        val eff = RecoveryRequestState.effective("frozen", 1_800_000_000, 1_800_000_000 + 10)
        assertEquals("frozen", eff)
        assertFalse(RecoveryRequestState.isInProgress(eff))
        assertFalse(RecoveryRequestState.isCollectable(eff))
        assertTrue(RecoveryRequestState.isInProgress(RecoveryRequestState.effective("waiting", 0, 1)))
    }

    @Test
    fun collectVerify_decisionsMatchVectors() {
        var ok = 0
        val reasons = HashMap<String, Int>()
        for (v in vectors(VectorFiles.familyRecoveryShare)) {
            if (v["mode"].str != "collect_verify") continue
            val i = v["input"]
            val e = v["expected"]
            val id = v["id"].str
            val got = CollectVerification.firstFailure(
                rosterPresent = i["roster_present"].bool,
                rosterSignatureVerifies = i["roster_signature_verifies"].bool,
                approverActiveInRoster = i["approver_roster_status"].str == "active",
                handoffOpensWithRosterPk = i["handoff_opens_with_roster_pk"].bool,
                recoveredPkMatchesRoster = i["recovered_pk_matches_roster"].bool,
                isAdmin = i["is_admin"].bool,
                adminSignPkMatches = i["admin_sign_pk_matches"].raw is JsonBool && i["admin_sign_pk_matches"].bool,
            )
            when (e["action"].str) {
                "complete" -> { assertEquals(null, got, id); ok++ }
                "abort" -> {
                    assertEquals(e["reason"].str, got?.wire, id)
                    reasons[e["reason"].str] = (reasons[e["reason"].str] ?: 0) + 1
                }
                else -> error("未知の action")
            }
        }
        assertEquals(2, ok)
        assertEquals(
            mapOf(
                "roster_missing" to 1, "roster_bad_signature" to 2, "approver_not_in_roster" to 2,
                "handoff_sender_mismatch" to 2, "personal_pk_mismatch" to 1, "admin_sign_pk_mismatch" to 1,
            ),
            reasons,
        )
    }
}
