import Foundation

/// 左のペインの 1 行(Mac の 3 ペイン。ADR-021)。
/// いまある区分は「すべて・種類別・保管庫・管理」。タグを足すときは case を足し、`ThreePane.sidebar` と `ThreePane.items` に入れる。
enum SidebarItem: Hashable, Identifiable {
    case all
    case kind(ItemKind)
    /// 保管庫 1 つ(個人・共有)。中央の一覧をその保管庫に絞る。
    case vault(SidebarVault)
    /// 保管庫の一覧(共有の保管庫の作成・メンバーの入口)。中央に出す。
    case manageVaults
    /// 家族リカバリーの設定・承認。中央に出す。
    case familyRecovery
    /// タグ 1 つ(階層つき)。中央の一覧を、そのタグかその下のタグが付いたものに絞る。
    case tag(SidebarTag)
    /// ゴミ箱。中央に出す。
    case trash
    /// 管理者だけに出す。
    case admin(AdminPane)

    var id: String {
        switch self {
        case .all: return "all"
        case .kind(let k): return "kind.\(k.rawValue)"
        case .vault(let v): return "vault.\(v.id)"
        case .manageVaults: return "vaults.manage"
        case .familyRecovery: return "familyRecovery"
        case .tag(let t): return "tag.\(t.path)"
        case .trash: return "trash"
        case .admin(let p): return "admin.\(p.rawValue)"
        }
    }

    var title: String {
        switch self {
        case .all: return "すべて"
        case .kind(let k): return k.title
        case .vault(let v): return v.title
        case .manageVaults: return "保管庫を管理"
        case .familyRecovery: return "家族リカバリー"
        case .tag(let t): return t.name
        case .trash: return "ゴミ箱"
        case .admin(let p): return p.title
        }
    }

    var symbol: String {
        switch self {
        case .all: return "tray.full"
        case .kind(let k): return k.symbol
        case .vault(let v): return Theme.VaultStyle.symbol(isPersonal: v.isPersonal, icon: v.icon)
        case .manageVaults: return Theme.Symbol.manageVaults
        case .familyRecovery: return "person.2.badge.key"
        case .tag: return "tag"
        case .trash: return "trash"
        case .admin(let p): return p.symbol
        }
    }

    var isAdmin: Bool { if case .admin = self { return true } else { return false } }

    /// 中央にアイテムの一覧を出す区分か(管理・保管庫の管理は、中央に自分の画面を出す)。
    var showsItems: Bool {
        switch self {
        case .all, .kind, .vault, .tag: return true
        case .manageVaults, .familyRecovery, .trash, .admin: return false
        }
    }
}

/// 左のペインの保管庫 1 つ。同じ保管庫かどうかは ID だけで決める(名前が変わっても選択を保つ)。
struct SidebarVault: Hashable {
    let id: String
    let title: String
    let isPersonal: Bool
    /// 持ち主が選んだ色とアイコンの ID(無ければ nil)。
    let color: String?
    let icon: String?

    init(_ v: VaultModel) {
        id = v.id
        title = v.title
        isPersonal = v.isPersonal
        color = v.color
        icon = v.icon
    }

    static func == (a: SidebarVault, b: SidebarVault) -> Bool { a.id == b.id }
    func hash(into hasher: inout Hasher) { hasher.combine(id) }
}

/// 左のペインのタグ 1 つ。同じタグかどうかは正規形のパスだけで決める。`depth` は字下げ、`count` は件数の表示に使う。
struct SidebarTag: Hashable {
    let path: String
    let name: String
    let depth: Int
    let count: Int

    init(_ n: TagNodeModel) {
        path = n.path
        name = n.name
        depth = n.depth
        count = n.count
    }

    static func == (a: SidebarTag, b: SidebarTag) -> Bool { a.path == b.path }
    func hash(into hasher: inout Hasher) { hasher.combine(path) }
}

struct SidebarSection: Identifiable, Equatable {
    let id: String
    /// 見出し(nil なら出さない)。
    let title: String?
    let items: [SidebarItem]
}

/// 右のペインに出すもの。
enum DetailPane: Equatable {
    /// 何も選んでいない(案内を出す)。
    case placeholder
    case item(id: String)
    /// 管理の区分(中身は中央のペインに出し、右は空ける)。
    case none
}

