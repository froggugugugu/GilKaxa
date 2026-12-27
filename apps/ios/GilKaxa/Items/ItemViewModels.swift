import Foundation

/// 「誰がいつ更新したか」の文(FR-006)。
enum UpdatedByText {
    static func text(author: String, currentMemberId: String, at date: Date, pending: Bool) -> String {
        let f = DateFormatter()
        f.locale = Locale(identifier: "ja_JP")
        f.dateStyle = .medium
        f.timeStyle = .short
        let who = author == currentMemberId ? "あなた" : "メンバー \(author.prefix(8))"
        return "\(who)が \(f.string(from: date)) に更新" + (pending ? "(未送信)" : "")
    }
}

// MARK: - 一覧

@MainActor
final class ItemListViewModel: ObservableObject {
    @Published private(set) var items: [ItemSummary] = []
    @Published var query = "" { didSet { if query != oldValue { refilter() } } }
    @Published private(set) var restoreMarkedCount = 0
    /// 「パスワード変更を促す一覧」の件数(0 なら入口を出さない)。
    @Published private(set) var passwordReviewCount = 0
    /// 自動入力(拡張)で保存したパスキーを保管庫に入れられていないときの知らせ(無ければ nil)。
    @Published private(set) var passkeyImportNotice: PasskeyImportNotice?
    /// 同期の状態が承認待ち(`AwaitingApproval`)。導入のあと解錠中に移ってからも、承認されるまで一覧の上部に案内を出し続ける。
    @Published private(set) var awaitingApproval = false
    /// 一度でも読み込んだか(読み込む前は空状態ではなく読み込み中を出す)。
    @Published private(set) var loaded = false

    /// 選択を待っている編集の衝突の件数(0 なら入口を出さない。FR-024)。
    @Published private(set) var conflictCount = 0

    /// 共有の保管庫の「パスワード変更を促す一覧」(促すアイテムがある保管庫ぶん。FR-022。中身は Kotlin が決める)。
    @Published private(set) var vaultReviews: [VaultReviewModel] = []

    private let gateway: ItemsGateway
    private let care: ItemCareGateway?
    private let vaults: VaultsGateway?
    private let source: SyncStatusSource?
    private var token: SyncWatchToken?

    init(gateway: ItemsGateway, care: ItemCareGateway? = nil, vaults: VaultsGateway? = nil, source: SyncStatusSource? = nil) {
        self.gateway = gateway
        self.care = care
        self.vaults = vaults
        self.source = source
    }

    /// 検索中は一覧の上の入口を隠す。
    var shownVaultReviews: [VaultReviewModel] { query.trimmingCharacters(in: .whitespaces).isEmpty ? vaultReviews : [] }

    /// 検索中は一覧の上の入口を隠す。
    var showsConflictsEntry: Bool { conflictCount > 0 && query.trimmingCharacters(in: .whitespaces).isEmpty }

    /// 検索とタグで絞った結果。当たり方と並びは Kotlin の索引が決める(Swift で比べない。FR-026)。
    @Published private(set) var filtered: [ItemSummary] = []
    /// タグでの絞り込み(正規形のパス。nil は絞らない)。
    @Published var tag: String? { didSet { if tag != oldValue { refilter() } } }
    /// タグの木(絞り込みの選択肢)。
    @Published private(set) var tagTree: [TagNodeModel] = []

    private func refilter() {
        filtered = gateway.search(query: query, tag: tag)
    }

    /// 種類でも絞る(Mac の 3 ペインの左の選択。nil は種類で絞らない)。
    func filtered(kind: ItemKind?, vaultId: String? = nil) -> [ItemSummary] {
        filtered.filter { (kind == nil || $0.kind == kind) && (vaultId == nil || $0.vaultId == vaultId) }
    }

    func reload() {
        items = gateway.list().sorted { $0.name.localizedStandardCompare($1.name) == .orderedAscending }
        restoreMarkedCount = gateway.restoreMarkedItems().count
        passwordReviewCount = gateway.passwordChangeReview().count
        let reviews = vaults?.passwordReviews() ?? []
        if reviews != vaultReviews { vaultReviews = reviews }
        passkeyImportNotice = gateway.passkeyImportNotice()
        conflictCount = care?.conflicts().reduce(0) { $0 + $1.copies.count } ?? 0
        tagTree = gateway.tagTree()
        // 選んでいたタグが無くなったら、絞り込みを外す
        if let t = tag, !TagNodeModel.flatten(tagTree).contains(where: { $0.path == t }) { tag = nil }
        refilter()
        loaded = true
    }

    /// 検索中は一覧の上の入口を隠す(検索の結果だけを見せる)。
    var showsPasswordReviewEntry: Bool { passwordReviewCount > 0 && query.trimmingCharacters(in: .whitespaces).isEmpty }

