import SwiftUI

/// Mac の本体: 3 ペイン(左 = 区分、中央 = 一覧、右 = 詳細。ADR-021)。
/// 一覧・詳細・管理・同期の画面は iOS と同じものを使い、ここは並べ方だけを持つ。
struct ThreePaneView: View {
    @EnvironmentObject private var router: AppRouter
    @EnvironmentObject private var container: AppContainer
    @State private var sidebar: SidebarItem = .all

    var body: some View {
        let isAdmin = AdminAccess.isAdmin(container)
        NavigationSplitView {
            List(selection: sidebarBinding) {
                ForEach(ThreePane.sidebar(isAdmin: isAdmin)) { section in
                    Section {
                        ForEach(section.items) { item in
                            Label(item.title, systemImage: item.symbol)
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
                } else {
                    ItemListView(kindFilter: ThreePane.kindFilter(for: sidebar), selection: $router.rootDetailItemId)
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
                        }
                    }
            }
        }
        .onChange(of: router.rootDetailItemId) { _, _ in router.popToRoot() } // 別のアイテムを選んだら、右の遷移を根に戻す
        .onChange(of: isAdmin) { _, now in sidebar = ThreePane.validSidebar(sidebar, isAdmin: now) }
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
        if sidebar.isAdmin {
            Color.clear
        } else if let id = router.rootDetailItemId {
            ItemDetailView(itemId: id).id(id)
        } else {
            ContentUnavailableView("アイテムを選んでください", systemImage: "key", description: Text("中央の一覧から選ぶと、ここに内容が出ます。"))
                .accessibilityIdentifier("detail.placeholder")
        }
    }
}
