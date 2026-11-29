import SwiftUI

/// 状態に応じて画面を切り替える。各画面の中身は画面ごとのフォルダ(Onboarding / Unlock / Items / Sync / Admin)にあり、
/// ここは入口の View を並べるだけ。画面の担当者はこのファイルを編集しない。
struct RootView: View {
    @EnvironmentObject private var router: AppRouter
    @EnvironmentObject private var container: AppContainer
    @Environment(\.scenePhase) private var scenePhase

    var body: some View {
        screen
            // 非アクティブになった時点(App Switcher のスナップショットより前)で中身を覆う
            .privacyCover(isCovered: scenePhase != .active)
            .onChange(of: scenePhase) { _, new in container.sceneDidChange(new) }
    }

    @ViewBuilder private var screen: some View {
        switch router.phase {
        case .onboarding: OnboardingView()
        case .locked: UnlockView()
        case .unlocked: MainView()
        case .deviceKeyMissing: DeviceKeyMissingView()
        }
    }
}

/// 本体。一覧を根にした NavigationStack と、下部に常時表示の同期状態バー(FR-007)。
struct MainView: View {
    @EnvironmentObject private var router: AppRouter

    var body: some View {
        NavigationStack(path: $router.path) {
            ItemListView()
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
        .safeAreaInset(edge: .bottom, spacing: 0) { SyncStatusBar() }
    }
}