    /// 検索中は出さない(検索の結果だけを見せる)。
    var visiblePasskeyImportNotice: PasskeyImportNotice? {
        query.trimmingCharacters(in: .whitespaces).isEmpty ? passkeyImportNotice : nil
    }

    /// 同期の状態が変わるたびに(pull で内容が変わりうるので)読み直す。
    func start() {
        reload()
        guard token == nil, let source else { return }
        awaitingApproval = source.current == .awaitingApproval
        token = source.watch { [weak self] state in
            self?.awaitingApproval = state == .awaitingApproval
            self?.reload()
        }
    }

    func stop() {
        token?.cancel()
        token = nil
    }

    func makeRestoreModel() -> RestoreResolveViewModel { RestoreResolveViewModel(gateway: gateway) }
}

// MARK: - 詳細

@MainActor
final class ItemDetailViewModel: ObservableObject {
    @Published private(set) var detail: ItemDetailModel?
    @Published private(set) var loaded = false
    @Published var revealSecrets = false
    @Published private(set) var history: [ItemVersionModel] = []
    @Published private(set) var preRestore: [PreRestoreVersionModel] = []
    @Published var errorMessage: String?
    @Published private(set) var copiedField: ItemDraft.Field?
    @Published private(set) var copiedTotp = false

    let itemId: String
    private let gateway: ItemsGateway
    private let copier: SecretCopying
    var gatewayForRestore: ItemsGateway { gateway }

    init(itemId: String, gateway: ItemsGateway, copier: SecretCopying) {
        self.itemId = itemId
        self.gateway = gateway
        self.copier = copier
    }

    func reload() {
        detail = gateway.detail(itemId: itemId)
        preRestore = (detail?.summary.restoreMarked ?? false) ? gateway.preRestoreVersions(itemId: itemId) : []
        loaded = true
    }

    /// 表示値(秘密は既定で伏せ字。`revealSecrets` で保存値)。
    var fields: [ItemFieldModel] {
        guard let d = detail?.draft else { return [] }
        return ItemDisplayFormatter.fields(d, revealSecrets: revealSecrets)
    }

    /// 「ウェブサイトを開く」で開く先(ログインの URL が開いてよい形のときだけ。`WebsiteLink`)。
    var websiteURL: URL? {
        guard let d = detail?.draft, d.kind == .login else { return nil }
        return WebsiteLink.url(from: d.url)
    }

    var updatedByText: String? {
        guard let s = detail?.summary else { return nil }
        return UpdatedByText.text(author: s.authorMember, currentMemberId: gateway.currentMemberId, at: s.updatedAt, pending: s.isPending)
    }

    func toggleReveal() { revealSecrets.toggle() }

    /// `date` の時点のワンタイムコード(ログインに設定があるときだけ)。
    func totpCode(at date: Date) -> TotpCodeModel? { detail?.draft?.totpCode(at: date) }

    /// いまのコードをコピーする(秘密として扱い、クリップボードから自動で消える)。
    func copyTotp(at date: Date) {
        guard let c = totpCode(at: date) else { return }
        copier.copy(c.code, isSecret: true)
        copiedTotp = true
        copiedField = nil
    }

    func copy(_ field: ItemFieldModel) {
        copier.copy(field.rawValue, isSecret: field.isSecret)
        copiedField = field.field
        copiedTotp = false
    }

    func loadHistory() { history = gateway.history(itemId: itemId) }

    func updatedByText(for v: ItemVersionModel) -> String {
        UpdatedByText.text(author: v.authorMember, currentMemberId: gateway.currentMemberId, at: v.updatedAt, pending: v.isPending)
    }

    /// 履歴の版に戻す(上書きされた版の取り出し。FR-008)。いまと同じ内容なら何も書かない(判定は Kotlin)。
    func restore(_ version: ItemVersionModel) -> Bool {
        do {
            try gateway.restoreVersion(itemId: itemId, version: version.version)
            reload()
            loadHistory()
            return true
        } catch let e as ItemsGatewayError {
            errorMessage = e.message
        } catch {
            errorMessage = "保存できませんでした"
        }
        return false
    }

    func delete() -> Bool {
        do {
            try gateway.delete(itemId: itemId)
            return true
        } catch let e as ItemsGatewayError {
            errorMessage = e.message
        } catch {
            errorMessage = "削除できませんでした"
        }
        return false
    }
}

// MARK: - 作成・編集

@MainActor
final class ItemEditViewModel: ObservableObject {
    @Published var draft: ItemDraft
    @Published private(set) var errors: [ItemDraftError] = []
    @Published var failure: String?
    @Published private(set) var loaded = false

    let itemId: String?
    private let gateway: ItemsGateway
    /// 読み込んだ(新規なら空の)内容。変更の有無の判定に使う。
    private var original: ItemDraft

