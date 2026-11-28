import SwiftUI

/// 端末の無効化のあとの案内(FR-011)。管理者は他人の保管庫を復号できないので、一覧は出さず、
/// 本人に「パスワード変更を促す一覧」を見るよう伝える案内と、端末内の暗号化データは消せない旨を出す。
struct RevocationGuidanceView: View {
    let info: RevocationInfo
    let onClose: () -> Void

    var body: some View {
        NavigationStack {
            List {
                Section {
                    Label("「\(info.deviceName)」を無効化しました", systemImage: "checkmark.circle")
                        .font(.headline)
                }
                Section("次にやること: パスワードの変更を促す") {
                    Text(info.passwordChangePrompt)
                        .accessibilityIdentifier(AdminID.revokeGuidancePrompt)
                }
                Section("端末の中のデータについて") {
                    Label {
                        Text(info.dataNotErasableNotice)
                    } icon: {
                        Image(systemName: "exclamationmark.triangle").foregroundStyle(Theme.Palette.danger)
                    }
                    .accessibilityIdentifier(AdminID.revokeGuidanceNotice)
                }
            }
            .navigationTitle("無効化の案内")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("閉じる", action: onClose).accessibilityIdentifier(AdminID.revokeGuidanceClose)
                }
            }
        }
        .accessibilityIdentifier(AdminID.revokeGuidance)
        .interactiveDismissDisabled()
    }
}
