import Foundation
#if canImport(UIKit)
import UIKit
#elseif canImport(AppKit)
import AppKit
#endif

/// アイテム操作の口。画面と ViewModel はこれだけを見る(Kotlin の `ItemRepository` は `KotlinItemsGateway` が包む)。
/// アイテムは ID だけで指す(M1 は個人保管庫のみで、アイテム ID は UUID なので保管庫をまたいで一意)。
@MainActor
protocol ItemsGateway: AnyObject {
    /// 自分のメンバー ID(「あなた」の表示用)。
    var currentMemberId: String { get }
    func list() -> [ItemSummary]
    func detail(itemId: String) -> ItemDetailModel?
    /// 履歴(新しい版が先頭。削除の版も含む)。
    func history(itemId: String) -> [ItemVersionModel]
    /// 個人保管庫(既定)に作る。作ったアイテムの ID を返す。
    func create(_ draft: ItemDraft) throws -> String
    func update(itemId: String, _ draft: ItemDraft) throws
    func delete(itemId: String) throws
    /// 履歴の版に戻す(その版の内容が新しい版になる)。いまと同じ内容なら何も書かず false。判定は Kotlin。
    @discardableResult func restoreVersion(itemId: String, version: Int64) throws -> Bool

    /// 検索(FR-026)。当たり方と並びは Kotlin の `ItemSearchIndex`(名前・URL・ユーザー名・タグ。秘密は対象にしない)。
    /// `query` が空なら全件(名前順)。`tag` があれば、そのタグかその下のタグが付いたものに絞る。
    func search(query: String, tag: String?) -> [ItemSummary]
    /// タグの木(最上位のタグの一覧)。
    func tagTree() -> [TagNodeModel]
    /// 使われているタグ(正規形。入力の候補)。
    func allTags() -> [String]
    func tags(itemId: String) -> [String]
    /// タグだけを付け替える(どの種類でも)。正規形へそろえるのは Kotlin。いまと同じなら false。
    @discardableResult func setTags(itemId: String, tags: [String]) throws -> Bool

    func rejectedChanges() -> [RejectedChangeModel]
    @discardableResult func retryRejected(id: Int64) -> Bool
    @discardableResult func discardRejected(id: Int64) -> Bool

    func restoreMarkedItems() -> [RestoreMarkedModel]
    func preRestoreVersions(itemId: String) -> [PreRestoreVersionModel]
    /// 「現在の版のままにする」。消した件数。
    @discardableResult func keepCurrentVersion(itemId: String) -> Int
    /// 「復元前の版を新しい版として送る」。
    func restorePreRestoreVersion(orphanId: Int64) throws

    /// 「パスワード変更を促す一覧」(FR-011)。端末が無効化されたとき、本人がこの端末で見る。
    func passwordChangeReview() -> [PasswordReviewModel]

    /// 自動入力(拡張)で保存したパスキーのうち、保管庫に入れられていないものの知らせ。無ければ nil。
    func passkeyImportNotice() -> PasskeyImportNotice?
}

/// 自動入力(拡張)で保存したパスキーを保管庫に入れられていないことの知らせ(一覧の下に 1 行で出す)。
/// 件数と理由の区別だけを持つ(サイトの名前などは持たない。残ったものは開けないので分からない)。
enum PasskeyImportNotice: Equatable {
    /// 取り込めずに残ったものが `count` 件ある(この端末にしか無く、同期されない)。
    case leftover(count: Int)
    /// 取り込み自体がまだできていない(個人保管庫がまだ届いていないなど)。
    case notImportedYet

    var message: String {
        switch self {
        case .leftover(let count):
            return "自動入力で保存したパスキーのうち、\(count) 件を保管庫に入れられませんでした。サイトでパスキーを登録し直してください。"
        case .notImportedYet:
            return "自動入力で保存したパスキーを、まだ保管庫に入れられていません。同期が終わってから、もう一度 GilKaxa を開いてください。"
        }
    }

    /// 取り込めずに残った件数と、取り込みの失敗から決める。残った件数があればそちらを優先する(利用者がすることがはっきりしている)。
    static func from(remaining: Int, failed: Bool) -> PasskeyImportNotice? {
        if remaining > 0 { return .leftover(count: remaining) }
        return failed ? .notImportedYet : nil
    }
}

