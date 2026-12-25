import Foundation

/// 左のペインの 1 行(Mac の 3 ペイン。ADR-021)。
/// いまある区分は「すべて・種類別・管理」。保管庫やタグを足すときは case を足し、`ThreePane.sidebar` と `ThreePane.items` に入れる。
enum SidebarItem: Hashable, Identifiable {
    case all
    case kind(ItemKind)
    /// 管理者だけに出す。
    case admin(AdminPane)

    var id: String {
        switch self {
        case .all: return "all"
        case .kind(let k): return "kind.\(k.rawValue)"
        case .admin(let p): return "admin.\(p.rawValue)"
        }
    }

    var title: String {
        switch self {
        case .all: return "すべて"
        case .kind(let k): return k.title
        case .admin(let p): return p.title
        }
    }

    var symbol: String {
        switch self {
        case .all: return "tray.full"
        case .kind(let k): return k.symbol
        case .admin(let p): return p.symbol
        }
    }

    var isAdmin: Bool { if case .admin = self { return true } else { return false } }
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
    /// 左のペインの並び。管理の区分は管理者にだけ出す。
    static func sidebar(isAdmin: Bool) -> [SidebarSection] {
        var sections = [
            SidebarSection(id: "items", title: "アイテム", items: [.all] + ItemKind.allCases.map(SidebarItem.kind)),
        ]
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
        case .admin: return []
        }
    }

    /// 一覧に掛ける種類の絞り込み(無ければ nil)。
    static func kindFilter(for selection: SidebarItem) -> ItemKind? {
        if case .kind(let kind) = selection { return kind }
        return nil
    }

    /// 右のペイン。中央で選んだアイテムが、いまの絞り込みに残っていればそれを出す。
    static func detail(sidebar: SidebarItem, selectedItemId: String?, visible: [ItemSummary]) -> DetailPane {
        if sidebar.isAdmin { return .none }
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
}