/// 3 ペインの決まり(画面から切り離した純粋な関数。テストはここを確かめる)。
enum ThreePane {
    /// 左のペインの並び。保管庫の区分は保管庫を読めたときに、管理の区分は管理者にだけ出す。
    static func sidebar(isAdmin: Bool, vaults: [VaultModel] = [], tags: [TagNodeModel] = []) -> [SidebarSection] {
        var sections = [
            SidebarSection(id: "items", title: "アイテム", items: [.all] + ItemKind.allCases.map(SidebarItem.kind) + [.trash]),
        ]
        if !vaults.isEmpty {
            sections.append(SidebarSection(id: "vaults", title: "保管庫", items: vaults.map { .vault(SidebarVault($0)) } + [.manageVaults]))
        }
        if !tags.isEmpty {
            // タグの木は上から順の 1 列にし、階層は字下げで出す
            sections.append(SidebarSection(id: "tags", title: "タグ", items: TagNodeModel.flatten(tags).map { .tag(SidebarTag($0)) }))
        }
        sections.append(SidebarSection(id: "account", title: "アカウント", items: [.familyRecovery]))
        if isAdmin {
            sections.append(SidebarSection(id: "admin", title: "管理", items: AdminPane.allCases.map(SidebarItem.admin)))
        }
        return sections
    }

    /// 左の選択で中央の一覧を絞る(検索の絞り込みは一覧の側で重ねる)。
    static func items(_ all: [ItemSummary], for selection: SidebarItem) -> [ItemSummary] {
        switch selection {
        case .all: return all
        case .kind(let kind): return all.filter { $0.kind == kind }
        case .vault(let v): return all.filter { $0.vaultId == v.id }
        case .tag: return all // タグの絞り込みは一覧の側(Kotlin の索引)で掛ける
        case .manageVaults, .familyRecovery, .trash, .admin: return []
        }
    }

    /// 一覧に掛ける種類の絞り込み(無ければ nil)。
    static func kindFilter(for selection: SidebarItem) -> ItemKind? {
        if case .kind(let kind) = selection { return kind }
        return nil
    }

    /// 一覧に掛ける保管庫の絞り込み(無ければ nil)。
    static func vaultFilter(for selection: SidebarItem) -> String? {
        if case .vault(let v) = selection { return v.id }
        return nil
    }

    /// 左のペインの字下げの段数(タグの階層だけ)。
    static func indent(of item: SidebarItem) -> Int {
        if case .tag(let t) = item { return t.depth }
        return 0
    }

    /// 左のペインの件数の印(タグだけ。0 は出さない)。
    static func badge(of item: SidebarItem) -> Int {
        if case .tag(let t) = item { return t.count }
        return 0
    }

    /// 一覧に掛けるタグの絞り込み(無ければ nil)。
    static func tagFilter(for selection: SidebarItem) -> String? {
        if case .tag(let t) = selection { return t.path }
        return nil
    }

    /// 右のペイン。中央で選んだアイテムが、いまの絞り込みに残っていればそれを出す。
    static func detail(sidebar: SidebarItem, selectedItemId: String?, visible: [ItemSummary]) -> DetailPane {
        if !sidebar.showsItems { return .none }
        guard let id = selectedItemId, visible.contains(where: { $0.itemId == id }) else { return .placeholder }
        return .item(id: id)
    }

    /// 左の選択を変えたあとに残す中央の選択。絞り込みから外れたら選択を外す。
    static func selectionAfterChangingSidebar(to sidebar: SidebarItem, selectedItemId: String?, all: [ItemSummary]) -> String? {
        guard let id = selectedItemId, items(all, for: sidebar).contains(where: { $0.itemId == id }) else { return nil }
        return id
    }

    /// 管理者でなくなった(ロック・別の人の解錠)ときに、管理の区分の選択を戻す。
    static func validSidebar(_ current: SidebarItem, isAdmin: Bool) -> SidebarItem {
        current.isAdmin && !isAdmin ? .all : current
    }

    /// 選んでいた保管庫が無くなった(抜けた・外された)ときに、選択を「すべて」へ戻す。
    static func validSidebar(_ current: SidebarItem, vaults: [VaultModel]) -> SidebarItem {
        if case .vault(let v) = current, !vaults.contains(where: { $0.id == v.id }) { return .all }
        return current
    }

    /// 選んでいたタグが無くなった(最後の 1 件から外した)ときに、選択を「すべて」へ戻す。
    static func validSidebar(_ current: SidebarItem, tags: [TagNodeModel]) -> SidebarItem {
        if case .tag(let t) = current, !TagNodeModel.flatten(tags).contains(where: { $0.path == t.path }) { return .all }
        return current
    }
}
