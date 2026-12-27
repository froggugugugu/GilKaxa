import GkxApp
import XCTest
@testable import GilKaxa

/// タグと検索(FR-026)。当たり方・正規形・木は Kotlin が決める。ここは画面の側の受け渡しを確かめる。
@MainActor
final class TagsTests: XCTestCase {
    private func gateway() -> (InMemoryItemsGateway, bank: String, shop: String) {
        let g = InMemoryItemsGateway(memberId: "me")
        let bank = g.seed(.login(name: "銀行", username: "hanako", password: "pw", url: "https://bank.example"))
        let shop = g.seed(.login(name: "通販", username: "taro", password: "pw", url: "https://shop.example"))
        _ = try? g.setTags(itemId: bank, tags: ["お金/銀行"])
        _ = try? g.setTags(itemId: shop, tags: ["お金/買い物", "家"])
        return (g, bank, shop)
    }

    func testTagFilterNarrowsTheListAndClearsWhenTheTagDisappears() throws {
        let (g, bank, shop) = gateway()
        let list = ItemListViewModel(gateway: g)
        list.reload()
        XCTAssertEqual(TagNodeModel.flatten(list.tagTree).map(\.path), ["お金", "お金/買い物", "お金/銀行", "家"])
        XCTAssertEqual(TagNodeModel.flatten(list.tagTree).map(\.depth), [0, 1, 1, 0])
        XCTAssertEqual(list.tagTree.first?.count, 2)

        list.tag = "お金"
        XCTAssertEqual(Set(list.filtered.map(\.itemId)), [bank, shop], "上のタグは、下のタグが付いたものも含む")
        list.tag = "お金/銀行"
        XCTAssertEqual(list.filtered.map(\.itemId), [bank])
        list.query = "通販"
        XCTAssertTrue(list.filtered.isEmpty, "検索はタグの絞り込みに重ねる")
        list.query = ""

        XCTAssertTrue(try g.setTags(itemId: bank, tags: []))
        list.reload()
        XCTAssertNil(list.tag, "選んでいたタグが無くなったら、絞り込みを外す")
        XCTAssertEqual(list.filtered.count, 2)
    }

    func testSearchAlsoMatchesTags() {
        let (g, _, shop) = gateway()
        let list = ItemListViewModel(gateway: g)
        list.reload()
        list.query = "買い物"
        XCTAssertEqual(list.filtered.map(\.itemId), [shop])
    }

    func testTagEditAddsRemovesSuggestsAndSaves() {
        let (g, bank, _) = gateway()
        let model = TagEditViewModel(itemId: bank, gateway: g)
        XCTAssertEqual(model.tags, ["お金/銀行"])
        XCTAssertFalse(model.hasChanges)
        XCTAssertEqual(model.suggestions, ["お金/買い物", "家"], "候補は、使っているタグのうちまだ付けていないもの")

        model.input = "買"
        XCTAssertEqual(model.suggestions, ["お金/買い物"])
        model.add("お金/買い物")
        model.remove("お金/銀行")
        model.input = " 仕事 "
        XCTAssertTrue(model.hasChanges)
        XCTAssertTrue(model.save(), "入力欄に残った文字もタグとして足す")
        XCTAssertEqual(g.tags(itemId: bank), ["お金/買い物", "仕事"])
    }

    func testTagEditShowsWhyATagCannotBeSaved() {
        let (g, bank, _) = gateway()
        let model = TagEditViewModel(itemId: bank, gateway: g)
        model.add("/")
        XCTAssertFalse(model.save())
        XCTAssertNotNil(model.errorMessage)
        XCTAssertEqual(g.tags(itemId: bank), ["お金/銀行"])
    }

    // MARK: Kotlin の実体(プロセス内の模擬サーバー)

    private var dirs: [URL] = []

    override func tearDown() {
        for d in dirs { try? FileManager.default.removeItem(at: d) }
        dirs = []
        super.tearDown()
    }

    func testKotlinTagsAreNormalizedSearchedAndListedAsATree() async throws {
        let server = LoopbackServer(serverId: LoopbackServer.companion.DEFAULT_SERVER_ID)
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("gkx-tags-\(UUID().uuidString)", isDirectory: true)
        dirs.append(dir)
        let runtime = try AppFactory(dataDirectory: dir.path, loopback: server).launch()
        let setup = try XCTUnwrap((runtime.currentState as? AppStateNotEnrolled)?.setup)
        let backend = LiveOnboardingBackend(setup: setup)
        _ = await backend.scanInvite(server.issueInvite(role: "admin"))
        _ = await backend.submitPassword(displayName: "母", deviceName: "母の iPhone", masterPassword: "correct horse battery staple")
        guard case .savingKit(let progress) = backend.step else { throw XCTSkip("キットの保存の段に進んでいない") }
        backend.markKitSaved(.printed)
        backend.confirmKit(secretKey: progress.kit.secretKey, recoveryCode: progress.kit.recoveryCode)
        _ = await backend.finish()
        let vault = try XCTUnwrap((runtime.currentState as? AppStateUnlocked)?.vault)
        _ = try await vault.syncNow()

        let items = KotlinItemsGateway(vault: vault)
        let bank = try items.create(.login(name: "銀行", username: "hanako", password: "s3cret-pw", url: "https://bank.example"))
        let shop = try items.create(.login(name: "通販", username: "taro", password: "pw", url: "https://shop.example"))

        // 正規形にそろえるのは Kotlin(前後の空白・重複)。同じなら書かない
        XCTAssertTrue(try items.setTags(itemId: bank, tags: [" お金/銀行 ", "お金/銀行"]))
        XCTAssertEqual(items.tags(itemId: bank), ["お金/銀行"])
        XCTAssertFalse(try items.setTags(itemId: bank, tags: ["お金/銀行"]))
        XCTAssertTrue(try items.setTags(itemId: shop, tags: ["お金/買い物"]))
        // タグを付けても、ほかの項目は変わらない
        XCTAssertEqual(items.detail(itemId: bank)?.draft?.password, "s3cret-pw")
        // ふつうの編集で、タグは消えない
        try items.update(itemId: bank, .login(name: "銀行", username: "hanako", password: "changed", url: "https://bank.example"))
        XCTAssertEqual(items.tags(itemId: bank), ["お金/銀行"])

        let list = ItemListViewModel(gateway: items)
        list.reload()
        XCTAssertEqual(list.tagTree.map(\.path), ["お金"])
        XCTAssertEqual(list.tagTree.first?.count, 2)
        XCTAssertEqual(list.tagTree.first?.children.map(\.path).sorted(), ["お金/買い物", "お金/銀行"].sorted())
        XCTAssertEqual(items.allTags().sorted(), ["お金/買い物", "お金/銀行"].sorted())

        list.tag = "お金/銀行"
        XCTAssertEqual(list.filtered.map(\.itemId), [bank])
        list.tag = nil
        list.query = "買い物"
        XCTAssertEqual(list.filtered.map(\.itemId), [shop], "タグも検索の対象")
        list.query = "changed"
        XCTAssertTrue(list.filtered.isEmpty, "パスワードは検索の対象にしない")
        list.query = "ＢＡＮＫ"
        XCTAssertEqual(list.filtered.map(\.itemId), [bank], "全角英数を区別しない")
    }
}
