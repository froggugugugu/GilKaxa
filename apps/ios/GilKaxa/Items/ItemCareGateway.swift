import Foundation
import GkxApp

// ゴミ箱(FR-025)と衝突(FR-024)の口。判定(戻せるか・どれが写しか・30 日)は Kotlin が持ち、ここは写すだけ。

/// ゴミ箱の 1 件。`name` は削除の直前の内容から(開けなければ「(開けないアイテム)」)。
struct TrashedItemModel: Identifiable, Equatable {
    let vaultId: String
    let itemId: String
    let kind: ItemKind
    let name: String
    let deletedAt: Date
    let deletedBy: String
    /// ゴミ箱から消える時刻(削除から 30 日。端末の表示の規則)。
    let expiresAt: Date
    /// 削除がまだサーバーに届いていない。
    let isPending: Bool
    /// 「戻す」を出せるか(Kotlin の `TrashedItem.canRestore`。削除の版しか端末に無ければ false)。
    let canRestore: Bool
    var id: String { itemId }
}

/// 衝突の片側(元のアイテムか、写し)。
struct ConflictSideModel: Identifiable, Equatable {
    let summary: ItemSummary
    /// 内容(開けなければ nil)。
    let draft: ItemDraft?
    var id: String { summary.itemId }
}

/// 選択を待っている衝突: 同じ版からの別々の編集がぶつかり、あとから届いた側が「写し」として残っている。
struct ItemConflictModel: Identifiable, Equatable {
    let vaultId: String
    let originalItemId: String
    /// 元のアイテム(削除された・開けないときは nil)。
    let original: ConflictSideModel?
    let copies: [ConflictSideModel]
    var id: String { originalItemId }
}

enum ConflictChoiceModel: Equatable, CaseIterable {
    case keepOriginal, keepCopy, keepBoth
}

@MainActor
protocol ItemCareGateway: AnyObject {
    var currentMemberId: String { get }
    /// ゴミ箱(新しい削除が先頭)。
    func trash() -> [TrashedItemModel]
    func restoreFromTrash(vaultId: String, itemId: String) throws
    func conflicts() -> [ItemConflictModel]
    func resolveConflict(vaultId: String, copyItemId: String, choice: ConflictChoiceModel) throws
}

@MainActor
final class UnavailableItemCareGateway: ItemCareGateway {
    var currentMemberId: String { "" }
    func trash() -> [TrashedItemModel] { [] }
    func restoreFromTrash(vaultId: String, itemId: String) throws { throw ItemsGatewayError.locked }
    func conflicts() -> [ItemConflictModel] { [] }
    func resolveConflict(vaultId: String, copyItemId: String, choice: ConflictChoiceModel) throws { throw ItemsGatewayError.locked }
}

/// メモリ上の実装(ViewModel のテストと、DEBUG の画面確認用)。
@MainActor
final class InMemoryItemCareGateway: ItemCareGateway {
    var currentMemberId = "me"
    var trashed: [TrashedItemModel]
    var conflictList: [ItemConflictModel]
    var nextError: ItemsGatewayError?
    private(set) var restored: [String] = []
    private(set) var resolved: [(copyItemId: String, choice: ConflictChoiceModel)] = []

    init(trashed: [TrashedItemModel] = [], conflicts: [ItemConflictModel] = []) {
        self.trashed = trashed
        conflictList = conflicts
    }

    private func failIfNeeded() throws {
        if let e = nextError { nextError = nil; throw e }
    }

    func trash() -> [TrashedItemModel] { trashed }

    func restoreFromTrash(vaultId: String, itemId: String) throws {
        try failIfNeeded()
        guard let i = trashed.firstIndex(where: { $0.itemId == itemId }), trashed[i].canRestore else { throw ItemsGatewayError.notFound }
        trashed.remove(at: i)
        restored.append(itemId)
    }

    func conflicts() -> [ItemConflictModel] { conflictList }

    func resolveConflict(vaultId: String, copyItemId: String, choice: ConflictChoiceModel) throws {
        try failIfNeeded()
        guard let i = conflictList.firstIndex(where: { c in c.copies.contains { $0.id == copyItemId } }) else { throw ItemsGatewayError.notFound }
        let c = conflictList[i]
        let rest = c.copies.filter { $0.id != copyItemId }
        if rest.isEmpty {
            conflictList.remove(at: i)
        } else {
            conflictList[i] = ItemConflictModel(vaultId: c.vaultId, originalItemId: c.originalItemId, original: c.original, copies: rest)
        }
        resolved.append((copyItemId, choice))
    }

