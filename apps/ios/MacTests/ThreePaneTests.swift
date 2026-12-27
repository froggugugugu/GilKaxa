import XCTest
@testable import GilKaxa

@MainActor
private final class NoCopy: SecretCopying {
    func copy(_ value: String, isSecret: Bool) {}
}

/// Mac の 3 ペインの決まり(T208)。値はすべて合成。
@MainActor
final class ThreePaneTests: XCTestCase {
    private var gateway: InMemoryItemsGateway!
    private var loginId = ""
    private var noteId = ""
    private var cardId = ""

    override func setUp() {
        super.setUp()
        gateway = InMemoryItemsGateway(memberId: "me")
        loginId = gateway.seed(.login(name: "Example", username: "taro", password: "demo-password", url: "https://example.com"))
        noteId = gateway.seed(.secureNote(name: "Wi-Fi", body: "合成のメモ"))
        cardId = gateway.seed(.creditCard(name: "カード", number: "4111111111111111"))
    }

    // MARK: 左の選択で中央が絞られ、中央の選択が右に出る

    func testSidebarSelectionNarrowsTheList() {
        let all = gateway.list()
        XCTAssertEqual(Set(ThreePane.items(all, for: .all).map(\.itemId)), [loginId, noteId, cardId])
        XCTAssertEqual(ThreePane.items(all, for: .kind(.login)).map(\.itemId), [loginId])
        XCTAssertEqual(ThreePane.items(all, for: .kind(.secureNote)).map(\.itemId), [noteId])
        XCTAssertEqual(ThreePane.items(all, for: .kind(.creditCard)).map(\.itemId), [cardId])
        XCTAssertTrue(ThreePane.items(all, for: .kind(.passkey)).isEmpty)
        XCTAssertTrue(ThreePane.items(all, for: .admin(.family)).isEmpty)
    }

    /// 一覧の画面が実際に使う絞り込み(検索と種類を重ねる)。
    func testListViewModelAppliesTheKindFilterOnTopOfTheSearch() {
        let model = ItemListViewModel(gateway: gateway)
        model.reload()
        XCTAssertEqual(model.filtered(kind: nil).count, 3)
        XCTAssertEqual(model.filtered(kind: ThreePane.kindFilter(for: .kind(.login))).map(\.itemId), [loginId])
        XCTAssertNil(ThreePane.kindFilter(for: .all))
        model.query = "wi"
        XCTAssertEqual(model.filtered(kind: nil).map(\.itemId), [noteId])
        XCTAssertTrue(model.filtered(kind: .login).isEmpty, "検索に合っても、種類が違えば出さない")
    }

    func testSelectedItemAppearsInTheDetailPane() {
        let all = gateway.list()
        XCTAssertEqual(ThreePane.detail(sidebar: .all, selectedItemId: nil, visible: all), .placeholder)
        XCTAssertEqual(ThreePane.detail(sidebar: .all, selectedItemId: noteId, visible: all), .item(id: noteId))
        let logins = ThreePane.items(all, for: .kind(.login))
        XCTAssertEqual(ThreePane.detail(sidebar: .kind(.login), selectedItemId: loginId, visible: logins), .item(id: loginId))
        XCTAssertEqual(ThreePane.detail(sidebar: .kind(.login), selectedItemId: noteId, visible: logins), .placeholder, "絞り込みから外れたアイテムは右に出さない")
        XCTAssertEqual(ThreePane.detail(sidebar: .admin(.server), selectedItemId: loginId, visible: []), .none)
    }

    func testChangingTheSidebarKeepsTheSelectionOnlyIfStillListed() {
        let all = gateway.list()
        XCTAssertEqual(ThreePane.selectionAfterChangingSidebar(to: .kind(.login), selectedItemId: loginId, all: all), loginId)
        XCTAssertNil(ThreePane.selectionAfterChangingSidebar(to: .kind(.secureNote), selectedItemId: loginId, all: all))
        XCTAssertNil(ThreePane.selectionAfterChangingSidebar(to: .admin(.family), selectedItemId: loginId, all: all))
    }

