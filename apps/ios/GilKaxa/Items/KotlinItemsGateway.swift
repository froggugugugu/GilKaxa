import Foundation
import GkxApp

// MARK: - ItemDraft ⇔ ItemForm(Kotlin が唯一の正)

extension ItemDraft {
    /// Kotlin の平坦な形へ(種類に無い項目は Kotlin 側が使わない)。
    var kotlinForm: ItemForm {
        ItemForm(
            kind: kotlinKind,
            name: name, username: username, password: password, url: url, notes: notes, body: body, totp: totp,
            cardNumber: cardNumber, cardExpiry: cardExpiry, cardHolder: cardHolder, cardCode: cardCode
        )
    }

    private var kotlinKind: ItemFormKind {
        switch kind {
        case .login: return .login
        case .secureNote: return .secureNote
        case .creditCard: return .creditCard
        case .passkey: return .passkey
        }
    }

    /// Kotlin の `ItemForm` から(`KotlinItemsGateway.itemForm(view)` の結果)。
    init(kotlin f: ItemForm) {
        self.init(kind: f.kind == .secureNote ? .secureNote : (f.kind == .creditCard ? .creditCard : (f.kind == .passkey ? .passkey : .login)))
        name = f.name
        username = f.username
        password = f.password
        url = f.url
        notes = f.notes
        body = f.body
        totp = f.totp
        cardNumber = f.cardNumber
        cardExpiry = f.cardExpiry
        cardHolder = f.cardHolder
        cardCode = f.cardCode
    }

    /// 違反の一覧(空なら有効)。規則は Kotlin の `ItemSchema.validate`(`ItemForm.issues()`)。
    func validate() -> [ItemDraftError] {
        kotlinForm.issues().map(ItemDraftError.init(kotlin:))
    }

    /// `date` の時点のワンタイムコード(設定が無い・読めないときは nil)。計算は Kotlin(`ItemForm.totpCode`)。
    func totpCode(at date: Date) -> TotpCodeModel? {
        kotlinForm.totpCode(unixSeconds: Int64(date.timeIntervalSince1970)).map {
            TotpCodeModel(code: $0.code, secondsRemaining: Int($0.secondsRemaining), periodSeconds: Int($0.periodSeconds))
        }
    }

    /// カード番号が入力の誤りらしい(Kotlin の Luhn の検査)。警告だけで、保存は止めない。
    var cardNumberLooksMistyped: Bool { kotlinForm.cardNumberLooksMistyped }
}

extension ItemDraftError {
    init(kotlin i: ItemFormIssue) {
        self.init(field: ItemDraft.Field(rawValue: i.field), detail: i.field.isEmpty ? i.message : i.detail)
    }
}

/// 保存値 → 表示値(Kotlin の `ItemForm.displayFields` = `ItemDisplay.fields`)。名前は見出しに出すので項目からは外す。
enum ItemDisplayFormatter {
    /// 伏せ字(長さを漏らさない固定長。Kotlin の `ItemDisplay.MASK`)。
    static var mask: String { ItemForm.companion.MASK }

    static func fields(_ draft: ItemDraft, revealSecrets: Bool) -> [ItemFieldModel] {
        draft.kotlinForm.displayFields(revealSecrets: revealSecrets).compactMap { f in
            // ワンタイムコードの設定(URI)は項目として出さない。詳細はコードを別の行で出す
            guard let field = ItemDraft.Field(rawValue: f.field), field != .name, field != .totp else { return nil }
            return ItemFieldModel(field: field, displayText: f.text, rawValue: draft.value(field), isSecret: f.isSecret)
        }
    }
}

extension ItemsGatewayError {
    /// Kotlin の `AppError`(書き込みの結果)から。
    init(kotlin e: AppError) {
        switch e {
        case is AppErrorLocked: self = .locked
        case is AppErrorReadOnly: self = .readOnly
        case is AppErrorNotFound: self = .notFound
        case is AppErrorNoPersonalVault: self = .noPersonalVault
        case is AppErrorUnreadable: self = .unreadable
        case let i as AppErrorInvalidItem: self = .invalid(i.issues.map(ItemDraftError.init(kotlin:)))
        default: self = .failed
        }
    }
}

/// 「パスワード変更を促す一覧」の画面の名前(Kotlin の `PasswordChangeReview.TITLE`。管理者の案内もこの名前で指す)。
enum PasswordReviewText {
    static var title: String { PasswordChangeReview.shared.TITLE }
}

// MARK: - Gateway