/// コピーの口(本番は `GuardedClipboardCopier`。テストは差し替える)。
@MainActor
protocol SecretCopying: AnyObject {
    func copy(_ value: String, isSecret: Bool)
}

/// T52 の `ClipboardGuard` を通すコピー。秘密(パスワード・メモ・本文)は端末内だけ・設定時間(既定 60 秒)後に自動で消える。
/// 秘密でない項目(ユーザー名・URL)は消さずに置く(Universal Clipboard には流さない)。
@MainActor
final class GuardedClipboardCopier: SecretCopying {
    func copy(_ value: String, isSecret: Bool) {
        if isSecret {
            ClipboardGuard.copy(value)
        } else {
            #if canImport(UIKit)
            UIPasteboard.general.setItems([[UIPasteboard.typeAutomatic: value]], options: [.localOnly: true])
            #elseif canImport(AppKit)
            NSPasteboard.general.clearContents()
            NSPasteboard.general.setString(value, forType: .string)
            #endif
        }
    }
}

/// 解錠中でないときの口(空の一覧。書き込みは `locked`)。
@MainActor
final class UnavailableItemsGateway: ItemsGateway {
    var currentMemberId: String { "" }
    func list() -> [ItemSummary] { [] }
    func detail(itemId: String) -> ItemDetailModel? { nil }
    func history(itemId: String) -> [ItemVersionModel] { [] }
    func create(_ draft: ItemDraft) throws -> String { throw ItemsGatewayError.locked }
    func update(itemId: String, _ draft: ItemDraft) throws { throw ItemsGatewayError.locked }
    func delete(itemId: String) throws { throw ItemsGatewayError.locked }
    func restoreVersion(itemId: String, version: Int64) throws -> Bool { throw ItemsGatewayError.locked }
    func search(query: String, tag: String?) -> [ItemSummary] { [] }
    func tagTree() -> [TagNodeModel] { [] }
    func allTags() -> [String] { [] }
    func tags(itemId: String) -> [String] { [] }
    func setTags(itemId: String, tags: [String]) throws -> Bool { throw ItemsGatewayError.locked }
    func rejectedChanges() -> [RejectedChangeModel] { [] }
    func retryRejected(id: Int64) -> Bool { false }
    func discardRejected(id: Int64) -> Bool { false }
    func restoreMarkedItems() -> [RestoreMarkedModel] { [] }
    func preRestoreVersions(itemId: String) -> [PreRestoreVersionModel] { [] }
    func keepCurrentVersion(itemId: String) -> Int { 0 }
    func restorePreRestoreVersion(orphanId: Int64) throws { throw ItemsGatewayError.locked }
    func passwordChangeReview() -> [PasswordReviewModel] { [] }
    func passkeyImportNotice() -> PasskeyImportNotice? { nil }
}

/// メモリ上の実装。ViewModel のテストの差し替えと、DEBUG の画面確認(`-gkxDemoItems 1`。T55 の XCUITest 用)に使う。
/// 版の履歴・未送信・送れなかった変更・復元の印を再現できる(テストが直接 `rejected` などを書き換える)。
@MainActor
final class InMemoryItemsGateway: ItemsGateway {
    struct StoredVersion {
        var version: Int64
        var draft: ItemDraft?
        var deleted: Bool
        var author: String
        var updatedAt: Date
        var pending: Bool
    }

    var currentMemberId: String
    var canWrite = true
    var hasPersonalVault = true
    var now: () -> Date
    private(set) var versions: [String: [StoredVersion]] = [:]
    private var order: [String] = []
    var rejected: [RejectedChangeModel] = []
    var integrityWarnings: Set<String> = []
    var restoreMarks: [String: [PreRestoreVersionModel]] = [:]
    private(set) var retried: [Int64] = []
    private(set) var discarded: [Int64] = []
    private(set) var kept: [String] = []
    private var nextId = 1

    init(memberId: String = "me", now: @escaping () -> Date = Date.init) {
        self.currentMemberId = memberId
        self.now = now
    }

    /// テスト・デモ用に確定済みの版を直接入れる(他のメンバーが書いた版など)。
    @discardableResult
    func seed(_ draft: ItemDraft, itemId: String? = nil, author: String? = nil, updatedAt: Date? = nil, pending: Bool = false) -> String {
        let id = itemId ?? "item-\(nextId)"
        nextId += 1
        if versions[id] == nil { order.append(id) }
        let v = Int64((versions[id]?.count ?? 0) + 1)
        versions[id, default: []].append(
            StoredVersion(version: v, draft: draft, deleted: false, author: author ?? currentMemberId, updatedAt: updatedAt ?? now(), pending: pending)
        )
        return id
    }

