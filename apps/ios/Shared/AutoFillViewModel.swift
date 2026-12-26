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
    /// ワンタイムコードの設定があるか(コードの欄の一覧に出す。FR-016)。
    var hasOneTimeCode = false
    var id: String { vaultId + "/" + itemId }
}

/// 入力する値。
struct AutoFillValue: Equatable {
    let username: String
    let password: String
}

/// パスキーの候補の 1 件(Kotlin の `PasskeyCandidate` の写し。秘密は含まない。FR-017)。
struct PasskeyCandidateModel: Identifiable, Equatable {
    let recordId: String
    let name: String
    let username: String
    let relyingParty: String
    var id: String { recordId }
}

/// サイトがパスキーでのサインインを求めている、という依頼(OS が渡した値のまま。作り変えない)。
struct PasskeyRequest: Equatable {
    /// RP ID(URL ではない)。パスキーの照合は、この文字列の完全一致だけ(判断は Kotlin)。
    let relyingParty: String
    let clientDataHash: Data
    /// 空でなければ、このクレデンシャル ID のパスキーだけ。
    var allowedCredentialIds: [Data] = []
}

/// パスキーの認証応答(サイトへ返すもの)。秘密鍵は Kotlin の外へ出ない。
struct PasskeyAssertionValue: Equatable {
    let userHandle: Data
    let relyingParty: String
    let signature: Data
    let clientDataHash: Data
    let authenticatorData: Data
    let credentialId: Data
}

/// サイトがパスキーの登録を求めている、という依頼(OS が渡した値のまま。作り変えない)。
struct PasskeyRegistrationRequest: Equatable {
    let relyingParty: String
    let userName: String
    let userHandle: Data
    let clientDataHash: Data
    /// サイトが ES256(P-256)を受け付けるか。受け付けなければ作らない(GilKaxa が作れるのは ES256 だけ)。
    let supportsES256: Bool
    /// サイトが「すでに登録済みなら作らない」と指定したクレデンシャル ID(iOS 18 以降。それより前は空)。
    var excludedCredentialIds: [Data] = []
}

/// パスキーの登録応答(サイトへ返すもの)と、作ったパスキーの識別子。秘密鍵は Kotlin の外へ出ない。
struct PasskeyRegistrationValue: Equatable {
    let recordId: String
    let relyingParty: String
    let userName: String
    let userHandle: Data
    let clientDataHash: Data
    let credentialId: Data
    let attestationObject: Data
}

/// 登録の結果(Kotlin の `PasskeyRegistrationOutcome` の写し)。
enum PasskeySaveResult: Equatable {
    case registered(PasskeyRegistrationValue)
    /// 除外の一覧のパスキーをすでに持っている(作っていない)。
    case excluded
    /// 拡張だけでは保存できない(個人保管庫がまだ無いなど)。本体を開いてもらう。
    case unavailable
    case failed
}

/// 登録を断った理由(画面の文と、OS へ返すエラーの種類を決める)。
enum PasskeyRefusal: Equatable {
    /// サイトが ES256 を受け付けない。
    case unsupportedAlgorithm
    /// このサイトのパスキーをすでに持っている(除外の一覧に当たった)。
    case alreadyRegistered
    /// 作れなかった・受け渡し領域に書けなかった。
    case failed
}

/// 拡張が何を求められているか。
enum AutoFillKind: Equatable {
    /// ユーザー名とパスワード。
    case password
    /// ワンタイムコード(コードの欄。iOS 18 以降)。
    case oneTimeCode
    /// パスキーだけ(QuickType バーのパスキーの候補から来たとき。パスワードは返せない)。
    case passkey
}

/// 拡張が OS に返すもの。
enum AutoFillOutput: Equatable {
    case password(AutoFillValue)
    case oneTimeCode(String)
    case passkeyAssertion(PasskeyAssertionValue)
    case passkeyRegistration(PasskeyRegistrationValue)
}

