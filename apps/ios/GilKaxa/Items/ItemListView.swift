import SwiftUI

/// T53: 一覧と検索欄(タイトル・URL・ユーザー名)。
struct ItemListView: View {
    @EnvironmentObject private var container: AppContainer
    /// 種類での絞り込み(Mac の 3 ペインの左の選択。nil はすべて)。
    var kindFilter: ItemKind?
    /// 保管庫での絞り込み(Mac の 3 ペインの左の選択。nil なら、iOS は一覧の「保管庫」のメニューで選ぶ)。
    var vaultFilter: String?
    /// タグでの絞り込み(Mac の 3 ペインの左の選択。nil なら、iOS は一覧のメニューで選ぶ)。
    var tagFilter: String?
    /// 行の選択(Mac の 3 ペイン。nil なら iOS と同じく、行を押すと詳細へ進む)。
    var selection: Binding<String?>?

    var body: some View {
        ItemListContent(
            model: ItemListViewModel(gateway: ItemsBackend.gateway(for: container), care: ItemCareBackend.gateway(for: container), vaults: VaultsBackend.gateway(for: container), source: ItemsBackend.syncSource(for: container)),
            vaults: VaultsBackend.gateway(for: container), kindFilter: kindFilter, vaultFilter: vaultFilter, tagFilter: tagFilter, selection: selection
        )
    }
}

struct ItemListContent: View {
    @EnvironmentObject private var router: AppRouter
    @StateObject private var model: ItemListViewModel
    @State private var showRestore = false
    @State private var showNewItem = false

    /// 保管庫の一覧(行の印と、iOS の「保管庫」のメニューに使う)。
    @State private var vaults: [VaultModel] = []
    /// iOS の「保管庫」のメニューで選んだ絞り込み(nil はすべて)。
    @State private var pickedVault: String?

    private let vaultsGateway: VaultsGateway?
    private let kindFilter: ItemKind?
    private let fixedVault: String?
    private let fixedTag: String?
    private let selection: Binding<String?>?

    init(model: ItemListViewModel, vaults: VaultsGateway? = nil, kindFilter: ItemKind? = nil, vaultFilter: String? = nil, tagFilter: String? = nil, selection: Binding<String?>? = nil) {
        fixedTag = tagFilter
        _model = StateObject(wrappedValue: model)
        vaultsGateway = vaults
        self.kindFilter = kindFilter
        fixedVault = vaultFilter
        self.selection = selection
    }

    /// いまの保管庫の絞り込み(選んだ保管庫が無くなっていたら、すべてに戻す)。
    private var vaultId: String? {
        guard let id = fixedVault ?? pickedVault, fixedVault != nil || vaults.contains(where: { $0.id == id }) else { return nil }
        return id
    }

    private var currentVault: VaultModel? { vaultId.flatMap { id in vaults.first { $0.id == id } } }
    private var hasShared: Bool { vaults.contains { !$0.isPersonal } }

    private func reloadVaults() {
        let now = vaultsGateway?.vaults() ?? []
        if now != vaults { vaults = now }
    }

    var body: some View {
        let rows = model.filtered(kind: kindFilter, vaultId: vaultId)
        list(rows: rows)
            .onAppear {
                reloadVaults()
                if selection != nil { model.tag = fixedTag }
            }
            .onChange(of: fixedTag) { _, now in model.tag = now }
            .onChange(of: model.items) { _, _ in reloadVaults() } // 同期で保管庫が増減したら、一覧と一緒に読み直す
    }

    /// 行に出す保管庫の印(共有の保管庫のアイテムだけ。個人には付けない)。
    private func sharedVault(of item: ItemSummary) -> VaultModel? {
        vaults.first { $0.id == item.vaultId && !$0.isPersonal }
    }