    func markSynced() {
        for k in versions.keys { for i in versions[k]!.indices { versions[k]![i].pending = false } }
    }

    private func latest(_ id: String) -> StoredVersion? { versions[id]?.last }

    private func summary(_ id: String, _ v: StoredVersion) -> ItemSummary? {
        guard let d = v.draft else { return nil }
        return ItemSummary(
            vaultId: "personal", itemId: id, kind: d.kind, name: d.name,
            username: d.kind == .login ? d.username : nil, url: d.url.isEmpty ? nil : d.url,
            updatedAt: v.updatedAt, authorMember: v.author, isPending: v.pending,
            integrityWarning: integrityWarnings.contains(id), restoreMarked: !(restoreMarks[id] ?? []).isEmpty, issue: nil
        )
    }

    func list() -> [ItemSummary] {
        order.compactMap { id in latest(id).flatMap { $0.deleted ? nil : summary(id, $0) } }
    }

    func detail(itemId: String) -> ItemDetailModel? {
        guard let v = latest(itemId), !v.deleted, let s = summary(itemId, v) else { return nil }
        return ItemDetailModel(summary: s, draft: v.draft)
    }

    func history(itemId: String) -> [ItemVersionModel] {
        (versions[itemId] ?? []).reversed().map {
            ItemVersionModel(version: $0.version, draft: $0.draft, deleted: $0.deleted, authorMember: $0.author, updatedAt: $0.updatedAt, isPending: $0.pending, issue: nil)
        }
    }

    private func requireWritable() throws {
        guard canWrite else { throw ItemsGatewayError.readOnly }
    }

    func create(_ draft: ItemDraft) throws -> String {
        try requireWritable()
        guard hasPersonalVault else { throw ItemsGatewayError.noPersonalVault }
        let errors = draft.validate()
        guard errors.isEmpty else { throw ItemsGatewayError.invalid(errors) }
        return seed(draft, pending: true)
    }

    func update(itemId: String, _ draft: ItemDraft) throws {
        try requireWritable()
        let errors = draft.validate()
        guard errors.isEmpty else { throw ItemsGatewayError.invalid(errors) }
        guard let l = latest(itemId), !l.deleted else { throw ItemsGatewayError.notFound }
        versions[itemId]!.append(StoredVersion(version: l.version + 1, draft: draft, deleted: false, author: currentMemberId, updatedAt: now(), pending: true))
    }

    func delete(itemId: String) throws {
        try requireWritable()
        guard let l = latest(itemId), !l.deleted else { throw ItemsGatewayError.notFound }
        versions[itemId]!.append(StoredVersion(version: l.version + 1, draft: nil, deleted: true, author: currentMemberId, updatedAt: now(), pending: true))
    }

    func restoreVersion(itemId: String, version: Int64) throws -> Bool {
        try requireWritable()
        guard let l = latest(itemId), !l.deleted, let v = versions[itemId]?.first(where: { $0.version == version }), let draft = v.draft else {
            throw ItemsGatewayError.notFound
        }
        if draft == l.draft { return false }
        versions[itemId]!.append(StoredVersion(version: l.version + 1, draft: draft, deleted: false, author: currentMemberId, updatedAt: now(), pending: true))
        return true
    }

    // 検索とタグ(テストと見本用の簡単な実装。本物の当たり方・正規形は Kotlin が決める)
    private(set) var tagsById: [String: [String]] = [:]

    func search(query: String, tag: String?) -> [ItemSummary] {
        let tokens = query.split(whereSeparator: \.isWhitespace).map(String.init)
        return list()
            .filter { item in
                let own = tagsById[item.itemId] ?? []
                if let tag, !tag.isEmpty, !own.contains(where: { $0 == tag || $0.hasPrefix(tag + "/") }) { return false }
                let haystacks = [item.name, item.url ?? "", item.username ?? ""] + own
                return tokens.allSatisfy { t in
                    haystacks.contains { $0.range(of: t, options: [.caseInsensitive, .widthInsensitive, .diacriticInsensitive]) != nil }
                }
            }
            .sorted { $0.name.localizedStandardCompare($1.name) == .orderedAscending }
    }

