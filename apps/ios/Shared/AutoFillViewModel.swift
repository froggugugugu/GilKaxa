import Foundation

// 自動入力拡張の画面の状態(T111。ADR-018)。本体と拡張の両方のターゲットに入る(単体テストは本体のターゲットから行う)。
// 拡張は呼ばれるたびに生体を求め、生体が通るまで候補も値も出さない。書き込みも通信もしない。

/// 候補の 1 件(Kotlin の `AutoFillCandidate` の写し。秘密は含まない)。
struct AutoFillCandidateModel: Identifiable, Equatable {
    let vaultId: String
    let itemId: String
    let name: String
    let username: String
    let url: String
    let matchesSite: Bool
    var id: String { vaultId + "/" + itemId }
}

/// 入力する値。
struct AutoFillValue: Equatable {
    let username: String
    let password: String
}

/// 生体で開いた後の読み取り(Kotlin の `AutoFillSession`)。
protocol AutoFillVault: AnyObject {
    func candidates(for sites: [String]) -> [AutoFillCandidateModel]
    func value(vaultId: String, itemId: String) -> AutoFillValue?
    func value(recordId: String) -> AutoFillValue?
    /// 本体が最後に同期できた時刻(まだ同期していなければ nil)。拡張は同期しない。
    var lastSyncedAt: Date? { get }
    func close()
}

enum AutoFillUnlockResult {
    case unlocked(AutoFillVault)
    /// 拡張だけでは開けない(未導入・本体で未解錠・生体が使えない・DB の版が違う)。本体を開いて解錠してもらう。
    case needsApp
    /// 利用者が Face ID の画面を取り消した。
    case cancelled
    /// Face ID が通らなかった。もう一度試せる。
    case failed
}

/// 置き場を開いて生体で解錠する口(本番は `KotlinAutoFillBackend`)。
protocol AutoFillBackend {
    func unlock() async -> AutoFillUnlockResult
}

@MainActor
final class AutoFillViewModel: ObservableObject {
    enum State: Equatable {
        /// 生体を待っている(最初の状態)。
        case locked
        /// 生体が通り、候補を出している。
        case list
        case needsApp
        /// Face ID が通らなかった・取り消された。もう一度試せる。
        case retry
    }

    @Published private(set) var state: State = .locked
    @Published private(set) var candidates: [AutoFillCandidateModel] = []
    @Published var query = ""
    /// 本体が最後に同期できた時刻(候補がいつの時点のものか)。
    @Published private(set) var lastSyncedAt: Date?

    private let backend: AutoFillBackend
    private var vault: AutoFillVault?
    private var unlocking = false

    init(backend: AutoFillBackend) { self.backend = backend }

    /// 一覧の入口: 生体で開いて、開いているサイトの候補を先頭に並べる。
    func unlock(sites: [String]) async {
        guard vault == nil, !unlocking else { return }
        unlocking = true
        defer { unlocking = false }
        switch await backend.unlock() {
        case .unlocked(let v):
            vault = v
            candidates = v.candidates(for: sites)
            lastSyncedAt = v.lastSyncedAt
            state = .list
        case .needsApp: state = .needsApp
        case .cancelled, .failed: state = .retry
        }
    }

    /// 候補を選んだとき。生体が通っていなければ nil。
    func select(_ candidate: AutoFillCandidateModel) -> AutoFillValue? {
        guard state == .list else { return nil }
        return vault?.value(vaultId: candidate.vaultId, itemId: candidate.itemId)
    }

    /// QuickType バーの候補が選ばれたとき: 生体で開いて、その 1 件の値だけを返す。開けない・見つからないときは nil
    ///(`state` が理由。`needsApp` / `retry`、見つからなければ一覧へ)。
    func provide(recordId: String, sites: [String]) async -> AutoFillValue? {
        await unlock(sites: sites)
        guard state == .list else { return nil }
        return vault?.value(recordId: recordId)
    }

    /// 検索の絞り込み(名前・ユーザー名・URL。空白区切りの語をすべて含む)。開いているサイトの候補が先頭のまま。
    var filtered: [AutoFillCandidateModel] {
        let tokens = query.split(whereSeparator: \.isWhitespace).map(String.init)
        if tokens.isEmpty { return candidates }
        return candidates.filter { c in
            tokens.allSatisfy { t in
                [c.name, c.username, c.url].contains { $0.range(of: t, options: [.caseInsensitive, .widthInsensitive, .diacriticInsensitive]) != nil }
            }
        }
    }

    var matching: [AutoFillCandidateModel] { filtered.filter(\.matchesSite) }
    var others: [AutoFillCandidateModel] { filtered.filter { !$0.matchesSite } }

    /// 一覧の下に出す文。拡張は同期しないので、候補は本体が最後に同期した時点のもの。
    var syncNote: String {
        guard let lastSyncedAt else { return "まだ同期していません。GilKaxa のアプリを開くと同期します。" }
        let f = DateFormatter()
        f.locale = Locale(identifier: "ja_JP")
        f.dateStyle = .medium
        f.timeStyle = .short
        return "最後の同期: \(f.string(from: lastSyncedAt))。新しい変更は、GilKaxa のアプリを開くと反映されます。"
    }

    /// 鍵をゼロ化する(拡張の画面を閉じるとき。何度呼んでもよい)。
    func close() {
        vault?.close()
        vault = nil
        candidates = []
        if state == .list { state = .locked }
    }
}
