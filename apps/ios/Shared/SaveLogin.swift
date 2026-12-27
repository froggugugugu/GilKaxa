import Foundation

// 自動入力拡張でのログインの保存(FR-047。ADR-018 改訂)。本体と拡張の両方のターゲットに入る(単体テストは本体のターゲットから行う)。
// 何を出すか(新規・更新・選ぶ・保存済み)は Kotlin の `AutoFillSession.planSaveLogin` が決める。ここは写して出すだけ。
// 拡張は DB に書かない。置く先は受け渡し領域で、保管庫に入れるのは本体(次の解錠・前面への復帰)。

/// OS が渡したサービスの種類(Kotlin の `SaveLoginService` の写し)。
enum SaveLoginServiceKind: Equatable {
    case domain, url, app
}

/// OS が渡した保存の依頼(値は作り変えない)。
struct SaveLoginRequestModel: Equatable {
    let service: SaveLoginServiceKind
    let identifier: String
    /// OS が付けた表示名(アプリの名前など。無ければ空)。
    let displayName: String
    let username: String
    let password: String
}

/// 更新の相手(すでに保管庫にあるログイン。秘密は含まない)。
struct SaveLoginTargetModel: Identifiable, Equatable {
    let recordId: String
    let name: String
    let username: String
    let url: String
    var id: String { recordId }
}

/// 新しく保存するときの中身(確認画面に出す)。
struct SaveLoginNewModel: Equatable {
    let name: String
    let url: String
    let username: String
    /// 同じ名前のアイテムがすでにある(別のものとして保存される、と知らせる)。
    var sameNameExists = false
}

/// 何を出すか(Kotlin の `SaveLoginPlan` の写し)。
enum SaveLoginPlanModel: Equatable {
    case new(SaveLoginNewModel)
    case update(SaveLoginTargetModel)
    case choose(asNew: SaveLoginNewModel, targets: [SaveLoginTargetModel])
    case alreadySaved
    case invalid
    case unavailable
}

/// 保存の結果(Kotlin の `SaveLoginOutcome` の写し)。
enum SaveLoginResult: Equatable {
    case saved, failed, unavailable
}

@MainActor
final class SaveLoginViewModel: ObservableObject {
    enum State: Equatable {
        /// 生体を待っている(最初の状態)。
        case locked
        /// 生体が通り、保存の確認を出している(承認するまで書かない)。
        case confirm(SaveLoginPlanModel)
        /// 同じ内容がすでに保存されている(何もしない)。
        case alreadySaved
        case needsApp
        /// Face ID が通らなかった・取り消された。もう一度試せる。
        case retry
        /// 保存できる形ではない(サイトが分からない・パスワードが空など)。
        case invalid
        /// 受け渡し領域に書けなかった。
        case failed
    }

    @Published private(set) var state: State = .locked

    private let backend: AutoFillBackend
    private var vault: AutoFillVault?
    private var request: SaveLoginRequestModel?
    private var unlocking = false

    init(backend: AutoFillBackend) { self.backend = backend }

    /// 保存の入口: 生体で開いて、Kotlin に何を出すかを聞く。
    func prepare(_ request: SaveLoginRequestModel) async {
        guard vault == nil, !unlocking else { return }
        self.request = request
        unlocking = true
        defer { unlocking = false }
        switch await backend.unlock() {
        case .unlocked(let v):
            vault = v
            switch v.planSaveLogin(request) {
            case .alreadySaved: closeVault(); state = .alreadySaved
            case .invalid: closeVault(); state = .invalid
            case .unavailable: closeVault(); state = .needsApp
            case let plan: state = .confirm(plan)
            }
        case .needsApp: state = .needsApp
        case .cancelled, .failed: state = .retry
        }
    }

    /// 利用者が「新しいログインとして保存」を承認したとき。保存できたら true。
    func saveNew() -> Bool {
        guard case .confirm(let plan) = state, let request, let vault else { return false }
        switch plan {
        case .new, .choose: break
        default: return false
        }
        return finish(vault.saveNewLogin(request))
    }

    /// 利用者が「このログインのパスワードを更新」を承認したとき。相手は Kotlin が挙げたものだけ。保存できたら true。
    func update(_ target: SaveLoginTargetModel) -> Bool {
        guard case .confirm(let plan) = state, let request, let vault else { return false }
        let offered: [SaveLoginTargetModel]
        switch plan {
        case .update(let t): offered = [t]
        case .choose(_, let targets): offered = targets
        default: offered = []
        }
        guard offered.contains(target) else { return false }
        return finish(vault.saveLoginUpdate(recordId: target.recordId, password: request.password))
    }

    private func finish(_ result: SaveLoginResult) -> Bool {
        closeVault()
        switch result {
        case .saved: return true
        case .unavailable: state = .needsApp
        case .failed: state = .failed
        }
        return false
    }

    private func closeVault() {
        vault?.close()
        vault = nil
        request = nil // パスワードを持ち続けない
    }

    /// 鍵をゼロ化する(拡張の画面を閉じるとき。何度呼んでもよい)。
    func close() {
        closeVault()
        state = .locked
    }
}
