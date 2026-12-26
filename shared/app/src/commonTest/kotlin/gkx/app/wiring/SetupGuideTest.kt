package gkx.app.wiring

import gkx.app.recovery.ApproverCandidate
import gkx.app.recovery.FamilyRecoveryOverview
import gkx.app.recovery.RecoveryError
import gkx.app.recovery.RecoveryResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 導入の後半の案内(FR-031。T138): 承認者の選択 → 自動入力の有効化。 */
class SetupGuideTest {
    private val admin = ApproverCandidate("00000000-0000-4000-9000-0000000000ad", "母", isServerAdmin = true)
    private val other = ApproverCandidate("00000000-0000-4000-9000-00000000000b", "父", isServerAdmin = false)

    private fun overview(
        configured: Boolean = false, inactive: Boolean = false, canConfigure: Boolean = true, candidates: List<ApproverCandidate> = listOf(other, admin),
    ) = RecoveryResult.Ok(
        FamilyRecoveryOverview(configured, if (configured) other.memberId else null, null, false, inactive, null, canConfigure, candidates, emptyList()),
    )

    @Test
    fun stepsComeInOrderApproverThenAutoFillThenDone() {
        val first = SetupGuide.of(overview(), autoFillEnabled = false)
        assertEquals(ApproverSetup.CHOOSE to SetupStep.CHOOSE_APPROVER, first.approver to first.next)
        assertEquals(listOf(other, admin), first.candidates)
        assertTrue(first.approverPending)
        assertFalse(first.onlyAdminCandidates)
        // 自動入力が先に有効でも、承認者の段を先に出す
        assertEquals(SetupStep.CHOOSE_APPROVER, SetupGuide.of(overview(), autoFillEnabled = true).next)

        val second = SetupGuide.of(overview(configured = true), autoFillEnabled = false)
        assertEquals(ApproverSetup.CONFIGURED to SetupStep.ENABLE_AUTOFILL, second.approver to second.next)
        assertFalse(second.approverPending)
        assertTrue(second.candidates.isEmpty())
        assertEquals(SetupStep.DONE, SetupGuide.of(overview(configured = true), autoFillEnabled = true).next)
    }

    @Test
    fun approverStepDoesNotBlockTheFlowWhenItCannotBeDoneYet() {
        val cases = listOf(
            overview(canConfigure = false) to ApproverSetup.WAITING_FOR_APPROVAL,
            overview(candidates = emptyList()) to ApproverSetup.NO_ONE_TO_CHOOSE,
            RecoveryResult.Err(RecoveryError.Locked) to ApproverSetup.UNKNOWN,
            // 承認待ちの人には、サーバーが設定の読み取りを拒む。ほかの拒否・通信の失敗は「分からない」のまま
            RecoveryResult.Err(RecoveryError.Api(gkx.sync.ApiError.Forbidden("member_not_approved"))) to ApproverSetup.WAITING_FOR_APPROVAL,
            RecoveryResult.Err(RecoveryError.Api(gkx.sync.ApiError.Forbidden("not_member"))) to ApproverSetup.UNKNOWN,
            RecoveryResult.Err(RecoveryError.MemberDisabled) to ApproverSetup.UNKNOWN,
        )
        for ((o, expected) in cases) {
            val g = SetupGuide.of(o, autoFillEnabled = false)
            assertEquals(expected to SetupStep.ENABLE_AUTOFILL, g.approver to g.next)
            assertTrue(g.approverPending, "後で案内を出し続ける")
            assertEquals(SetupStep.DONE, SetupGuide.of(o, autoFillEnabled = true).next)
        }
    }

    @Test
    fun removedApproverIsChosenAgainAndAdminOnlyCandidatesAreFlagged() {
        assertEquals(SetupStep.CHOOSE_APPROVER, SetupGuide.of(overview(configured = true, inactive = true), autoFillEnabled = true).next)
        val onlyAdmin = SetupGuide.of(overview(candidates = listOf(admin)), autoFillEnabled = true)
        assertEquals(SetupStep.CHOOSE_APPROVER, onlyAdmin.next)
        assertTrue(onlyAdmin.onlyAdminCandidates)
        assertTrue(onlyAdmin.candidates.single().isServerAdmin, "管理者を選ぶ前に注意を出す")
    }
}
