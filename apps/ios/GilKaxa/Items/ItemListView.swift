import SwiftUI

/// T53: 一覧と検索欄(タイトル・URL・ユーザー名)。
struct ItemListView: View {
    @EnvironmentObject private var container: AppContainer

    var body: some View {
        ItemListContent(model: ItemListViewModel(gateway: ItemsBackend.gateway(for: container), source: ItemsBackend.syncSource(for: container)))
    }
}

struct ItemListContent: View {
    @EnvironmentObject private var router: AppRouter
    @StateObject private var model: ItemListViewModel
    @State private var showRestore = false

    init(model: ItemListViewModel) { _model = StateObject(wrappedValue: model) }

    var body: some View {
        let rows = model.filtered
        List {
            if model.awaitingApproval {
                // T51 の案内を再利用する(導入後に解錠中へ移っても、承認されるまで出し続ける)
                Section { AwaitingApprovalView() }
                    .accessibilityElement(children: .contain)
                    .accessibilityIdentifier("items.awaitingApproval")
            }
            if model.restoreMarkedCount > 0 {
                Section {
                    Button { showRestore = true } label: {
                        Label("復元前の版を確認(\(model.restoreMarkedCount) 件)", systemImage: "clock.arrow.circlepath")
                    }
                    .accessibilityIdentifier("items.restoreBanner")
                }
            }
            if model.showsPasswordReviewEntry {
                Section {
                    Button { router.push(.passwordReview) } label: { PasswordReviewEntry(count: model.passwordReviewCount) }
                        .buttonStyle(.plain)
                        .accessibilityIdentifier("items.passwordReview")
                }
            }
            Section {
                ForEach(rows) { item in
                    Button { router.push(.itemDetail(id: item.itemId)) } label: { ItemRow(item: item) }
                        .buttonStyle(.plain)
                        .accessibilityIdentifier("items.row.\(item.itemId)")
                }
            }
        }
        .overlay {
            if rows.isEmpty && !model.awaitingApproval {
                if model.items.isEmpty {
                    ContentUnavailableView {
                        Label("アイテムがありません", systemImage: "key")
                    } description: {
                        Text("右上の「+」で、ログインやセキュアメモを追加できます。")
                    }
                    .accessibilityIdentifier("items.empty")
                } else {
                    ContentUnavailableView.search(text: model.query)
                        .accessibilityIdentifier("items.noResults")
                }
            }
        }
        .accessibilityIdentifier("items.list")
        .navigationTitle("アイテム")
        .searchable(text: $model.query, prompt: "タイトル・URL・ユーザー名")
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                Button("追加", systemImage: "plus") { router.push(.itemEdit(id: nil)) }
                    .accessibilityIdentifier("items.add")
            }
            // 管理者のみに表示する(一般メンバーには何も出ない)。T54 の入口。
            ToolbarItem(placement: .topBarLeading) { AdminEntryButton() }
        }
        .sheet(isPresented: $showRestore, onDismiss: { model.reload() }) {
            NavigationStack { RestoreMarkedListContent(model: model.makeRestoreModel()) }
        }
        .onAppear { model.start() }
        .onDisappear { model.stop() }
    }
}

private struct ItemRow: View {
    let item: ItemSummary

    var body: some View {
        HStack(spacing: Theme.Spacing.m) {
            Image(systemName: item.kind.symbol)
                .foregroundStyle(Theme.Palette.accent)
                .frame(width: 28)
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: Theme.Spacing.xs) {
                Text(item.name).font(.body).foregroundStyle(Theme.Palette.primaryText)
                if let sub = subtitle { Text(sub).font(.footnote).foregroundStyle(Theme.Palette.secondaryText) }
            }
            Spacer(minLength: 0)
            Badges(item: item)
            Image(systemName: "chevron.right").imageScale(.small).foregroundStyle(Theme.Palette.secondaryText)
        }
        .contentShape(Rectangle())
    }

    private var subtitle: String? {
        if let u = item.username, !u.isEmpty { return u }
        if let url = item.url, !url.isEmpty { return url }
        return item.kind == .secureNote ? "セキュアメモ" : nil
    }
}

/// 送信待ち・整合性の警告・復元の印・読めない版のバッジ。
struct Badges: View {
    let item: ItemSummary

    var body: some View {
        HStack(spacing: Theme.Spacing.xs) {
            if item.isPending {
                Image(systemName: "arrow.up.circle").foregroundStyle(Theme.Palette.secondaryText)
                    .accessibilityLabel("未送信").accessibilityIdentifier("items.badge.pending.\(item.itemId)")
            }
            if item.integrityWarning {
                Image(systemName: "exclamationmark.shield.fill").foregroundStyle(Theme.Palette.danger)
                    .accessibilityLabel("改ざんの疑い").accessibilityIdentifier("items.badge.integrity.\(item.itemId)")
            }
            if item.restoreMarked {
                Image(systemName: "clock.arrow.circlepath").foregroundStyle(Color(.systemOrange))
                    .accessibilityLabel("復元前の版あり").accessibilityIdentifier("items.badge.restore.\(item.itemId)")
            }
            if item.issue != nil {
                Image(systemName: "exclamationmark.triangle.fill").foregroundStyle(Color(.systemOrange))
                    .accessibilityLabel("開けません").accessibilityIdentifier("items.badge.issue.\(item.itemId)")
            }
        }
        .imageScale(.small)
    }
}