/// 生体で開いた後の読み取り(Kotlin の `AutoFillSession`)。
protocol AutoFillVault: AnyObject {
    func candidates(for sites: [String]) -> [AutoFillCandidateModel]
    func value(vaultId: String, itemId: String) -> AutoFillValue?
    func value(recordId: String) -> AutoFillValue?
    /// いまのワンタイムコード(計算は Kotlin)。設定が無ければ nil。
    func oneTimeCode(vaultId: String, itemId: String) -> String?
    func oneTimeCode(recordId: String) -> String?
    /// サイト(RP ID)のパスキーの候補。`allowed` が空でなければ、そのクレデンシャル ID のものだけ。
    func passkeyCandidates(relyingParty: String, allowed: [Data]) -> [PasskeyCandidateModel]
    /// 選ばれたパスキーで署名した認証応答(署名は Kotlin)。無い・サイトが違うときは nil。生体が通った直後にだけ呼ぶ。
    func passkeyAssertion(recordId: String, request: PasskeyRequest) -> PasskeyAssertionValue?
    /// 新しいパスキーを作って受け渡し領域に置く(保管庫に入れるのは本体)。生体が通り、利用者が保存を承認した直後にだけ呼ぶ。
    func registerPasskey(_ request: PasskeyRegistrationRequest) -> PasskeySaveResult
    /// ログインの保存で何を出すか(判定は Kotlin。何も書かない)。生体が通った直後にだけ呼ぶ。
    func planSaveLogin(_ request: SaveLoginRequestModel) -> SaveLoginPlanModel
    /// 新しいログインを受け渡し領域に置く(保管庫に入れるのは本体)。生体が通り、利用者が保存を承認した直後にだけ呼ぶ。
    func saveNewLogin(_ request: SaveLoginRequestModel) -> SaveLoginResult
    /// 既存のログインのパスワードの更新を受け渡し領域に置く。生体が通り、利用者が更新を承認した直後にだけ呼ぶ。
    func saveLoginUpdate(recordId: String, password: String) -> SaveLoginResult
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
    /// 進行中の `unlock()` を取り下げる(OS の生体の確認を閉じ、鍵を読まずに `.cancelled` で終わらせる)。
    /// 依頼そのものが無くなったとき(Mac の Chrome 拡張の要求の切断・取り消し・時間切れ)に呼ぶ。以後の `unlock()` も開かない。
    func cancel()
}

extension AutoFillBackend {
    func cancel() {}
}

/// `unlock()` の取り下げの印と、いま出している生体の確認(`KotlinAutoFillBackend` が持つ)。
final class AutoFillUnlockCancellation: @unchecked Sendable {
    private let lock = NSLock()
    private var cancelled = false
    private var onCancel: (() -> Void)?

    var isCancelled: Bool {
        lock.lock(); defer { lock.unlock() }
        return cancelled
    }

    /// 取り下げのときに呼ぶ処理(生体の確認を閉じる)を預ける。すでに取り下げ済みなら預からずに false。
    func begin(onCancel work: @escaping () -> Void) -> Bool {
        lock.lock(); defer { lock.unlock() }
        guard !cancelled else { return false }
        onCancel = work
        return true
    }

    func end() {
        lock.lock(); onCancel = nil; lock.unlock()
    }

