import Combine
import Foundation

/// 管理者の「復元の宣言」(付録 B.3a / T75)。
/// 流れ: `prepare()` → 確認コードを表示 → 管理者がサーバーの出力と見比べて入力 → 確認項目をすべてチェック → `declare()`。
/// 確認コードの入力と確認項目のチェックがそろうまで宣言できない。確認コードの一致の判定は Kotlin(`RestoreAdmin.declare`)が行う。
@MainActor
final class RestoreDeclarationViewModel: ObservableObject {
    enum Phase: Equatable {
        case idle
        case loading
        case ready
        /// 準備できなかった(復元していない・鍵が無い・通信失敗など)。
        case unavailable(AdminFailure)
        case declared(RestoreOutcome)
    }

    private let gateway: AdminGateway

    @Published private(set) var phase: Phase = .idle
    @Published private(set) var draft: RestoreDraftInfo?
    /// 管理者が入力した確認コード(書式は自動で 4 文字 × 4 に揃える)。
    @Published private(set) var codeInput = ""
    @Published private(set) var checkedItemIds: Set<String> = []
    @Published private(set) var busy = false
    /// 宣言の失敗。nil でなければ画面に出す。
    @Published private(set) var error: AdminFailure?

    init(gateway: AdminGateway) {
        self.gateway = gateway
    }

    func setCodeInput(_ raw: String) {
        let formatted = RestoreCodeFormat.format(raw)
        if formatted != codeInput { codeInput = formatted }
        if error == .confirmCodeMismatch { error = nil }
    }

    func setChecked(_ id: String, _ on: Bool) {
        if on { checkedItemIds.insert(id) } else { checkedItemIds.remove(id) }
    }

    var allChecked: Bool {
        guard let d = draft, !d.checklist.isEmpty else { return false }
        return d.checklist.allSatisfy { checkedItemIds.contains($0.id) }
    }

    var codeComplete: Bool { RestoreCodeFormat.significantCount(codeInput) == RestoreCodeFormat.significantLength }

    /// 確認コードの入力と確認項目のチェックがそろっているときだけ宣言できる。
    var canDeclare: Bool {
        phase == .ready && draft != nil && codeComplete && allChecked && !busy
    }

    /// 確認コードと確認項目を用意する。やり直し(`RestoreMismatch` の後など)にも使う。
    func prepare() async {
        phase = .loading
        draft = nil
        codeInput = ""
        checkedItemIds = []
        error = nil
        switch await gateway.prepareRestore() {
        case .success(let d):
            draft = d
            phase = .ready
        case .failure(let e):
            phase = .unavailable(e)
        }
    }

    func declare() async {
        guard canDeclare, let draft else { return }
        busy = true
        error = nil
        defer { busy = false }
        switch await gateway.declareRestore(draft: draft, confirmedCode: codeInput, checklistAcknowledged: allChecked) {
        case .success(let outcome):
            phase = .declared(outcome)
        case .failure(let e):
            error = e
            // 署名しなかった。サーバーの値が変わった・未復元の場合は、この下書きでは続けられない。
            if e == .restoreMismatch || e == .notRestored {
                phase = .unavailable(e)
            }
        }
    }
}
