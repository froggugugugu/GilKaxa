package gkx.app.wiring

import gkx.app.recovery.ApproverCandidate
import gkx.app.recovery.FamilyRecoveryOverview
import gkx.app.recovery.RecoveryError
import gkx.app.recovery.RecoveryResult
import gkx.sync.ApiError

/** 導入の後半の段(FR-031。前半 = 招待 QR → パスワード → キット保存 は `OnboardingFlow`)。 */
enum class SetupStep {
    /** 承認者の選択(家族リカバリー。FR-023)。 */
    CHOOSE_APPROVER,

    /** 自動入力の有効化(OS の設定へ案内する)。 */
    ENABLE_AUTOFILL,

    DONE,
}

/** 承認者の選択の段の状態。 */
enum class ApproverSetup {
    /** 設定済み。 */
    CONFIGURED,

    /** いま選べる。 */
    CHOOSE,

    /**
     * まだ選べない: 自分が名簿に載っていない(管理者の承認待ち・管理者の端末が名簿を登録する前)。導入を止めず、後で案内する。
     */
    WAITING_FOR_APPROVAL,

    /** 選べる相手が居ない(家族が自分だけ)。後で案内する。 */
    NO_ONE_TO_CHOOSE,

    /** 分からない(通信できない・ロック中)。後で確かめ直す。 */
    UNKNOWN,
}

/**
 * 導入の後半の案内(FR-031): 承認者の選択 → 自動入力の有効化 の順に、次に出す段を決める。純粋な判定で、何も保存しない。
 * 承認者をまだ選べないとき(承認待ちなど)は一本道を止めず、自動入力へ進める([approverPending] が true のあいだ、
 * 設定の画面などで案内を出し続ける)。[candidates] は選べる人(管理者は `isServerAdmin`。選ぶ前に
 * `FamilyRecoveryOverview.ADMIN_WARNING` の注意「サーバーを管理している人とは別の人を選んでください」を出す)。
 */
class SetupGuide internal constructor(
    val approver: ApproverSetup,
    val autoFillEnabled: Boolean,
    val candidates: List<ApproverCandidate>,
) {
    /** 次に出す段。 */
    val next: SetupStep
        get() = when {
            approver == ApproverSetup.CHOOSE -> SetupStep.CHOOSE_APPROVER
            !autoFillEnabled -> SetupStep.ENABLE_AUTOFILL
            else -> SetupStep.DONE
        }

    /** 承認者がまだ決まっていない(いま選べる場合も含む)。 */
    val approverPending: Boolean get() = approver != ApproverSetup.CONFIGURED

    /** 選べる人が管理者だけ(注意を出したうえで選べる。ほかの家族が入ったら選び直すよう勧める)。 */
    val onlyAdminCandidates: Boolean get() = candidates.isNotEmpty() && candidates.all { it.isServerAdmin }

    override fun toString(): String = "SetupGuide($approver, autoFill=$autoFillEnabled)"

    companion object {
        /** [overview] は `UnlockedVault.familyRecoveryOverview()` の結果、[autoFillEnabled] は OS に聞いた値(iOS は `ASCredentialIdentityStore` の状態)。 */
        fun of(overview: RecoveryResult<FamilyRecoveryOverview>, autoFillEnabled: Boolean): SetupGuide {
            val o = (overview as? RecoveryResult.Ok)?.value
                // 承認待ちの人には、サーバーが設定の読み取りを 403 `member_not_approved` で拒む(通信の失敗ではない)
                ?: return SetupGuide(if (isNotApproved(overview)) ApproverSetup.WAITING_FOR_APPROVAL else ApproverSetup.UNKNOWN, autoFillEnabled, emptyList())
            // 設定済みでも、承認者が家族から削除されていたら選び直す
            val state = when {
                o.configured && !o.approverInactive -> ApproverSetup.CONFIGURED
                !o.canConfigure -> ApproverSetup.WAITING_FOR_APPROVAL
                o.candidates.isEmpty() -> ApproverSetup.NO_ONE_TO_CHOOSE
                else -> ApproverSetup.CHOOSE
            }
            return SetupGuide(state, autoFillEnabled, if (state == ApproverSetup.CHOOSE) o.candidates else emptyList())
        }

        private fun isNotApproved(overview: RecoveryResult<FamilyRecoveryOverview>): Boolean {
            val api = ((overview as? RecoveryResult.Err)?.error as? RecoveryError.Api)?.error
            return api is ApiError.Forbidden && api.code == "member_not_approved"
        }
    }
}