    func cancel() {
        lock.lock()
        cancelled = true
        let work = onCancel
        onCancel = nil
        lock.unlock()
        work?()
    }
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
        /// 生体が通り、パスキーの保存の確認を出している(承認するまで作らない)。
        case confirmRegistration
        /// パスキーの登録を断った(作っていない)。
        case refused(PasskeyRefusal)
    }

    @Published private(set) var state: State = .locked
    @Published private(set) var candidates: [AutoFillCandidateModel] = []
    /// 開いているサイトのパスキー(サイトがパスキーを求めているときだけ)。
    @Published private(set) var passkeys: [PasskeyCandidateModel] = []
    @Published var query = ""
    /// 本体が最後に同期できた時刻(候補がいつの時点のものか)。
    @Published private(set) var lastSyncedAt: Date?

    /// 何を求められているか(呼び出しの入口で決まる)。コードの欄では、コードの設定があるログインだけを出す。
    @Published private(set) var kind: AutoFillKind = .password

    private let backend: AutoFillBackend
    private var vault: AutoFillVault?
    private var unlocking = false
    private var passkeyRequest: PasskeyRequest?
    /// 登録の依頼(確認画面に出すサイトとユーザー名)。
    @Published private(set) var registration: PasskeyRegistrationRequest?

    init(backend: AutoFillBackend) { self.backend = backend }

    /// 一覧の入口: 生体で開いて、開いているサイトの候補を先頭に並べる。
    /// `passkey` があれば(サイトがパスキーを求めていれば)、そのサイトのパスキーも並べる。
    func unlock(sites: [String], kind: AutoFillKind = .password, passkey: PasskeyRequest? = nil) async {
        guard vault == nil, !unlocking else { return }
        unlocking = true
        defer { unlocking = false }
        self.kind = kind
        switch await backend.unlock() {
        case .unlocked(let v):
            vault = v
            passkeyRequest = passkey
            passkeys = passkey.map { v.passkeyCandidates(relyingParty: $0.relyingParty, allowed: $0.allowedCredentialIds) } ?? []
            switch kind {
            case .password: candidates = v.candidates(for: sites)
            case .oneTimeCode: candidates = v.candidates(for: sites).filter(\.hasOneTimeCode)
            case .passkey: candidates = [] // パスキーの依頼にパスワードは返せない
            }
            lastSyncedAt = v.lastSyncedAt
            state = .list
        case .needsApp: state = .needsApp
        case .cancelled, .failed: state = .retry
        }
    }

    /// 候補を選んだとき。生体が通っていなければ nil。コードの欄ではコードだけを返す(パスワードは取り出さない)。
    func select(_ candidate: AutoFillCandidateModel) -> AutoFillOutput? {
        guard state == .list else { return nil }
        switch kind {
        case .password: return vault?.value(vaultId: candidate.vaultId, itemId: candidate.itemId).map(AutoFillOutput.password)
        case .oneTimeCode: return vault?.oneTimeCode(vaultId: candidate.vaultId, itemId: candidate.itemId).map(AutoFillOutput.oneTimeCode)
        case .passkey: return nil
        }
    }

    /// パスキーの候補を選んだとき。生体が通っていなければ nil。署名は Kotlin が行い、秘密鍵はここへ来ない。
    func select(passkey candidate: PasskeyCandidateModel) -> AutoFillOutput? {
        guard state == .list, let request = passkeyRequest else { return nil }
        return vault?.passkeyAssertion(recordId: candidate.recordId, request: request).map(AutoFillOutput.passkeyAssertion)
    }

    /// QuickType バーのパスキーの候補が選ばれたとき: 生体で開いて、その 1 件で署名した認証応答だけを返す。
    /// 開けないときは nil(`state` が理由)。見つからない・識別子が無いときは、そのサイトのパスキーの一覧へ。
    func providePasskey(recordId: String?, request: PasskeyRequest) async -> AutoFillOutput? {
        await unlock(sites: [], kind: .passkey, passkey: request)
        guard state == .list, let recordId else { return nil }
        return vault?.passkeyAssertion(recordId: recordId, request: request).map(AutoFillOutput.passkeyAssertion)
    }

    // MARK: パスキーの登録(FR-017)

    /// 登録の入口: 生体で開いて、保存の確認を出す。作るのは `confirmRegistration()`(利用者が承認したとき)。
    /// サイトが ES256 を受け付けないとき・除外の一覧のパスキーをすでに持っているときは、作らずに断る。
    func prepareRegistration(_ request: PasskeyRegistrationRequest) async {
        guard vault == nil, !unlocking else { return }
        registration = request
        kind = .passkey
        // 作れない方式なら、生体を求める前に断る
        guard request.supportsES256 else { state = .refused(.unsupportedAlgorithm); return }
        unlocking = true
        defer { unlocking = false }
        switch await backend.unlock() {
        case .unlocked(let v):
            vault = v
            lastSyncedAt = v.lastSyncedAt
            // 早めに知らせる(作るときにも Kotlin がもう一度確かめる)
            if !request.excludedCredentialIds.isEmpty,
               !v.passkeyCandidates(relyingParty: request.relyingParty, allowed: request.excludedCredentialIds).isEmpty {
                closeVault()
                state = .refused(.alreadyRegistered)
            } else {
                state = .confirmRegistration
            }
        case .needsApp: state = .needsApp
        case .cancelled, .failed: state = .retry
        }
    }

    /// 利用者が保存を承認したとき。作って受け渡し領域に置けたら登録応答を返す。それ以外は nil(`state` が理由)で、サイトへは何も返さない。
    func confirmRegistration() -> AutoFillOutput? {
        guard state == .confirmRegistration, let request = registration, let vault else { return nil }
        switch vault.registerPasskey(request) {
        case .registered(let value): return .passkeyRegistration(value)
        case .excluded: closeVault(); state = .refused(.alreadyRegistered)
        case .unavailable: closeVault(); state = .needsApp
        case .failed: closeVault(); state = .refused(.failed)
        }
        return nil
    }

    private func closeVault() {
        vault?.close()
        vault = nil
    }

    /// QuickType バーの候補が選ばれたとき: 生体で開いて、その 1 件の値だけを返す。開けない・見つからないときは nil
    ///(`state` が理由。`needsApp` / `retry`、見つからなければ一覧へ)。
    func provide(recordId: String, sites: [String], kind: AutoFillKind = .password) async -> AutoFillOutput? {
        await unlock(sites: sites, kind: kind)
        guard state == .list else { return nil }
        switch kind {
        case .password: return vault?.value(recordId: recordId).map(AutoFillOutput.password)
        case .oneTimeCode: return vault?.oneTimeCode(recordId: recordId).map(AutoFillOutput.oneTimeCode)
        case .passkey: return nil
        }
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

    /// 検索で絞ったパスキー(名前・ユーザー名・サイト)。
    var filteredPasskeys: [PasskeyCandidateModel] {
        let tokens = query.split(whereSeparator: \.isWhitespace).map(String.init)
        if tokens.isEmpty { return passkeys }
        return passkeys.filter { c in
            tokens.allSatisfy { t in
                [c.name, c.username, c.relyingParty].contains { $0.range(of: t, options: [.caseInsensitive, .widthInsensitive, .diacriticInsensitive]) != nil }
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
        passkeys = []
        passkeyRequest = nil
        if state == .list || state == .confirmRegistration { state = .locked }
    }
}
