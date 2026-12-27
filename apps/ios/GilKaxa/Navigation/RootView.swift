#if os(iOS)
import AuthenticationServices
#endif
import SwiftUI

/// 状態に応じて画面を切り替える。各画面の中身は画面ごとのフォルダ(Onboarding / Unlock / Items / Sync / Admin)にあり、
/// ここは入口の View を並べるだけ。画面の担当者はこのファイルを編集しない。
struct RootView: View {
    @EnvironmentObject private var router: AppRouter
    @EnvironmentObject private var container: AppContainer
    #if os(iOS)
    @Environment(\.scenePhase) private var scenePhase
    #endif

    var body: some View {
        #if os(macOS)
        // Mac は背面に回っても覆わず、ロックもしない(ほかのアプリと並べて使う。ADR-022 (d))。
        // ロックのきっかけ(画面のロック・スリープ・ユーザーの切り替え・無操作)は MacLockMonitor が受ける
        screen.onAppear { container.startMacLockMonitor() }
        #else
        screen
            // 非アクティブになった時点(App Switcher のスナップショットより前)で中身を覆う
            .privacyCover(isCovered: scenePhase != .active)
            .onChange(of: scenePhase) { _, new in container.sceneDidChange(new) }
            .modifier(CredentialExchangeReceiver())
        #endif
    }

    private var screen: some View {
        RecoveryOverlay(watch: container.recoveryWatch, showsBanner: router.phase != .onboarding) { phaseScreen }
    }

    @ViewBuilder private var phaseScreen: some View {
        switch router.phase {
        case .onboarding: OnboardingView()
        case .locked: UnlockView()
        case .unlocked:
            Group {
                #if os(macOS)
                ThreePaneView() // Mac は 3 ペイン(apps/ios/Mac/ThreePaneView.swift)
                #else
                MainView()
                #endif
            }
            .modifier(SetupGuideHost(coordinator: container.setupGuide))
        case .deviceKeyMissing: DeviceKeyMissingView()
        }
    }
}

/// 家族リカバリーの知らせ(進行中の自分への要求・取り消せる完了)を、導入のほかのどの画面の上にも出す。ロック中でも止められる。
/// 家族リカバリーで復旧した直後は、新しいキットの保存の画面に置き換える(保存を確認するまで、ほかの画面へ進めない。
/// 導入の画面の覆いが閉じるのと重ならないよう、覆い(cover)にはしない)。
private struct RecoveryOverlay<Content: View>: View {
    @ObservedObject var watch: RecoveryWatchModel
    let showsBanner: Bool
    @ViewBuilder let content: () -> Content

    var body: some View {
        if let kit = watch.recoveredKit {
            RecoveredKitView(backend: kit)
        } else {
            content()
                .safeAreaInset(edge: .top, spacing: 0) {
                    if showsBanner, watch.showsBanner { RecoveryBanner(watch: watch) }
                }
        }
    }
}

/// 本体。一覧を根にした NavigationStack と、下部に常時表示の同期状態バー(FR-007)。
struct MainView: View {
    @EnvironmentObject private var router: AppRouter
    @EnvironmentObject private var container: AppContainer
    @EnvironmentObject private var imports: ImportCoordinator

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
                    case .vaultPasswordReview(let id): VaultPasswordReviewView(vaultId: id)
                        case .vaults: VaultListView()
                        case .vaultDetail(let id): VaultDetailView(vaultId: id)
                        case .familyRecovery: FamilyRecoveryView()
                        case .trash: TrashView()
                        case .conflicts: ConflictsView()
                    }
                }
        }
        .safeAreaInset(edge: .bottom, spacing: 0) { SyncStatusBar() }
        // 他のアプリからの取り込み(FR-027)。依頼は解錠中のこの画面が開くまで預かってある
        .sheet(item: $imports.pending) { request in
            ImportView(model: ImportViewModel(source: request.source, gateway: ImportBackend.gateway(for: container)))
        }
    }
}

/// 取り込みの口の選び方(解錠中は Kotlin の実体)。
@MainActor
enum ImportBackend {
    static func gateway(for container: AppContainer) -> ImportGateway {
        if let vault = container.unlockedVault { return KotlinImportGateway(vault: vault) }
        return UnavailableImportGateway()
    }
}

#if os(iOS)
/// iOS の資格情報の受け渡し(iOS 26 以降)で、ほかのアプリが GilKaxa を書き出し先に選んだときの入口。macOS には入れない(ADR-021)。
/// OS が本体を起動して活動を渡すので、引き換えの番号を預かる(データを取り出すのは確認画面を開いてから)。
private struct CredentialExchangeReceiver: ViewModifier {
    @EnvironmentObject private var imports: ImportCoordinator

    func body(content: Content) -> some View {
        if #available(iOS 26.0, *) {
            content.onContinueUserActivity(ASCredentialExchangeActivity) { activity in
                if let token = CredentialExchangeSource.token(from: activity) {
                    imports.receive(CredentialExchangeSource(token: token))
                }
            }
        } else {
            content
        }
    }
}
#endif