    /// 右の詳細は、選んだアイテムの中身を読む(一覧と同じ口)。
    func testDetailViewModelLoadsTheSelectedItem() {
        let detail = ItemDetailViewModel(itemId: noteId, gateway: gateway, copier: NoCopy())
        detail.reload()
        XCTAssertEqual(detail.detail?.summary.name, "Wi-Fi")
    }

    // MARK: 管理者でないと「家族と端末」「サーバーの状態」が出ない

    func testAdminEntriesAreShownOnlyToAdmins() {
        let member = ThreePane.sidebar(isAdmin: false).flatMap(\.items)
        XCTAssertFalse(member.contains { $0.isAdmin })
        XCTAssertFalse(member.map(\.title).contains("家族と端末"))
        XCTAssertFalse(member.map(\.title).contains("サーバーの状態"))
        XCTAssertEqual(member, [.all, .kind(.login), .kind(.secureNote), .kind(.creditCard), .kind(.passkey), .trash, .familyRecovery])

        let admin = ThreePane.sidebar(isAdmin: true)
        XCTAssertEqual(admin.map(\.title), ["アイテム", "アカウント", "管理"])
        XCTAssertEqual(admin.last?.items.map(\.title), ["家族と端末", "サーバーの状態"])
    }

    func testAdminSelectionFallsBackWhenNoLongerAdmin() {
        XCTAssertEqual(ThreePane.validSidebar(.admin(.family), isAdmin: false), .all)
        XCTAssertEqual(ThreePane.validSidebar(.admin(.family), isAdmin: true), .admin(.family))
        XCTAssertEqual(ThreePane.validSidebar(.kind(.login), isAdmin: false), .kind(.login))
    }

    // MARK: 保管庫の区分(T123)

    private func sharedVault(_ id: String, _ name: String) -> VaultModel {
        VaultModel(id: id, isPersonal: false, name: name, isOwner: true, canEdit: true, rotationPending: false, ownerChanged: false, previousOwnerId: nil, members: [])
    }

    func testSidebarShowsTheIconChosenForASharedVault() {
        var chosen = sharedVault("s1", "家族")
        chosen.icon = "home"
        chosen.color = "orange"
        XCTAssertEqual(SidebarItem.vault(SidebarVault(chosen)).symbol, "house.fill")
        XCTAssertEqual(SidebarVault(chosen).color, "orange")
        XCTAssertEqual(SidebarItem.vault(SidebarVault(sharedVault("s2", "仕事"))).symbol, Theme.VaultStyle.sharedSymbol, "選んでいなければ共有の印")
        var unknown = sharedVault("s3", "旅")
        unknown.icon = "rocket"
        XCTAssertEqual(SidebarItem.vault(SidebarVault(unknown)).symbol, Theme.VaultStyle.sharedSymbol, "知らない ID は指定なしと同じ")
        XCTAssertEqual(SidebarItem.vault(SidebarVault(InMemoryVaultsGateway.personal)).symbol, Theme.VaultStyle.personalSymbol)
    }

    func testVaultsAreListedInTheSidebarAndFilterTheList() {
        let vaults = [InMemoryVaultsGateway.personal, sharedVault("s1", "家族")]
        let sections = ThreePane.sidebar(isAdmin: true, vaults: vaults)
        XCTAssertEqual(sections.map(\.title), ["アイテム", "保管庫", "アカウント", "管理"])
        XCTAssertEqual(sections[1].items.map(\.title), ["個人", "家族", "保管庫を管理"])
        XCTAssertEqual(ThreePane.sidebar(isAdmin: false).map(\.title), ["アイテム", "アカウント"], "保管庫を読めないうちは区分を出さない")

        let all = gateway.list()
        let personal = SidebarItem.vault(SidebarVault(InMemoryVaultsGateway.personal))
        let family = SidebarItem.vault(SidebarVault(sharedVault("s1", "家族")))
        XCTAssertEqual(ThreePane.items(all, for: personal).count, all.count, "見本のアイテムは個人の保管庫にある")
        XCTAssertTrue(ThreePane.items(all, for: family).isEmpty)
        XCTAssertEqual(ThreePane.vaultFilter(for: family), "s1")
        XCTAssertNil(ThreePane.vaultFilter(for: .all))
        XCTAssertNil(ThreePane.kindFilter(for: family))
        XCTAssertTrue(ThreePane.items(all, for: .manageVaults).isEmpty)
        XCTAssertEqual(ThreePane.detail(sidebar: .manageVaults, selectedItemId: loginId, visible: all), DetailPane.none)
    }

