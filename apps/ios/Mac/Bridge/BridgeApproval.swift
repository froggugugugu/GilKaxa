import Foundation

// Chrome 拡張からの要求 1 件の承認(ADR-023 (b))。要求ごとに作り、終わったら捨てる。
// 本体が解錠中でも毎回生体を求める(自動入力拡張と同じ口 `AutoFillBackend` で、置き場を読み取り専用で開く)。
// 見せるのは、Kotlin(`UrlMatch`)がこの origin に合うと判定した候補だけ。Swift では比べない。

@MainActor
final class BridgeApprovalModel: ObservableObject {
    enum State: Equatable {
        /// 生体を待っている。
        case unlocking
        /// 生体が通り、この origin に合う候補を出している。
        case choose
        /// 生体が通らなかった。もう一度試すか、閉じる。
        case retry
    }

    enum Outcome: Equatable {
        case credential(AutoFillValue)
        case error(BridgeErrorCode)
        /// 拡張が先に切断した(何も返さない)。
        case abandoned
    }

    let request: BridgeRequest
    @Published private(set) var state: State = .unlocking
    @Published private(set) var candidates: [AutoFillCandidateModel] = []

    private let backend: AutoFillBackend
    private let timeoutNanoseconds: UInt64
    private let onFinish: (Outcome) -> Void
    private var vault: AutoFillVault?
    private var finished = false
    private var unlocking = false
    private var timer: Task<Void, Never>?

    init(request: BridgeRequest, backend: AutoFillBackend, timeout: TimeInterval, onFinish: @escaping (Outcome) -> Void) {
        self.request = request
        self.backend = backend
        timeoutNanoseconds = UInt64(max(0, timeout) * 1_000_000_000)
        self.onFinish = onFinish
    }

    /// 画面に出す相手(origin のホスト。表示だけに使い、照合には使わない)。
    var host: String { request.host }
    /// 暗号化されていない接続(`http:`)か。
    var isInsecure: Bool { request.origin.hasPrefix("http://") }

    /// 承認の期限を数え始め、生体を求める。
    func start() async {
        if timer == nil {
            let nanoseconds = timeoutNanoseconds
            timer = Task { [weak self] in
                try? await Task.sleep(nanoseconds: nanoseconds)
                guard !Task.isCancelled else { return }
                self?.finish(.error(.cancelled)) // 承認が無いまま時間が過ぎた
            }
        }
        await unlock()
    }

    func retry() async {
        guard state == .retry else { return }
        state = .unlocking
        await unlock()
    }

    private func unlock() async {
        guard !finished, !unlocking, vault == nil else { return }
        unlocking = true
        let result = await backend.unlock()
        unlocking = false
        guard !finished else {
            // 待っているあいだに終わっていた(取り消し・時間切れ・切断)。開いたものは使わずに閉じる
            if case .unlocked(let opened) = result { opened.close() }
            return
        }
        switch result {
        case .unlocked(let opened):
            let matching = opened.candidates(for: [request.origin]).filter(\.matchesSite)
            guard !matching.isEmpty else {
                opened.close()
                return finish(.error(.noMatch))
            }
            vault = opened
            candidates = matching
            state = .choose
        case .needsApp: finish(.error(.notReady))
        case .cancelled: finish(.error(.cancelled))
        case .failed: state = .retry
        }
    }

    /// 候補を選んだとき(= 承認)。返すのはこの 1 件だけ。
    func select(_ candidate: AutoFillCandidateModel) {
        guard state == .choose, !finished, candidates.contains(candidate), let vault else { return }
        guard let value = vault.value(vaultId: candidate.vaultId, itemId: candidate.itemId) else { return finish(.error(.notReady)) }
        finish(.credential(value))
    }

    /// 利用者が閉じた・取り消した。
    func cancel() { finish(.error(.cancelled)) }

    /// 拡張が先に切断した。
    func abandon() { finish(.abandoned) }

    private func finish(_ outcome: Outcome) {
        guard !finished else { return }
        finished = true
        timer?.cancel()
        backend.cancel() // OS の生体の確認が出ていれば取り下げる(通った後でも鍵を読ませない)
        vault?.close() // 鍵をゼロ化する
        vault = nil
        candidates = []
        onFinish(outcome)
    }
}

/// 承認パネルを出す口(本番は `BridgePanelController`)。
@MainActor
protocol BridgePanelPresenting: AnyObject {
    func show(_ model: BridgeApprovalModel)
    func close()
}

/// 要求の受け付け(ADR-023 (b))。同時に扱うのは 1 件で、ほかは `busy`。終わった直後もしばらく `busy`(連打で誤承認を誘わせない)。
@MainActor
final class BridgeCoordinator {
    private let backend: (BridgeRequest) -> AutoFillBackend
    private let presenter: BridgePanelPresenting
    private let timeout: TimeInterval
    private let cooldown: TimeInterval
    private let shortCooldown: TimeInterval
    private let now: () -> Date
    private var active: BridgeApprovalModel?
    private var busyUntil: Date?

    init(
        backend: @escaping (BridgeRequest) -> AutoFillBackend, presenter: BridgePanelPresenting,
        timeout: TimeInterval = 120, cooldown: TimeInterval = 3, shortCooldown: TimeInterval = 1, now: @escaping () -> Date = Date.init
    ) {
        self.shortCooldown = shortCooldown
        self.backend = backend
        self.presenter = presenter
        self.timeout = timeout
        self.cooldown = cooldown
        self.now = now
    }

    /// 要求の本体を受け取る。応答は `respond` に 1 回だけ渡す(拡張が先に切断したときは渡さない)。
    /// 返り値は「拡張が先に切断した」ときに呼ぶ処理。
    func receive(_ body: Data, respond: @escaping (Data) -> Void) -> () -> Void {
        let request: BridgeRequest
        switch BridgeMessages.parse(body) {
        case .rejected(let answer):
            respond(answer)
            return {}
        case .fill(let parsed): request = parsed
        }
        if active != nil || busyUntil.map({ now() < $0 }) == true {
            respond(BridgeMessages.error(.busy, for: request))
            return {}
        }
        let model = BridgeApprovalModel(request: request, backend: backend(request), timeout: timeout) { [weak self] outcome in
            self?.finished(request, outcome, respond: respond)
        }
        active = model
        presenter.show(model)
        Task { await model.start() }
        return { [weak model] in model?.abandon() }
    }

    /// 進行中の要求を取り消す(画面のロック・スリープ・ユーザーの切り替え)。開いた保管庫と候補を捨て、`cancelled` を返す。
    func cancelActive() {
        active?.cancel()
    }

    private func finished(_ request: BridgeRequest, _ outcome: BridgeApprovalModel.Outcome, respond: (Data) -> Void) {
        active = nil
        presenter.close()
        switch outcome {
        case .credential(let value):
            respond(BridgeMessages.credential(for: request, username: value.username, password: value.password)
                ?? BridgeMessages.error(.notReady, for: request))
        case .error(let code):
            // 承認されずに終わった後は、しばらく次を受けない(パネルを出して前面を奪い続けさせない)。
            // 開けない・合うログインが無いときは短く(利用者がアプリを開いて解錠し直すのを妨げない)
            busyUntil = now().addingTimeInterval(code == .cancelled ? cooldown : shortCooldown)
            respond(BridgeMessages.error(code, for: request))
        case .abandoned:
            busyUntil = now().addingTimeInterval(cooldown)
        }
    }
}