/// `UnlockedVault`(Kotlin)の Swift 向けの口(`createItem` / `updateItem` / `itemForm` など。例外は投げず `AppResult` で返る)を
/// `ItemsGateway` に包む。内容は `ItemForm`(平坦な形)でやり取りし、低層の `ItemContent` には触れない(ARCH §3)。
@MainActor
final class KotlinItemsGateway: ItemsGateway {
    private let vault: UnlockedVault

    init(vault: UnlockedVault) { self.vault = vault }

    var currentMemberId: String { vault.memberId }

    // MARK: 変換(Kotlin → Swift。テストから直接呼ぶ)

    static func date(_ unixSeconds: Int64) -> Date { Date(timeIntervalSince1970: TimeInterval(unixSeconds)) }

    static func issue(_ f: ItemReadFailure) -> ItemReadIssue {
        if f === ItemReadFailure.noVaultKey { return .noVaultKey }
        if f === ItemReadFailure.authenticationFailed { return .authenticationFailed }
        if f === ItemReadFailure.unsupportedSchema { return .unsupportedSchema }
        return .invalidContent
    }

    private func form(_ v: ItemView) -> ItemForm? { vault.itemForm(view: v) }
    private func summary(from v: ItemView) -> ItemSummary { Self.summary(from: v, form: form(v)) }
    private func version(from v: ItemView) -> ItemVersionModel { Self.version(from: v, form: form(v)) }
    private func preRestore(from p: PreRestoreVersion) -> PreRestoreVersionModel { Self.preRestore(from: p, form: form(p.view)) }

    /// [form] は `UnlockedVault.itemForm(view:)` の結果(開けない・削除の版は nil)。
    static func summary(from v: ItemView, form: ItemForm?) -> ItemSummary {
        let d = form.map(ItemDraft.init(kotlin:))
        return ItemSummary(
            vaultId: v.vaultId, itemId: v.itemId, kind: d?.kind ?? .login,
            name: d?.name ?? "(開けないアイテム)",
            username: d.flatMap { $0.kind == .login && !$0.username.isEmpty ? $0.username : nil },
            url: d.flatMap { $0.url.isEmpty ? nil : $0.url },
            updatedAt: date(v.updatedAt), authorMember: v.authorMember,
            isPending: v.isPending, integrityWarning: v.integrityWarning, restoreMarked: v.restoreMarked,
            issue: v.failure.map(issue), conflictOf: v.conflictOf
        )
    }

    static func version(from v: ItemView, form: ItemForm?) -> ItemVersionModel {
        ItemVersionModel(
            version: v.version, draft: form.map(ItemDraft.init(kotlin:)), deleted: v.deleted, authorMember: v.authorMember,
            updatedAt: date(v.updatedAt), isPending: v.isPending, issue: v.failure.map(issue), resealed: v.resealed
        )
    }

    static func rejected(from r: RejectedChange) -> RejectedChangeModel {
        RejectedChangeModel(
            id: r.id, kind: r.kind === SyncPendingKind.delete_ ? .delete : .put, itemId: r.itemId,
            reason: r.reason, attempts: r.attempts, createdAt: date(r.createdAt)
        )
    }

    static func review(from r: ReviewLogin) -> PasswordReviewModel {
        PasswordReviewModel(itemId: r.itemId, name: r.name, username: r.username, url: r.url)
    }

    static func preRestore(from p: PreRestoreVersion, form: ItemForm?) -> PreRestoreVersionModel {
        PreRestoreVersionModel(orphanId: p.orphanId, version: version(from: p.view, form: form), marked: p.marked)
    }

    /// `AppResult` を Swift の `throws` に。
    @discardableResult
    private func unwrap(_ r: any AppResult) throws -> Any? {
        if let err = r as? AppResultErr { throw ItemsGatewayError(kotlin: err.error) }
        guard let ok = r as? AppResultOk<AnyObject> else { throw ItemsGatewayError.failed }
        return ok.value
    }

    // MARK: ItemsGateway

    func list() -> [ItemSummary] {
        index = nil // 一覧を読み直したら、検索の索引も作り直す
        return vault.listItems().map(summary(from:))
    }

    /// 検索の索引(Kotlin がメモリの中だけに作る。一覧を読み直すまで使い回す)。
    private var index: ItemSearchIndex?
    private func searchIndex() -> ItemSearchIndex {
        if let index { return index }
        let made = vault.searchIndex()
        index = made
        return made
    }

    func search(query: String, tag: String?) -> [ItemSummary] {
        searchIndex().items(query: query, tag: tag ?? "").map(summary(from:))
    }

    private static func node(_ n: TagNode) -> TagNodeModel {
        TagNodeModel(path: n.path, name: n.name, depth: Int(n.depth), count: Int(n.count), children: n.children.map(node))
    }

