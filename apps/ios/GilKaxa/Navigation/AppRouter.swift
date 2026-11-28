import SwiftUI

/// アプリ全体の状態(ARCH §8.2)。導入 → 解錠 → 本体。
enum AppPhase: String {
    case onboarding, locked, unlocked
}

/// 本体(`unlocked`)の NavigationStack の遷移先。画面を足すときはここに case を足す。
enum MainRoute: Hashable {
    case itemDetail(id: String)
    /// `id == nil` は新規作成。
    case itemEdit(id: String?)
    case admin
    case syncStatus
}

@MainActor
final class AppRouter: ObservableObject {
    @Published var phase: AppPhase
    @Published var path: [MainRoute] = []

    init(phase: AppPhase? = nil) {
        self.phase = phase ?? AppRouter.initialPhase()
    }

    func push(_ route: MainRoute) { path.append(route) }
    func popToRoot() { path.removeAll() }

    /// ロック時は遷移履歴も捨てる(復号済みの画面を残さない)。
    func lock() {
        path.removeAll()
        phase = .locked
    }

    /// 本来はローカル DB の有無から決める(T51 / T52 が実装)。骨格では導入から始める。
    /// DEBUG のみ、起動引数 `-gkxPhase unlocked` で画面の確認用に飛べる(XCUITest 用)。
    nonisolated static func initialPhase() -> AppPhase {
        #if DEBUG
        if let raw = UserDefaults.standard.string(forKey: "gkxPhase"), let p = AppPhase(rawValue: raw) { return p }
        #endif
        return .onboarding
    }
}