    func testVaultSelectionSurvivesARenameAndFallsBackWhenTheVaultIsGone() {
        let selected = SidebarItem.vault(SidebarVault(sharedVault("s1", "家族")))
        XCTAssertEqual(selected, .vault(SidebarVault(sharedVault("s1", "うち"))), "同じ保管庫かどうかは ID で決める")
        XCTAssertEqual(ThreePane.validSidebar(selected, vaults: [InMemoryVaultsGateway.personal, sharedVault("s1", "うち")]), selected)
        XCTAssertEqual(ThreePane.validSidebar(selected, vaults: [InMemoryVaultsGateway.personal]), .all, "抜けた保管庫の選択は「すべて」へ戻す")
        XCTAssertEqual(ThreePane.validSidebar(.kind(.login), vaults: []), .kind(.login))
    }

    // MARK: 右のペインの閉じ方(削除のあと)

    func testClosingTheRootDetailClearsTheSelection() {
        let router = AppRouter(phase: .unlocked)
        router.rootDetailItemId = loginId
        router.closeDetail()
        XCTAssertNil(router.rootDetailItemId, "根の詳細を閉じたら選択を外す(空の遷移から取り除こうとして落ちない)")

        router.rootDetailItemId = loginId
        router.push(.itemEdit(id: loginId))
        router.closeDetail()
        XCTAssertEqual(router.rootDetailItemId, loginId, "積んだ画面があれば 1 つ戻るだけ")
        XCTAssertTrue(router.path.isEmpty)

        router.push(.itemEdit(id: loginId))
        router.closeAfterDelete()
        XCTAssertNil(router.rootDetailItemId)
        XCTAssertTrue(router.path.isEmpty)
    }

    func testLockClearsTheSelection() {
        let router = AppRouter(phase: .unlocked)
        router.rootDetailItemId = loginId
        router.lock()
        XCTAssertNil(router.rootDetailItemId, "ロックで復号済みの画面を残さない")
    }

    // MARK: タグの木(FR-026)

    func testSidebarShowsTheTagTreeAndFiltersByTag() {
        let tree = [TagNodeModel(path: "お金", name: "お金", depth: 0, count: 2, children: [
            TagNodeModel(path: "お金/銀行", name: "銀行", depth: 1, count: 1),
        ])]
        let sections = ThreePane.sidebar(isAdmin: false, tags: tree)
        XCTAssertEqual(sections.map(\.title), ["アイテム", "タグ", "アカウント"])
        let tags = sections[1].items
        XCTAssertEqual(tags.map(\.title), ["お金", "銀行"])
        XCTAssertEqual(tags.map(ThreePane.indent(of:)), [0, 1])
        XCTAssertEqual(tags.map(ThreePane.badge(of:)), [2, 1])
        XCTAssertEqual(ThreePane.tagFilter(for: tags[1]), "お金/銀行")
        XCTAssertNil(ThreePane.tagFilter(for: .all))
        XCTAssertTrue(tags[1].showsItems)
        XCTAssertEqual(ThreePane.sidebar(isAdmin: false).map(\.title), ["アイテム", "アカウント"], "タグが無ければ区分を出さない")

        XCTAssertEqual(ThreePane.validSidebar(tags[1], tags: tree), tags[1])
        XCTAssertEqual(ThreePane.validSidebar(tags[1], tags: []), .all, "無くなったタグの選択は「すべて」へ戻す")
    }
}