    @ViewBuilder private func sections(rows: [ItemSummary]) -> some View {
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
            ApproverReminderSection()
            if model.showsConflictsEntry {
                Section {
                    if selection != nil {
                        Button { router.push(.conflicts) } label: { ConflictsEntry(count: model.conflictCount) }
                            .buttonStyle(.plain)
                            .accessibilityIdentifier("items.conflicts")
                    } else {
                        NavigationLink(value: MainRoute.conflicts) { ConflictsEntry(count: model.conflictCount) }
                            .accessibilityIdentifier("items.conflicts")
                    }
                }
            }
            if model.showsPasswordReviewEntry {
                Section {
                    if selection != nil {
                        // 選択で詳細を出す並び(Mac)では、右のペインへ進める
                        Button { router.push(.passwordReview) } label: { PasswordReviewEntry(count: model.passwordReviewCount) }
                            .buttonStyle(.plain)
                            .accessibilityIdentifier("items.passwordReview")
                    } else {
                        NavigationLink(value: MainRoute.passwordReview) { PasswordReviewEntry(count: model.passwordReviewCount) }
                            .accessibilityIdentifier("items.passwordReview")
                    }
                }
            }
            if !model.shownVaultReviews.isEmpty {
                Section {
                    ForEach(model.shownVaultReviews) { r in
                        if selection != nil {
                            Button { router.push(.vaultPasswordReview(vaultId: r.vaultId)) } label: { VaultReviewEntry(review: r, vault: vaults.first { $0.id == r.vaultId }) }
                                .buttonStyle(.plain)
                                .accessibilityIdentifier("items.vaultReview.\(r.vaultId)")
                        } else {
                            NavigationLink(value: MainRoute.vaultPasswordReview(vaultId: r.vaultId)) { VaultReviewEntry(review: r, vault: vaults.first { $0.id == r.vaultId }) }
                                .accessibilityIdentifier("items.vaultReview.\(r.vaultId)")
                        }
                    }
                }
            }
            Section {
                ForEach(rows) { item in
                    if selection != nil {
                        ItemRow(item: item, sharedVault: sharedVault(of: item))
                            .tag(item.itemId as String?)
                            .accessibilityIdentifier("items.row.\(item.itemId)")
                    } else {
                        NavigationLink(value: MainRoute.itemDetail(id: item.itemId)) { ItemRow(item: item, sharedVault: sharedVault(of: item)) }
                            .accessibilityIdentifier("items.row.\(item.itemId)")
                    }
                }
            }
            if let notice = model.visiblePasskeyImportNotice {
                // 一覧の下に 1 行。知らせるだけで、残ったファイルを消す操作は置かない(消すと、サイトに登録済みの鍵を失う)
                Section { PasskeyImportNoticeRow(notice: notice) }
            }
    }

    private func list(rows: [ItemSummary]) -> some View {
        Group {
            if let selection {
                List(selection: selection) { sections(rows: rows) }
            } else {
                List { sections(rows: rows) }
            }
        }
        .overlay {
            if !model.loaded {
                ProgressView().accessibilityIdentifier("items.loading")
            } else if rows.isEmpty && !model.awaitingApproval && model.visiblePasskeyImportNotice == nil {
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
        .navigationTitle(kindFilter?.title ?? currentVault?.title ?? model.tag ?? "アイテム")
        // 検索欄はタイトルの下に常に出す。iOS 26 の既定(画面下に浮かぶ検索)だと、下端の同期の帯(RootView)と重なって押せない
        .searchable(text: $model.query, placement: .itemListSearch, prompt: "タイトル・URL・ユーザー名・タグ")
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                Button("追加", systemImage: "plus") { showNewItem = true }
                    .accessibilityIdentifier("items.add")
            }
            // 管理者のみに表示する(一般メンバーには何も出ない)。T54 の入口。Mac の 3 ペインでは左のペインに管理の区分がある
            if selection == nil {
                ToolbarItem(placement: .topBarLeading) { AdminEntryButton() }
                ToolbarItem(placement: .topBarTrailing) { vaultMenu }
            } else if let v = currentVault {
                // Mac: 左で選んだ保管庫のメンバーと権限を、右のペインに出す
                ToolbarItem(placement: .topBarTrailing) {
                    Button("保管庫の情報", systemImage: "info.circle") { router.push(.vaultDetail(id: v.id)) }
                        .accessibilityIdentifier("items.vaultInfo")
                }
            }
        }
        .sheet(isPresented: $showNewItem, onDismiss: { model.reload() }) {
            NavigationStack { ItemEditView(itemId: nil) }.macSheetSize()
        }
        .sheet(isPresented: $showRestore, onDismiss: { model.reload() }) {
            NavigationStack { RestoreMarkedListContent(model: model.makeRestoreModel()) }.macSheetSize()
        }
        .onAppear { model.start() }
        .onDisappear { model.stop() }
    }
}

