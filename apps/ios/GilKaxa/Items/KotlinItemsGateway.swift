import Foundation
import GkxApp

/// `ItemRepository`(Kotlin)を `ItemsGateway` に包む。
///
/// 【重要・shared/app 側の不足】XCFramework は `shared/app` の型だけを出し、低層は export しない(ARCH §3)ため、Swift から次が見えない:
///  1. `LoginItem` / `SecureNoteItem`(ItemContent は `name` と `type` だけ)→ ユーザー名・パスワード・URL・メモ・本文を読めず、作成・編集もできない
///  2. `ItemSchema.validate` / `ItemDisplay.fields`(Swift 側の `ItemDraft.validate` / `ItemDisplayFormatter` で同じ規則を写している)
///  3. `SyncStatus` の各 case(空のプロトコルで、`SyncStatusParser` が `description()` を読む暫定)
///  4. `ItemRepository` の書き込みは `@Throws` が無く、権限なし・存在しない・ロック中・個人保管庫なしの例外は Swift で受けられずアプリが落ちる
///     (本ゲートウェイは事前確認で避けられる範囲だけ避ける)
/// 解消するには shared/app に Swift 向けの口(平坦な `ItemForm` と `ItemRepository` の `@Throws` 版、`SyncStatusInfo`)を足す。
/// 足りるまで、読めない内容は `ItemReadIssue.bridgeMissing`、作成・編集は `ItemsGatewayError.bridgeUnavailable` で返す。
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

    static func kind(_ t: DomainItemType?) -> ItemKind { t === DomainItemType.secureNote ? .secureNote : .login }

    static func summary(from v: ItemView) -> ItemSummary {
        ItemSummary(
            vaultId: v.vaultId, itemId: v.itemId, kind: kind(v.content?.type),
            name: v.content?.name ?? "(開けないアイテム)",
            username: nil, url: nil,
            updatedAt: date(v.updatedAt), authorMember: v.authorMember,
            isPending: v.isPending, integrityWarning: v.integrityWarning, restoreMarked: v.restoreMarked,
            issue: v.failure.map(issue)
        )
    }

    static func version(from v: ItemView) -> ItemVersionModel {
        ItemVersionModel(
            version: v.version, draft: nil, deleted: v.deleted, authorMember: v.authorMember,
            updatedAt: date(v.updatedAt), isPending: v.isPending,
            issue: v.failure.map(issue) ?? (v.deleted ? nil : .bridgeMissing)
        )
    }

    static func rejected(from r: RejectedChange) -> RejectedChangeModel {
        RejectedChangeModel(
            id: r.id, kind: r.kind === SyncPendingKind.delete_ ? .delete : .put, itemId: r.itemId,
            reason: r.reason, attempts: r.attempts, createdAt: date(r.createdAt)
        )
    }

    static func preRestore(from p: PreRestoreVersion) -> PreRestoreVersionModel {
        PreRestoreVersionModel(orphanId: p.orphanId, version: version(from: p.view), marked: p.marked)
    }

    // MARK: ItemsGateway

    private func all() -> [ItemView] { vault.isLocked ? [] : vault.items.list(vaultId: nil) }

    func list() -> [ItemSummary] { all().map(Self.summary(from:)) }

    private func find(_ itemId: String) -> ItemView? { all().first { $0.itemId == itemId } }

    func detail(itemId: String) -> ItemDetailModel? {
        guard let v = find(itemId) else { return nil }
        var s = Self.summary(from: v)
        if s.issue == nil { s = withIssue(s, .bridgeMissing) }
        return ItemDetailModel(summary: s, draft: nil)
    }

    private func withIssue(_ s: ItemSummary, _ i: ItemReadIssue) -> ItemSummary {
        ItemSummary(
            vaultId: s.vaultId, itemId: s.itemId, kind: s.kind, name: s.name, username: s.username, url: s.url,
            updatedAt: s.updatedAt, authorMember: s.authorMember, isPending: s.isPending,
            integrityWarning: s.integrityWarning, restoreMarked: s.restoreMarked, issue: i
        )
    }

    func history(itemId: String) -> [ItemVersionModel] {
        guard let v = find(itemId) else { return [] }
        return vault.items.history(vaultId: v.vaultId, itemId: itemId).map(Self.version(from:))
    }

    func create(_ draft: ItemDraft) throws -> String {
        let errors = draft.validate()
        guard errors.isEmpty else { throw ItemsGatewayError.invalid(errors) }
        throw ItemsGatewayError.bridgeUnavailable("LoginItem / SecureNoteItem が Swift に公開されていない")
    }

    func update(itemId: String, _ draft: ItemDraft) throws {
        let errors = draft.validate()
        guard errors.isEmpty else { throw ItemsGatewayError.invalid(errors) }
        throw ItemsGatewayError.bridgeUnavailable("LoginItem / SecureNoteItem が Swift に公開されていない")
    }

    func delete(itemId: String) throws {
        guard !vault.isLocked else { throw ItemsGatewayError.locked }
        guard let v = find(itemId) else { throw ItemsGatewayError.notFound }
        vault.items.delete(vaultId: v.vaultId, itemId: itemId)
    }

    func rejectedChanges() -> [RejectedChangeModel] {
        vault.isLocked ? [] : vault.items.rejectedChanges().map(Self.rejected(from:))
    }

    func retryRejected(id: Int64) -> Bool { !vault.isLocked && vault.items.retryRejected(id: id) }
    func discardRejected(id: Int64) -> Bool { !vault.isLocked && vault.items.discardRejected(id: id) }

    func restoreMarkedItems() -> [RestoreMarkedModel] {
        guard !vault.isLocked else { return [] }
        return vault.items.restoreMarkedItems().map {
            RestoreMarkedModel(vaultId: $0.vaultId, itemId: $0.itemId, current: $0.current.map(Self.summary(from:)), preRestoreCount: Int($0.preRestoreCount))
        }
    }

    func preRestoreVersions(itemId: String) -> [PreRestoreVersionModel] {
        guard !vault.isLocked, let m = vault.items.restoreMarkedItems().first(where: { $0.itemId == itemId }) else { return [] }
        return vault.items.preRestoreVersions(vaultId: m.vaultId, itemId: itemId).map(Self.preRestore(from:))
    }

    func keepCurrentVersion(itemId: String) -> Int {
        guard !vault.isLocked, let m = vault.items.restoreMarkedItems().first(where: { $0.itemId == itemId }) else { return 0 }
        return Int(vault.items.keepCurrentVersion(vaultId: m.vaultId, itemId: itemId))
    }

    func restorePreRestoreVersion(orphanId: Int64) throws {
        guard !vault.isLocked else { throw ItemsGatewayError.locked }
        // 印の付いた版でなければ Kotlin は例外(Swift では受けられない)なので、先に確かめる。
        let known = vault.items.restoreMarkedItems().contains { m in
            vault.items.preRestoreVersions(vaultId: m.vaultId, itemId: m.itemId).contains { $0.orphanId == orphanId && $0.marked }
        }
        guard known else { throw ItemsGatewayError.notFound }
        // 復元前の版の内容を開いて積み直す処理は Kotlin 側に閉じている(内容を Swift に出さない)。書き込み権限なし・復号不能の例外は @Throws が無いと受けられない。
        vault.items.restorePreRestoreVersion(orphanId: orphanId)
    }
}
