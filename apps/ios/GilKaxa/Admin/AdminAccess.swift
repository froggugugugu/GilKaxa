import GkxApp
import SwiftUI

/// 管理者かどうかの判定と、管理画面への入口。`vault.admin` が null でないときだけ使える。
@MainActor
enum AdminAccess {
    /// 解錠中の管理者なら管理操作の口を返す。それ以外(一般メンバー・ロック中・未導入)は nil。
    static func gateway(for container: AppContainer) -> AdminGateway? {
        KotlinAdminGateway.make(from: container.app?.state)
    }

    static func isAdmin(_ container: AppContainer) -> Bool { gateway(for: container) != nil }

    /// 解錠中の管理者なら、サーバーのセルフチェックの見張り(Kotlin が解錠の直後と前面への復帰で読む)。
    static func healthMonitor(for container: AppContainer) -> ServerHealthMonitor? {
        (container.app?.state as? AppStateUnlocked)?.vault.admin?.health
    }
}

/// 管理画面への入口(ツールバー用)。管理者のときだけ表示する。一覧画面(T53)のツールバーに置く。
struct AdminEntryButton: View {
    @EnvironmentObject private var container: AppContainer
    @EnvironmentObject private var router: AppRouter

    var body: some View {
        if AdminAccess.isAdmin(container) {
            if let monitor = AdminAccess.healthMonitor(for: container) {
                // 解錠のたびに見張りが作り直されるので、印の状態もそれに合わせて作り直す
                AdminEntryBadgedButton(source: KotlinServerHealthSource(monitor: monitor)) { router.push(.admin) }
                    .id(ObjectIdentifier(monitor))
            } else {
                Button("管理", systemImage: "person.2.badge.gearshape") { router.push(.admin) }
                    .accessibilityIdentifier(AdminID.entry)
            }
        }
    }
}

/// 「管理」の入口。サーバーのセルフチェックに異常があれば、警告の印を重ねる(FR-028 #3)。
struct AdminEntryBadgedButton: View {
    @StateObject private var model: AdminAlertModel
    private let action: () -> Void

    init(source: ServerHealthSource, action: @escaping () -> Void) {
        _model = StateObject(wrappedValue: AdminAlertModel(source: source))
        self.action = action
    }

    var body: some View {
        Button(action: action) {
            // ツールバーは Label のアイコンだけを描き、重ねた印を落とす。Image に重ねる(文言は下の accessibilityLabel)
            Image(systemName: "person.2.badge.gearshape")
                .overlay(alignment: .topTrailing) {
                    if model.hasProblems {
                        Image(systemName: Theme.Symbol.failure)
                            .font(.caption2)
                            .foregroundStyle(Theme.Palette.warning)
                            .offset(x: Theme.Spacing.xs / 2, y: -Theme.Spacing.xs) // ボタンの丸の内側に収める(外に出すと切れる)
                            .accessibilityHidden(true)
                    }
                }
        }
        .accessibilityLabel(model.entryLabel)
        .accessibilityIdentifier(AdminID.entry)
    }
}

/// XCUITest(T55)と ViewModel のテストが使う accessibilityIdentifier。
enum AdminID {
    static let entry = "admin.entry"
    static let familySection = "admin.family.section"
    static func familyRow(_ id: String) -> String { "admin.family.row.\(id)" }
    static func familyStatus(_ id: String) -> String { "admin.family.status.\(id)" }
    static func familyRemove(_ id: String) -> String { "admin.family.remove.\(id)" }
    static let familyRemoveConfirm = "admin.family.remove.confirm"
    static let familyRemoved = "admin.family.removed"
    static let familyRemovedHint = "admin.family.removed.hint"
    static let familyError = "admin.family.error"
    static let ownerlessSection = "admin.ownerless.section"
    static func ownerlessRow(_ id: String) -> String { "admin.ownerless.row.\(id)" }
    static func ownerlessCandidate(_ id: String) -> String { "admin.ownerless.candidate.\(id)" }
    static let ownerlessConfirm = "admin.ownerless.confirm"
    static let ownerlessHint = "admin.ownerless.hint"
    static let ownerlessUnknown = "admin.ownerless.unknown"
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
