import SwiftUI

/// Mac の本体: 3 ペイン(左 = 区分、中央 = 一覧、右 = 詳細。ADR-021)。
/// 一覧・詳細・管理・同期の画面は iOS と同じものを使い、ここは並べ方だけを持つ。
struct ThreePaneView: View {
    @EnvironmentObject private var container: AppContainer

    var body: some View {
        ThreePaneContent(
            vaults: VaultListViewModel(gateway: VaultsBackend.gateway(for: container), source: ItemsBackend.syncSource(for: container)),
            tags: TagTreeViewModel(gateway: ItemsBackend.gateway(for: container), source: ItemsBackend.syncSource(for: container))
        )
    }
}

struct ThreePaneContent: View {
    @EnvironmentObject private var router: AppRouter
    @EnvironmentObject private var container: AppContainer
    @StateObject private var vaults: VaultListViewModel
    @StateObject private var tags: TagTreeViewModel
    @State private var sidebar: SidebarItem = .all

    init(vaults: VaultListViewModel, tags: TagTreeViewModel) {
        _vaults = StateObject(wrappedValue: vaults)
        _tags = StateObject(wrappedValue: tags)
    }

    var body: some View {
        let isAdmin = AdminAccess.isAdmin(container)
        NavigationSplitView {
            List(selection: sidebarBinding) {
                ForEach(ThreePane.sidebar(isAdmin: isAdmin, vaults: vaults.vaults, tags: tags.tree)) { section in
                    Section {
                        ForEach(section.items) { item in
                            SidebarLabel(item: item)
                                .padding(.leading, CGFloat(ThreePane.indent(of: item)) * Theme.Spacing.m)
                                .badge(ThreePane.badge(of: item))
                                .tag(item)
                                .accessibilityIdentifier("sidebar.\(item.id)")
                        }
                    } header: {
                        if let title = section.title { Text(title) }
                    }
                }
            }
            .navigationSplitViewColumnWidth(min: 160, ideal: 200, max: 280)
            .accessibilityIdentifier("sidebar")
        } content: {
            Group {
                if case .admin(let pane) = sidebar {
                    // 管理の画面の中の遷移(招待・承認・復元の宣言)は、中央のペインの中で進める
                    NavigationStack { AdminView(pane: pane) }.id(pane)
                } else if sidebar == .trash {
                    NavigationStack { TrashView() }
                } else if sidebar == .familyRecovery {
                    NavigationStack { FamilyRecoveryView() }
                } else if sidebar == .manageVaults {
                    // 保管庫を選ぶと、メンバーと権限を右のペインに出す
                    NavigationStack { VaultListView() }
                } else {
                    ItemListView(
                        kindFilter: ThreePane.kindFilter(for: sidebar), vaultFilter: ThreePane.vaultFilter(for: sidebar),
                        tagFilter: ThreePane.tagFilter(for: sidebar),
                        selection: $router.rootDetailItemId
                    )
                }
            }
            .navigationSplitViewColumnWidth(min: 260, ideal: 320, max: 480)
            .safeAreaInset(edge: .bottom, spacing: 0) { SyncStatusBar() }
        } detail: {
            NavigationStack(path: $router.path) {
                detailRoot
                    .navigationDestination(for: MainRoute.self) { route in
                        switch route {
                        case .itemDetail(let id): ItemDetailView(itemId: id)
                        case .itemEdit(let id): ItemEditView(itemId: id)
                        case .admin: AdminView()
                        case .syncStatus: SyncStatusDetailView()
                        case .passwordReview: PasswordReviewView()
                        case .vaultPasswordReview(let id): VaultPasswordReviewView(vaultId: id)
                        case .vaults: VaultListView()
                        case .vaultDetail(let id): VaultDetailView(vaultId: id)
                        case .familyRecovery: FamilyRecoveryView()
                        case .trash: TrashView()
                        case .conflicts: ConflictsView()
                        }
                    }
            }
        }
        .onChange(of: router.rootDetailItemId) { _, _ in router.popToRoot() } // 別のアイテムを選んだら、右の遷移を根に戻す
        .onChange(of: isAdmin) { _, now in sidebar = ThreePane.validSidebar(sidebar, isAdmin: now) }
        .onChange(of: vaults.vaults) { _, now in sidebar = ThreePane.validSidebar(sidebar, vaults: now) }
        .onChange(of: router.path) { _, _ in vaults.reload() } // 右のペインで保管庫を作った・抜けたあと、左の並びを読み直す
        .onChange(of: tags.tree) { _, now in sidebar = ThreePane.validSidebar(sidebar, tags: now) }
        .onAppear { vaults.start(); tags.start() }
        .onDisappear { vaults.stop(); tags.stop() }
    }

    /// 左の選択。区分を変えたら、中央の選択と右の遷移を捨てる(絞り込みに残るかは一覧を読み直すまで分からないため、選び直してもらう)。
    private var sidebarBinding: Binding<SidebarItem?> {
        Binding(get: { sidebar }, set: { new in
            guard let new, new != sidebar else { return }
            sidebar = new
            router.rootDetailItemId = nil
            router.popToRoot()
        })
    }

    @ViewBuilder private var detailRoot: some View {
        if !sidebar.showsItems {
            Color.clear
        } else if let id = router.rootDetailItemId {
            ItemDetailView(itemId: id).id(id)
        } else {
            ContentUnavailableView("アイテムを選んでください", systemImage: "key", description: Text("中央の一覧から選ぶと、ここに内容が出ます。"))
                .accessibilityIdentifier("detail.placeholder")
        }
    }
}

/// 左のペインの 1 行。共有の保管庫は、印に保管庫の色(選んだ色、無ければ ID から決まる色)を付ける。
private struct SidebarLabel: View {
    let item: SidebarItem

    var body: some View {
        if case .vault(let v) = item, !v.isPersonal {
            Label {
                Text(item.title)
            } icon: {
                Image(systemName: item.symbol)
                    .foregroundStyle(Theme.VaultStyle.tint(vaultId: v.id, isPersonal: false, color: v.color))
            }
        } else {
            Label(item.title, systemImage: item.symbol)
        }
    }
}
