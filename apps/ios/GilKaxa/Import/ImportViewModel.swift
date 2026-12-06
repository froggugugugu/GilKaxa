import Foundation

/// 取り込みの確認画面の状態。受け取り → 計画(確認)→ 承認で書き込み。承認するまで何も書かない。
@MainActor
final class ImportViewModel: ObservableObject {
    enum State: Equatable {
        case loading
        case confirm(ImportPreview)
        case done(count: Int)
        case failed(String)
    }

    @Published private(set) var state: State = .loading
    /// 受け取ったデータの形の記録(DEBUG の確認用。秘密は入っていない)。
    @Published private(set) var diagnostics: [String] = []

    private let source: ImportSource
    private let gateway: ImportGateway
    private var started = false

    init(source: ImportSource, gateway: ImportGateway) {
        self.source = source
        self.gateway = gateway
    }

    func start() async {
        guard !started else { return }
        started = true
        do {
            let batch = try await source.load()
            diagnostics = batch.diagnostics
            switch gateway.plan(batch) {
            case .success(let preview): state = .confirm(preview)
            case .failure(let e): state = .failed(e.message)
            }
        } catch {
            state = .failed("取り込み元からデータを受け取れませんでした。取り込み元のアプリで、もう一度書き出してください。")
        }
    }

    /// 承認: 計画どおりに個人保管庫へ書く。
    func approve() {
        guard case .confirm = state else { return }
        switch gateway.apply() {
        case .success(let n): state = .done(count: n)
        case .failure(let e): state = .failed(e.message)
        }
    }
}

/// 届いた取り込みの依頼を、解錠中の画面が開くまで預かる。
@MainActor
final class ImportCoordinator: ObservableObject {
    struct Request: Identifiable {
        let id = UUID()
        let source: ImportSource
    }

    @Published var pending: Request?

    func receive(_ source: ImportSource) { pending = Request(source: source) }
}
