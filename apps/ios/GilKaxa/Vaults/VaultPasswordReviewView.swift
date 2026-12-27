import SwiftUI

/// 共有の保管庫の「パスワード変更を促す一覧」(FR-022)。メンバーが外れたあと、その保管庫に前からあったログインとパスキーを出す。
/// 対象と中身は Kotlin が決める(`VaultsGateway.passwordReview`)。各行から詳細へ進み、編集でパスワードを変えると一覧から外れる。
struct VaultPasswordReviewView: View {
    @EnvironmentObject private var container: AppContainer
    let vaultId: String

    var body: some View {
        VaultPasswordReviewContent(model: VaultPasswordReviewViewModel(
            vaultId: vaultId, gateway: VaultsBackend.gateway(for: container), source: ItemsBackend.syncSource(for: container)
        ))
    }
}

struct VaultPasswordReviewContent: View {
    @StateObject private var model: VaultPasswordReviewViewModel

    init(model: VaultPasswordReviewViewModel) { _model = StateObject(wrappedValue: model) }

    var body: some View {
        List {
            if let r = model.review, !r.items.isEmpty {
                Section {
                    ForEach(Array(r.notices.enumerated()), id: \.offset) { i, text in
                        Text(text)
                            .font(.footnote)
                            .foregroundStyle(i == 0 ? Theme.Palette.secondaryText : Theme.Palette.warning)
                            .accessibilityIdentifier("vaultReview.notice.\(i)")
                    }
                }
                Section("「\(r.title)」のログインとパスキー(\(r.items.count) 件)") {
                    ForEach(r.items) { item in
                        NavigationLink(value: MainRoute.itemDetail(id: item.itemId)) { VaultReviewRow(item: item) }
                            .accessibilityIdentifier("vaultReview.row.\(item.itemId)")
                    }
                }
            }
        }
        .overlay {
            if model.loaded, model.items.isEmpty {
                ContentUnavailableView {
                    Label("変更をおすすめするログインはありません", systemImage: "checkmark.shield")
                } description: {
                    Text("この保管庫のパスワードの変更は済んでいます。")
                }
                .accessibilityIdentifier("vaultReview.empty")
            }
        }
        .accessibilityIdentifier("vaultReview.list")
        .navigationTitle(PasswordReviewText.title)
        .navigationBarTitleDisplayMode(.inline)
        .onAppear { model.start() }
        .onDisappear { model.stop() }
    }
}

/// アイテムの一覧の上の入口(保管庫ごとに 1 行。促すアイテムが無ければ出さない)。
struct VaultReviewEntry: View {
    let review: VaultReviewModel
    /// その保管庫(印の色とアイコンに使う。まだ読めていなければ nil = 注意の印)。
    var vault: VaultModel?
    @ScaledMetric private var iconWidth: CGFloat = 28

    var body: some View {
        HStack(spacing: Theme.Spacing.m) {
            Group {
                if let vault { VaultIcon(vault: vault) } else {
                    Image(systemName: Theme.Symbol.securityWarning).foregroundStyle(Theme.Palette.accent).accessibilityHidden(true)
                }
            }
            .frame(width: iconWidth)
            VStack(alignment: .leading, spacing: Theme.Spacing.xs) {
                Text("「\(review.title)」の\(PasswordReviewText.title)(\(review.items.count) 件)").font(.body).foregroundStyle(Theme.Palette.primaryText)
                Text("共有の保管庫からメンバーが外れたときに確認します").font(.footnote).foregroundStyle(Theme.Palette.secondaryText)
            }
            Spacer(minLength: 0)
        }
        .contentShape(Rectangle())
    }
}

private struct VaultReviewRow: View {
    let item: VaultReviewItemModel
    @ScaledMetric private var iconWidth: CGFloat = 28

    var body: some View {
        HStack(spacing: Theme.Spacing.m) {
            Image(systemName: (item.isPasskey ? ItemKind.passkey : ItemKind.login).symbol)
                .foregroundStyle(Theme.Palette.accent)
                .frame(width: iconWidth)
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: Theme.Spacing.xs) {
                Text(item.name).font(.body).foregroundStyle(Theme.Palette.primaryText)
                if let sub = item.subtitle { Text(sub).font(.footnote).foregroundStyle(Theme.Palette.secondaryText) }
            }
            Spacer(minLength: 0)
        }
        .contentShape(Rectangle())
    }
}