    var isNew: Bool { itemId == nil }
    /// 保存していない変更がある(閉じるときに破棄の確認を出す)。
    var hasChanges: Bool { draft != original }
    /// 保存先(既定は個人保管庫。M1 は個人保管庫のみ)。
    let destinationName = "個人保管庫"

    init(itemId: String?, gateway: ItemsGateway) {
        self.itemId = itemId
        self.gateway = gateway
        self.draft = ItemDraft(kind: .login)
        self.original = ItemDraft(kind: .login)
        if itemId == nil { loaded = true }
    }

    /// 編集のときに現在の内容を読む。読めなければ失敗の文を出し、保存はできない。
    func load() {
        guard let id = itemId, !loaded else { return }
        guard let d = gateway.detail(itemId: id) else {
            failure = ItemsGatewayError.notFound.message
            loaded = true
            return
        }
        if let draft = d.draft {
            self.draft = draft
            self.original = draft
        } else {
            failure = d.summary.issue?.message ?? ItemReadIssue.invalidContent.message
        }
        loaded = true
    }

    var canSave: Bool { loaded && (isNew || !(failure != nil)) }

    /// 入力のたびに検証し直す(保存後でなく入力中にも表示できる)。
    func validate() { errors = draft.validate() }

    /// 保存する。成功したら true(画面を閉じる)。検証エラーは `errors`、そのほかは `failure`。
    func save() -> Bool {
        failure = nil
        errors = draft.validate()
        guard errors.isEmpty else { return false }
        do {
            if let id = itemId { try gateway.update(itemId: id, draft) } else { _ = try gateway.create(draft) }
            return true
        } catch ItemsGatewayError.invalid(let e) {
            errors = e
        } catch let e as ItemsGatewayError {
            failure = e.message
        } catch {
            failure = "保存できませんでした"
        }
        return false
    }

    func delete() -> Bool {
        guard let id = itemId else { return false }
        do {
            try gateway.delete(itemId: id)
            return true
        } catch let e as ItemsGatewayError {
            failure = e.message
        } catch {
            failure = "削除できませんでした"
        }
        return false
    }
}

// MARK: - 復元の印の解消

@MainActor
final class RestoreResolveViewModel: ObservableObject {
    @Published private(set) var items: [RestoreMarkedModel] = []
    @Published var errorMessage: String?
    private let gateway: ItemsGateway

    init(gateway: ItemsGateway) { self.gateway = gateway }

    var currentMemberId: String { gateway.currentMemberId }

    func reload() { items = gateway.restoreMarkedItems() }

    func versions(for itemId: String) -> [PreRestoreVersionModel] { gateway.preRestoreVersions(itemId: itemId) }

    /// 「現在の版のままにする」(復元前の版は消える)。
    func keepCurrent(itemId: String) {
        gateway.keepCurrentVersion(itemId: itemId)
        reload()
    }

    /// 「復元前の版を新しい版として送る」。
    func restore(orphanId: Int64) {
        do {
            try gateway.restorePreRestoreVersion(orphanId: orphanId)
        } catch let e as ItemsGatewayError {
            errorMessage = e.message
        } catch {
            errorMessage = "復元できませんでした"
        }
        reload()
    }
}

// MARK: - パスワード変更を促す一覧(FR-011)

/// 端末が無効化されたとき、本人がこの端末で見る一覧。載せるアイテムは Kotlin の `PasswordChangeReview` が決める
/// (自分の個人保管庫のログインだけ・名前順・パスワードは含めない)。各行から詳細へ進み、そこで編集してパスワードを変える。
@MainActor
final class PasswordReviewViewModel: ObservableObject {
    @Published private(set) var items: [PasswordReviewModel] = []
    private let gateway: ItemsGateway

    init(gateway: ItemsGateway) { self.gateway = gateway }

    func reload() { items = gateway.passwordChangeReview() }
}

/// アイテムの URL から、Safari で開いてよい URL を作る。
/// 共有の保管庫では他人が URL を入れられるので、`http` / `https` 以外(`javascript:`・他アプリの起動・`file:` など)は開かない。
/// `https://bank.example@evil.example` のようなユーザー情報付きの URL も、行き先を取り違えやすいので開かない。
/// スキームの無い `example.com` は `https://` を補う(1Password と同じ)。
enum WebsiteLink {
    static func url(from raw: String) -> URL? {
        let text = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty, !text.contains(where: { $0.isWhitespace }) else { return nil }
        let withScheme = text.contains("://") ? text : "https://" + text
        guard let c = URLComponents(string: withScheme),
              let scheme = c.scheme?.lowercased(), scheme == "https" || scheme == "http",
              let host = c.host, !host.isEmpty, host.contains(".") || host == "localhost",
              c.user == nil, c.password == nil
        else { return nil }
        return c.url
    }
}