extension ItemListContent {
    /// iOS のメニュー: 一覧を保管庫で絞る・保管庫の画面(作成・メンバー)と家族リカバリーへ進む。
    private var vaultMenu: some View {
        Menu {
            if hasShared {
                Picker("表示する保管庫", selection: $pickedVault) {
                    Text("すべての保管庫").tag(nil as String?)
                    ForEach(vaults) { v in
                        Label(v.title, systemImage: Theme.VaultStyle.symbol(isPersonal: v.isPersonal, icon: v.icon)).tag(v.id as String?)
                    }
                }
            }
            if !model.tagTree.isEmpty {
                Picker("タグ", selection: $model.tag) {
                    Text("すべてのタグ").tag(nil as String?)
                    ForEach(TagNodeModel.flatten(model.tagTree)) { n in
                        // 階層は字下げで出す(メニューの中に入れ子は作らない)
                        Text(String(repeating: "  ", count: n.depth) + "\(n.name)(\(n.count))").tag(n.path as String?)
                    }
                }
                .pickerStyle(.menu)
                .accessibilityIdentifier("items.menu.tags")
            }
            Button("保管庫を管理", systemImage: Theme.Symbol.manageVaults) { router.push(.vaults) }
                .accessibilityIdentifier("items.menu.vaults")
            Button("家族リカバリー", systemImage: "person.2.badge.key") { router.push(.familyRecovery) }
                .accessibilityIdentifier("items.menu.familyRecovery")
            Button("ゴミ箱", systemImage: "trash") { router.push(.trash) }
                .accessibilityIdentifier("items.menu.trash")
        } label: {
            Label("メニュー", systemImage: vaultId == nil && model.tag == nil ? "ellipsis.circle" : "ellipsis.circle.fill")
        }
        .accessibilityIdentifier("items.menu")
    }
}

/// 自動入力で保存したパスキーを保管庫に入れられていないことの知らせ。同期の帯の「確認が必要」と同じ印(警告の三角・警告色)にそろえる。
private struct PasskeyImportNoticeRow: View {
    let notice: PasskeyImportNotice

    var body: some View {
        HStack(alignment: .firstTextBaseline, spacing: Theme.Spacing.s) {
            Image(systemName: Theme.Symbol.failure)
                .foregroundStyle(Theme.Palette.warning)
                .imageScale(.small)
                .accessibilityHidden(true)
            Text(notice.message)
                .font(.footnote)
                .foregroundStyle(Theme.Palette.primaryText)
        }
        // 識別子は文言の側に付くようにまとめる(アイコン付きの行に直接付けると、読み上げ・XCUITest のラベルがアイコン名になる)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(notice.message)
        .accessibilityIdentifier("items.passkeyImportNotice")
    }
}

private struct ItemRow: View {
    let item: ItemSummary
    /// 共有の保管庫のアイテムなら、その保管庫(個人なら nil)。
    var sharedVault: VaultModel?
    @ScaledMetric private var iconWidth: CGFloat = 28

    var body: some View {
        HStack(spacing: Theme.Spacing.m) {
            Image(systemName: item.kind.symbol)
                .foregroundStyle(Theme.Palette.accent)
                .frame(width: iconWidth)
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: Theme.Spacing.xs) {
                Text(item.name).font(.body).foregroundStyle(Theme.Palette.primaryText)
                if let sub = subtitle { Text(sub).font(.footnote).foregroundStyle(Theme.Palette.secondaryText) }
            }
            Spacer(minLength: 0)
            if let v = sharedVault {
                Image(systemName: Theme.VaultStyle.symbol(isPersonal: false, icon: v.icon))
                    .foregroundStyle(Theme.VaultStyle.tint(vaultId: v.id, isPersonal: false, color: v.color))
                    .imageScale(.small)
                    .accessibilityLabel("共有: \(v.title)")
                    .accessibilityIdentifier("items.badge.shared.\(item.itemId)")
            }
            Badges(item: item)
        }
        .contentShape(Rectangle())
    }

    private var subtitle: String? {
        if let u = item.username, !u.isEmpty { return u }
        if let url = item.url, !url.isEmpty { return url }
        return item.kind == .login ? nil : item.kind.title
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
                Image(systemName: Theme.Symbol.securityWarning).foregroundStyle(Theme.Palette.danger)
                    .accessibilityLabel("改ざんの疑い").accessibilityIdentifier("items.badge.integrity.\(item.itemId)")
            }
            if item.conflictOf != nil {
                Image(systemName: "arrow.triangle.branch").foregroundStyle(Theme.Palette.warning)
                    .accessibilityLabel("編集の衝突の写し").accessibilityIdentifier("items.badge.conflict.\(item.itemId)")
            }
            if item.restoreMarked {
                Image(systemName: "clock.arrow.circlepath").foregroundStyle(Theme.Palette.warning)
                    .accessibilityLabel("復元前の版あり").accessibilityIdentifier("items.badge.restore.\(item.itemId)")
            }
            if item.issue != nil {
                Image(systemName: Theme.Symbol.failure).foregroundStyle(Theme.Palette.warning)
                    .accessibilityLabel("開けません").accessibilityIdentifier("items.badge.issue.\(item.itemId)")
            }
        }
        .imageScale(.small)
    }
}