    func tagTree() -> [TagNodeModel] { searchIndex().tagTree.map(Self.node) }
    func allTags() -> [String] { searchIndex().allTags }
    func tags(itemId: String) -> [String] { find(itemId).flatMap(form)?.tags ?? [] }

    func setTags(itemId: String, tags: [String]) throws -> Bool {
        guard !vault.isLocked else { throw ItemsGatewayError.locked }
        guard let v = find(itemId) else { throw ItemsGatewayError.notFound }
        index = nil
        return (try unwrap(vault.setItemTags(vaultId: v.vaultId, itemId: itemId, tags: tags)) as? KotlinBoolean)?.boolValue ?? false
    }

    private func find(_ itemId: String) -> ItemView? { vault.listItems().first { $0.itemId == itemId } }

    func detail(itemId: String) -> ItemDetailModel? {
        guard let v = find(itemId) else { return nil }
        let f = form(v)
        return ItemDetailModel(summary: Self.summary(from: v, form: f), draft: f.map(ItemDraft.init(kotlin:)))
    }

    func history(itemId: String) -> [ItemVersionModel] {
        guard let v = find(itemId) else { return [] }
        return vault.itemHistory(vaultId: v.vaultId, itemId: itemId).map(version(from:))
    }

    func create(_ draft: ItemDraft) throws -> String {
        guard let id = try unwrap(vault.createItem(form: draft.kotlinForm)) as? String else { throw ItemsGatewayError.failed }
        return id
    }

    func update(itemId: String, _ draft: ItemDraft) throws {
        guard !vault.isLocked else { throw ItemsGatewayError.locked }
        guard let v = find(itemId) else { throw ItemsGatewayError.notFound }
        try unwrap(vault.updateItem(vaultId: v.vaultId, itemId: itemId, form: draft.kotlinForm))
    }

    func delete(itemId: String) throws {
        guard !vault.isLocked else { throw ItemsGatewayError.locked }
        guard let v = find(itemId) else { throw ItemsGatewayError.notFound }
        try unwrap(vault.deleteItem(vaultId: v.vaultId, itemId: itemId))
    }

    func restoreVersion(itemId: String, version: Int64) throws -> Bool {
        guard !vault.isLocked else { throw ItemsGatewayError.locked }
        guard let v = find(itemId) else { throw ItemsGatewayError.notFound }
        return (try unwrap(vault.restoreItemVersion(vaultId: v.vaultId, itemId: itemId, version: version)) as? KotlinBoolean)?.boolValue ?? false
    }

    func rejectedChanges() -> [RejectedChangeModel] { vault.rejectedChanges().map(Self.rejected(from:)) }

    func retryRejected(id: Int64) -> Bool { ((try? unwrap(vault.retryRejected(id: id))) as? KotlinBoolean)?.boolValue ?? false }
    func discardRejected(id: Int64) -> Bool { ((try? unwrap(vault.discardRejected(id: id))) as? KotlinBoolean)?.boolValue ?? false }

    func restoreMarkedItems() -> [RestoreMarkedModel] {
        vault.restoreMarkedItems().map {
            RestoreMarkedModel(vaultId: $0.vaultId, itemId: $0.itemId, current: $0.current.map(summary(from:)), preRestoreCount: Int($0.preRestoreCount))
        }
    }

    private func marked(_ itemId: String) -> RestoreMarkedItem? { vault.restoreMarkedItems().first { $0.itemId == itemId } }

    func preRestoreVersions(itemId: String) -> [PreRestoreVersionModel] {
        guard let m = marked(itemId) else { return [] }
        return vault.preRestoreVersions(vaultId: m.vaultId, itemId: itemId).map(preRestore(from:))
    }

    func keepCurrentVersion(itemId: String) -> Int {
        guard let m = marked(itemId) else { return 0 }
        return ((try? unwrap(vault.keepCurrentVersion(vaultId: m.vaultId, itemId: itemId))) as? KotlinInt)?.intValue ?? 0
    }

    func restorePreRestoreVersion(orphanId: Int64) throws {
        try unwrap(vault.restorePreRestoreVersion(orphanId: orphanId))
    }

    func passwordChangeReview() -> [PasswordReviewModel] { vault.passwordChangeReview().map(Self.review(from:)) }

    /// 直近の取り込みの結果(きっかけは Kotlin の中: 解錠の直後と前面への復帰)。ロックで読み直しても中身には触れない。
    func passkeyImportNotice() -> PasskeyImportNotice? {
        let status = vault.passkeyImportStatus
        return PasskeyImportNotice.from(remaining: Int(status.remaining), failed: status.failed)
    }
}
