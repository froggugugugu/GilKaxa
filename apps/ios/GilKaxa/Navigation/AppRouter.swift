import GkxApp
import SwiftUI

/// アプリ全体の状態(ARCH §8.2)。導入 → 解錠 → 本体。
enum AppPhase: String {
    case onboarding, locked, unlocked
    /// 端末鍵が無い(この端末では解錠できない)。キットで新端末登録をやり直す案内。
    case deviceKeyMissing
}

/// 本体(`unlocked`)の NavigationStack の遷移先。画面を足すときはここに case を足す。
enum MainRoute: Hashable {
    case itemDetail(id: String)
    /// `id == nil` は新規作成。
    case itemEdit(id: String?)
    case admin
    case syncStatus
    /// 「パスワード変更を促す一覧」(FR-011。本人の端末)。
    case passwordReview
    /// 共有の保管庫の「パスワード変更を促す一覧」(FR-022。メンバーが外れたあと)。
    case vaultPasswordReview(vaultId: String)
    /// 保管庫の一覧(共有の保管庫の作成の入口。T123)。
    case vaults
    /// 保管庫 1 つ(メンバー・権限・抜ける)。
    case vaultDetail(id: String)
    /// 家族リカバリーの設定・承認(T129)。
    case familyRecovery
    /// ゴミ箱(FR-025)と、編集の衝突の選択(FR-024)。
    case trash
    case conflicts
}

@MainActor
final class AppRouter: ObservableObject {
    @Published var phase: AppPhase
    @Published var path: [MainRoute] = []
    /// 遷移の根に出しているアイテム(Mac の 3 ペインで、中央の一覧で選んだもの)。iOS では使わない(常に nil)。
    @Published var rootDetailItemId: String?

    init(phase: AppPhase? = nil) {
        self.phase = phase ?? AppRouter.initialPhase()
    }

    func push(_ route: MainRoute) { path.append(route) }
    func popToRoot() { path.removeAll() }

    /// いま出している詳細を閉じる(アイテムを削除したあと)。積んだ画面があれば 1 つ戻り、根の詳細(Mac)なら選択を外す。
    func closeDetail() {
        if path.isEmpty { rootDetailItemId = nil } else { path.removeLast() }
    }

    /// 編集の画面からアイテムを削除したあと: 根まで戻り、根の詳細(Mac)の選択も外す。
    func closeAfterDelete() {
        path.removeAll()
        rootDetailItemId = nil
    }

    /// ロック時は遷移履歴も捨てる(復号済みの画面を残さない)。
    func lock() {
        path.removeAll()
        rootDetailItemId = nil
        phase = .locked
    }

    /// 共有の状態(`AppRuntime.watchState`)を画面の状態に写す。`Closed` は何もしない(nil)。
    nonisolated static func phase(for state: AppState) -> AppPhase? {
        switch state {
        case is AppStateNotEnrolled: return .onboarding
        case is AppStateLocked: return .locked
        case is AppStateUnlocked: return .unlocked
        case is AppStateDeviceKeyMissing: return .deviceKeyMissing
        default: return nil
        }
    }

    /// 共有の状態に合わせて画面を切り替える。DEBUG で `-gkxPhase` が指定されているときは引数を優先して何もしない。
    /// ロック・未導入・鍵なしへ移るときは遷移履歴も捨てる(復号済みの画面を残さない)。
    func apply(_ state: AppState) {
        guard !AppRouter.isPhaseForcedByLaunchArgument, let next = AppRouter.phase(for: state) else { return }
        if next != .unlocked { path.removeAll(); rootDetailItemId = nil }
        if phase != next { phase = next }
    }

    /// DEBUG のみ。起動引数 `-gkxPhase` が有効な値で渡されている。
    nonisolated static var isPhaseForcedByLaunchArgument: Bool {
        #if DEBUG
        if let raw = UserDefaults.standard.string(forKey: "gkxPhase"), AppPhase(rawValue: raw) != nil { return true }
        #endif
        return false
    }

    /// 初期値。起動後は `AppContainer` が共有の状態から `apply` する。 の有無から決める(T51 / T52 が実装)。骨格では導入から始める。
    /// DEBUG のみ、起動引数 `-gkxPhase unlocked` で画面の確認用に飛べる(XCUITest 用)。
    nonisolated static func initialPhase() -> AppPhase {
        #if DEBUG
        if let raw = UserDefaults.standard.string(forKey: "gkxPhase"), let p = AppPhase(rawValue: raw) { return p }
        #endif
        return .onboarding
    }
}
