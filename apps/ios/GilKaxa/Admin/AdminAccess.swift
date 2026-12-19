import SwiftUI

/// 管理者かどうかの判定と、管理画面への入口。`vault.admin` が null でないときだけ使える。
@MainActor
enum AdminAccess {
    /// 解錠中の管理者なら管理操作の口を返す。それ以外(一般メンバー・ロック中・未導入)は nil。
    static func gateway(for container: AppContainer) -> AdminGateway? {
        KotlinAdminGateway.make(from: container.app?.state)
    }

    static func isAdmin(_ container: AppContainer) -> Bool { gateway(for: container) != nil }
}

/// 管理画面への入口(ツールバー用)。管理者のときだけ表示する。一覧画面(T53)のツールバーに置く。
struct AdminEntryButton: View {
    @EnvironmentObject private var container: AppContainer
    @EnvironmentObject private var router: AppRouter

    var body: some View {
        if AdminAccess.isAdmin(container) {
            Button("管理", systemImage: "person.2.badge.gearshape") { router.push(.admin) }
                .accessibilityIdentifier(AdminID.entry)
        }
    }
}

/// XCUITest(T55)と ViewModel のテストが使う accessibilityIdentifier。
enum AdminID {
    static let entry = "admin.entry"
    static let root = "admin.root"
    static let notAdmin = "admin.notAdmin"
    static let refresh = "admin.refresh"
    static let loadError = "admin.loadError"
    static let pendingSection = "admin.pending.section"
    static func pendingRow(_ id: String) -> String { "admin.pending.row.\(id)" }
    static let deviceSection = "admin.devices.section"
    static let healthWarning = "admin.health.warning"
    static func healthProblem(_ index: Int) -> String { "admin.health.problem.\(index)" }
    static let healthChecked = "admin.health.checked"
    static let recoverySection = "admin.recovery.section"
    static let recoveryRow = "admin.recovery.row"
    static let recoveryError = "admin.recovery.error"
    static func deviceRow(_ id: String) -> String { "admin.device.row.\(id)" }
    static func deviceRevoke(_ id: String) -> String { "admin.device.revoke.\(id)" }
    static let revokeConfirm = "admin.revoke.confirm"
    static let revokeCancel = "admin.revoke.cancel"
    static let revokeError = "admin.revoke.error"
    static let revokeGuidance = "admin.revoke.guidance"
    static let revokeGuidancePrompt = "admin.revoke.guidance.prompt"
    static let revokeGuidanceNotice = "admin.revoke.guidance.notice"
    static let revokeGuidanceClose = "admin.revoke.guidance.close"
    static let inviteLink = "admin.invite.link"
    static let inviteCreate = "admin.invite.create"
    static let inviteQR = "admin.invite.qr"
    static let inviteExpiry = "admin.invite.expiry"
    static let inviteError = "admin.invite.error"
    static let approvalWords = "admin.approval.words"
    static let approvalMatch = "admin.approval.match"
    static let approvalApprove = "admin.approval.approve"
    static let approvalError = "admin.approval.error"
    static let approvalWarning = "admin.approval.warning"
    static let approvalDone = "admin.approval.done"
    static let restoreLink = "admin.restore.link"
    static let restoreCode = "admin.restore.code"
    static let restoreCodeInput = "admin.restore.codeInput"
    static func restoreCheck(_ id: String) -> String { "admin.restore.check.\(id)" }
    static let restoreDeclare = "admin.restore.declare"
    static let restoreError = "admin.restore.error"
    static let restoreUnavailable = "admin.restore.unavailable"
    static let restoreRetry = "admin.restore.retry"
    static let restoreDone = "admin.restore.done"
}
