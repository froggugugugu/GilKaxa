import SwiftUI

/// 「パスワード変更を促す一覧」(FR-011)。管理者が端末を無効化したとき(端末をなくしたとき)、本人がこの端末で開く。
/// 管理者は他人の個人保管庫を復号できないため、一覧は本人の端末で作る(2026-11-28 の決定)。各行から詳細へ進み、編集で変更する。
struct PasswordReviewView: View {
    @EnvironmentObject private var container: AppContainer

    var body: some View {
        PasswordReviewContent(model: PasswordReviewViewModel(gateway: ItemsBackend.gateway(for: container)))
    }
}

struct PasswordReviewContent: View {
    @EnvironmentObject private var router: AppRouter
    @StateObject private var model: PasswordReviewViewModel

    init(model: PasswordReviewViewModel) { _model = StateObject(wrappedValue: model) }

    var body: some View {
        List {
            Section {
                Text("端末をなくしたとき、または無効化されたときは、その端末に保存されていた可能性のあるログインのパスワードを、重要なものから変更してください。各行から詳細を開き、編集で変更できます。")
                    .font(.footnote)
                    .foregroundStyle(Theme.Palette.secondaryText)
                    .accessibilityIdentifier("passwordReview.notice")
            }
            Section("個人保管庫のログイン(\(model.items.count) 件)") {
                ForEach(model.items) { item in
                    Button { router.push(.itemDetail(id: item.itemId)) } label: { PasswordReviewRow(item: item) }
                        .buttonStyle(.plain)
                        .accessibilityIdentifier("passwordReview.row.\(item.itemId)")
                }
            }
        }
        .overlay {
            if model.items.isEmpty {
                ContentUnavailableView {
                    Label("変更をおすすめするログインはありません", systemImage: "checkmark.shield")
                } description: {
                    Text("個人保管庫にログインがありません。")
                }
                .accessibilityIdentifier("passwordReview.empty")
            }
        }
        .accessibilityIdentifier("passwordReview.list")
        .navigationTitle(PasswordReviewText.title)
        .navigationBarTitleDisplayMode(.inline)
        .onAppear { model.reload() }
    }
}

/// 一覧の上部の入口(件数が 0 のときは出さない)。
struct PasswordReviewEntry: View {
    let count: Int

    var body: some View {
        HStack(spacing: Theme.Spacing.m) {
            Image(systemName: "exclamationmark.shield")
                .foregroundStyle(Theme.Palette.accent)
                .frame(width: 28)
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: Theme.Spacing.xs) {
                Text("\(PasswordReviewText.title)(\(count) 件)").font(.body).foregroundStyle(Theme.Palette.primaryText)
                Text("端末をなくしたとき・無効化されたときに確認します").font(.footnote).foregroundStyle(Theme.Palette.secondaryText)
            }
            Spacer(minLength: 0)
            Image(systemName: "chevron.right").imageScale(.small).foregroundStyle(Theme.Palette.secondaryText)
        }
        .contentShape(Rectangle())
    }
}

private struct PasswordReviewRow: View {
    let item: PasswordReviewModel

    var body: some View {
        HStack(spacing: Theme.Spacing.m) {
            Image(systemName: ItemKind.login.symbol)
                .foregroundStyle(Theme.Palette.accent)
                .frame(width: 28)
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: Theme.Spacing.xs) {
                Text(item.name).font(.body).foregroundStyle(Theme.Palette.primaryText)
                if let sub = subtitle { Text(sub).font(.footnote).foregroundStyle(Theme.Palette.secondaryText) }
            }
            Spacer(minLength: 0)
            Image(systemName: "chevron.right").imageScale(.small).foregroundStyle(Theme.Palette.secondaryText)
        }
        .contentShape(Rectangle())
    }

    private var subtitle: String? {
        if !item.username.isEmpty { return item.username }
        if let url = item.url, !url.isEmpty { return url }
        return nil
    }
}