    static func side(_ id: String, name: String = "銀行", password: String, author: String = "me", at: Date = Date(timeIntervalSince1970: 1_000)) -> ConflictSideModel {
        let draft = ItemDraft.login(name: name, username: "hanako", password: password, url: "https://bank.example")
        return ConflictSideModel(
            summary: ItemSummary(
                vaultId: "personal", itemId: id, kind: .login, name: name, username: "hanako", url: "https://bank.example",
                updatedAt: at, authorMember: author, isPending: false, integrityWarning: false, restoreMarked: false, issue: nil
            ),
            draft: draft
        )
    }

    static func trashedItem(_ id: String, name: String = "古いログイン", canRestore: Bool = true, deletedAt: Date = Date(), days: Double = 30) -> TrashedItemModel {
        TrashedItemModel(
            vaultId: "personal", itemId: id, kind: .login, name: name, deletedAt: deletedAt, deletedBy: "me",
            expiresAt: deletedAt.addingTimeInterval(days * 86_400), isPending: false, canRestore: canRestore
        )
    }
}

/// Kotlin の実体(`UnlockedVault` の `trash` / `restoreFromTrash` / `conflicts` / `resolveConflict`)。
@MainActor
final class KotlinItemCareGateway: ItemCareGateway {
    private let vault: UnlockedVault

    init(vault: UnlockedVault) { self.vault = vault }

    var currentMemberId: String { vault.memberId }

    private func date(_ unix: Int64) -> Date { Date(timeIntervalSince1970: TimeInterval(unix)) }

    private func side(_ v: ItemView) -> ConflictSideModel {
        let form = vault.itemForm(view: v)
        return ConflictSideModel(summary: KotlinItemsGateway.summary(from: v, form: form), draft: form.map(ItemDraft.init(kotlin:)))
    }

    private func check(_ r: any AppResult) throws {
        if let err = r as? AppResultErr { throw ItemsGatewayError(kotlin: err.error) }
        guard r is AppResultOk<AnyObject> else { throw ItemsGatewayError.failed }
    }

    func trash() -> [TrashedItemModel] {
        vault.trash().map { t in
            let s = t.last.map { KotlinItemsGateway.summary(from: $0, form: vault.itemForm(view: $0)) }
            return TrashedItemModel(
                vaultId: t.vaultId, itemId: t.itemId, kind: s?.kind ?? .login, name: s?.name ?? "(開けないアイテム)",
                deletedAt: date(t.deletedAt), deletedBy: t.deletedBy, expiresAt: date(t.expiresAt), isPending: t.isPending, canRestore: t.canRestore
            )
        }
    }

    func restoreFromTrash(vaultId: String, itemId: String) throws {
        try check(vault.restoreFromTrash(vaultId: vaultId, itemId: itemId))
    }

    func conflicts() -> [ItemConflictModel] {
        vault.conflicts().map {
            ItemConflictModel(vaultId: $0.vaultId, originalItemId: $0.originalItemId, original: $0.original.map(side), copies: $0.copies.map(side))
        }
    }

    func resolveConflict(vaultId: String, copyItemId: String, choice: ConflictChoiceModel) throws {
        let c: ConflictChoice
        switch choice {
        case .keepOriginal: c = .keepOriginal
        case .keepCopy: c = .keepCopy
        case .keepBoth: c = .keepBoth
        }
        try check(vault.resolveConflict(vaultId: vaultId, copyItemId: copyItemId, choice: c))
    }
}

/// 口の選び方(解錠中は Kotlin の実体)。DEBUG の `-gkxDemoItems 1` では見本。
@MainActor
enum ItemCareBackend {
    static func gateway(for container: AppContainer) -> ItemCareGateway {
        #if DEBUG
        if ItemsBackend.demoEnabled { return demo }
        #endif
        if let vault = container.unlockedVault { return KotlinItemCareGateway(vault: vault) }
        return UnavailableItemCareGateway()
    }

    #if DEBUG
    /// 見本: ゴミ箱に 2 件(戻せる・戻せない)、衝突が 1 件(パスワードが違う)。
    static let demo = InMemoryItemCareGateway(
        trashed: [
            InMemoryItemCareGateway.trashedItem("demo-trash-1", name: "古い通販", deletedAt: Date().addingTimeInterval(-3 * 86_400)),
            InMemoryItemCareGateway.trashedItem("demo-trash-2", name: "(開けないアイテム)", canRestore: false, deletedAt: Date().addingTimeInterval(-29.5 * 86_400)),
        ],
        conflicts: [
            ItemConflictModel(
                vaultId: "personal", originalItemId: "demo-original",
                original: InMemoryItemCareGateway.side("demo-original", password: "from-the-mac", author: "me", at: Date().addingTimeInterval(-3_600)),
                copies: [InMemoryItemCareGateway.side("demo-copy", password: "from-the-iphone", author: "me", at: Date().addingTimeInterval(-1_800))]
            ),
        ]
    )
    #endif
}