    func allTags() -> [String] {
        let live = Set(list().map(\.itemId))
        return Array(Set(tagsById.filter { live.contains($0.key) }.values.flatMap { $0 })).sorted()
    }

    func tagTree() -> [TagNodeModel] {
        let live = Set(list().map(\.itemId))
        let sets = tagsById.filter { live.contains($0.key) }.values
        func nodes(under prefix: String, depth: Int) -> [TagNodeModel] {
            let all = sets.flatMap { $0 }.filter { prefix.isEmpty || $0.hasPrefix(prefix + "/") }
            let names = Set(all.compactMap { $0.dropFirst(prefix.isEmpty ? 0 : prefix.count + 1).split(separator: "/").first.map(String.init) })
            return names.sorted().map { name in
                let path = prefix.isEmpty ? name : prefix + "/" + name
                let count = sets.filter { tags in tags.contains { $0 == path || $0.hasPrefix(path + "/") } }.count
                return TagNodeModel(path: path, name: name, depth: depth, count: count, children: nodes(under: path, depth: depth + 1))
            }
        }
        return nodes(under: "", depth: 0)
    }

    func tags(itemId: String) -> [String] { tagsById[itemId] ?? [] }

    func setTags(itemId: String, tags: [String]) throws -> Bool {
        try requireWritable()
        guard let l = latest(itemId), !l.deleted else { throw ItemsGatewayError.notFound }
        let cleaned = Array(Set(tags.map { $0.trimmingCharacters(in: .whitespaces) })).sorted()
        guard !cleaned.contains(where: { $0.isEmpty || $0.hasPrefix("/") || $0.hasSuffix("/") }) else { throw ItemsGatewayError.failed }
        if cleaned == (tagsById[itemId] ?? []) { return false }
        tagsById[itemId] = cleaned
        return true
    }

    func rejectedChanges() -> [RejectedChangeModel] { rejected }

    func retryRejected(id: Int64) -> Bool {
        guard rejected.contains(where: { $0.id == id }) else { return false }
        retried.append(id)
        rejected.removeAll { $0.id == id }
        return true
    }

    func discardRejected(id: Int64) -> Bool {
        guard rejected.contains(where: { $0.id == id }) else { return false }
        discarded.append(id)
        rejected.removeAll { $0.id == id }
        return true
    }

    func restoreMarkedItems() -> [RestoreMarkedModel] {
        restoreMarks.keys.sorted().compactMap { id in
            guard let marks = restoreMarks[id], !marks.isEmpty else { return nil }
            let current = latest(id).flatMap { $0.deleted ? nil : summary(id, $0) }
            return RestoreMarkedModel(vaultId: "personal", itemId: id, current: current, preRestoreCount: marks.filter(\.marked).count)
        }
    }

    func preRestoreVersions(itemId: String) -> [PreRestoreVersionModel] { restoreMarks[itemId] ?? [] }

    func keepCurrentVersion(itemId: String) -> Int {
        let n = (restoreMarks[itemId] ?? []).filter(\.marked).count
        restoreMarks[itemId] = nil
        kept.append(itemId)
        return n
    }

    func restorePreRestoreVersion(orphanId: Int64) throws {
        try requireWritable()
        for (id, marks) in restoreMarks {
            guard let m = marks.first(where: { $0.orphanId == orphanId && $0.marked }) else { continue }
            if let d = m.version.draft {
                try update(itemId: id, d)
            } else {
                try delete(itemId: id)
            }
            restoreMarks[id] = nil
            return
        }
        throw ItemsGatewayError.notFound
    }

    /// 差し替え用(テストが直接書き換える)。
    var passkeyNotice: PasskeyImportNotice?
    func passkeyImportNotice() -> PasskeyImportNotice? { passkeyNotice }

    /// 差し替え用の写し(本物の規則は Kotlin の `PasswordChangeReview`: 個人保管庫のログインだけ・名前順)。この口の項目はすべて個人保管庫。
    func passwordChangeReview() -> [PasswordReviewModel] {
        list().filter { $0.kind == .login }
            .map { PasswordReviewModel(itemId: $0.itemId, name: $0.name, username: $0.username ?? "", url: $0.url) }
            .sorted { $0.name < $1.name }
    }
}
