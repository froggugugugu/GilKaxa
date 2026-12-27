import GkxApp
import XCTest
@testable import GilKaxa

/// ゴミ箱(FR-025)・衝突(FR-024)・履歴の版に戻す。
@MainActor
final class ItemCareTests: XCTestCase {
    // MARK: ゴミ箱

    func testRemainingDaysText() {
        let now = Date(timeIntervalSince1970: 1_000_000)
        XCTAssertEqual(TrashText.remaining(expiresAt: now.addingTimeInterval(30 * 86_400), now: now), "あと 30 日でゴミ箱から消えます")
        XCTAssertEqual(TrashText.remaining(expiresAt: now.addingTimeInterval(86_400 + 1), now: now), "あと 2 日でゴミ箱から消えます")
        XCTAssertEqual(TrashText.remaining(expiresAt: now.addingTimeInterval(3_600), now: now), "今日中にゴミ箱から消えます")
        XCTAssertEqual(TrashText.remaining(expiresAt: now.addingTimeInterval(-1), now: now), "まもなくゴミ箱から消えます")
    }

    func testRestoreFromTrashRemovesTheRowAndSaysSo() {
        let gateway = InMemoryItemCareGateway(trashed: [
            InMemoryItemCareGateway.trashedItem("a", name: "通販"), InMemoryItemCareGateway.trashedItem("b", canRestore: false),
        ])
        let model = TrashViewModel(gateway: gateway)
        model.reload()
        XCTAssertEqual(model.items.map(\.id), ["a", "b"])
        XCTAssertTrue(model.deletedText(model.items[0]).hasPrefix("あなたが "))

        model.restore(model.items[0])
        XCTAssertEqual(gateway.restored, ["a"])
        XCTAssertEqual(model.restoredName, "通販")
        XCTAssertEqual(model.items.map(\.id), ["b"])
    }

    func testRestoreFailureIsShownAndTheRowStays() {
        let gateway = InMemoryItemCareGateway(trashed: [InMemoryItemCareGateway.trashedItem("a")])
        let model = TrashViewModel(gateway: gateway)
        model.reload()
        gateway.nextError = .readOnly
        model.restore(model.items[0])
        XCTAssertEqual(model.errorMessage, ItemsGatewayError.readOnly.message)
        XCTAssertNil(model.restoredName)
        XCTAssertEqual(model.items.count, 1)
    }

    // MARK: 衝突

    private func conflict() -> ItemConflictModel {
        ItemConflictModel(
            vaultId: "personal", originalItemId: "o",
            original: InMemoryItemCareGateway.side("o", password: "first"),
            copies: [InMemoryItemCareGateway.side("c", password: "second", author: "other-member")]
        )
    }

    func testDifferenceNamesTheFieldsButNotTheSecrets() {
        let c = conflict()
        let model = ConflictsViewModel(gateway: InMemoryItemCareGateway(conflicts: [c]))
        let text = model.differenceText(c, c.copies[0])
        XCTAssertEqual(text, "違う項目: パスワード")
        XCTAssertFalse(text?.contains("second") == true)

        let same = InMemoryItemCareGateway.side("c2", password: "first")
        XCTAssertEqual(model.differenceText(c, same), "内容は同じです。")

        let renamed = InMemoryItemCareGateway.side("c3", name: "銀行(新)", password: "first")
        XCTAssertEqual(model.differenceText(c, renamed), "違う項目: 名前")

        let orphan = ItemConflictModel(vaultId: "personal", originalItemId: "o", original: nil, copies: c.copies)
        XCTAssertEqual(model.differenceText(orphan, c.copies[0]), "元のアイテムは、削除されたか開けません。")
    }

    func testResolvingSendsTheChoiceAndReloads() {
        let gateway = InMemoryItemCareGateway(conflicts: [conflict()])
        let model = ConflictsViewModel(gateway: gateway)
        model.reload()
        XCTAssertTrue(model.updatedText(model.conflicts[0].copies[0]).hasPrefix("メンバー other-me"))
        model.resolve(model.conflicts[0], copy: model.conflicts[0].copies[0], choice: .keepCopy)
        XCTAssertEqual(gateway.resolved.map(\.copyItemId), ["c"])
        XCTAssertEqual(gateway.resolved.first?.choice, .keepCopy)
        XCTAssertTrue(model.conflicts.isEmpty)
    }

    func testResolveFailureKeepsTheConflict() {
        let gateway = InMemoryItemCareGateway(conflicts: [conflict()])
        let model = ConflictsViewModel(gateway: gateway)
        model.reload()
        gateway.nextError = .readOnly
        model.resolve(model.conflicts[0], copy: model.conflicts[0].copies[0], choice: .keepBoth)
        XCTAssertEqual(model.errorMessage, ItemsGatewayError.readOnly.message)
        XCTAssertEqual(model.conflicts.count, 1)
    }

    func testListShowsTheConflictCount() {
        let items = InMemoryItemsGateway(memberId: "me")
        let model = ItemListViewModel(gateway: items, care: InMemoryItemCareGateway(conflicts: [conflict()]))
        model.reload()
        XCTAssertEqual(model.conflictCount, 1)
        model.query = "x"
        XCTAssertFalse(model.showsConflictsEntry, "検索中は入口を隠す")
    }

    // MARK: 履歴の版に戻す(判定は Kotlin)

    func testRestoringAHistoryVersionGoesThroughTheGateway() throws {
        let gateway = InMemoryItemsGateway(memberId: "me")
        let id = gateway.seed(.login(name: "銀行", username: "hanako", password: "v1"), author: "me", updatedAt: Date())
        try gateway.update(itemId: id, .login(name: "銀行", username: "hanako", password: "v2"))
        let model = ItemDetailViewModel(itemId: id, gateway: gateway, copier: NoCopier())
        model.reload()
        model.loadHistory()
        XCTAssertEqual(model.history.map(\.version), [2, 1])
        XCTAssertTrue(model.restore(model.history[1]))
        XCTAssertEqual(model.history.map(\.version), [3, 2, 1])
        XCTAssertEqual(model.detail?.draft?.password, "v1")
        // いまと同じ内容の版は、何も書かない
        XCTAssertTrue(model.restore(model.history[2]))
        XCTAssertEqual(model.history.count, 3)
    }

    // MARK: Kotlin の実体(プロセス内の模擬サーバー)

    private var dirs: [URL] = []

    override func tearDown() {
        for d in dirs { try? FileManager.default.removeItem(at: d) }
        dirs = []
        super.tearDown()
    }

    func testKotlinTrashRestoreAndHistoryRestore() async throws {
        let server = LoopbackServer(serverId: LoopbackServer.companion.DEFAULT_SERVER_ID)
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("gkx-care-\(UUID().uuidString)", isDirectory: true)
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
        let care = KotlinItemCareGateway(vault: vault)
        let id = try items.create(.login(name: "銀行", username: "hanako", password: "v1", url: "https://bank.example"))
        try items.update(itemId: id, .login(name: "銀行", username: "hanako", password: "v2", url: "https://bank.example"))

        // 履歴の版に戻す: 版 1 の内容が版 3 になる。同じ内容へは書かない
        XCTAssertTrue(try items.restoreVersion(itemId: id, version: 1))
        XCTAssertEqual(items.detail(itemId: id)?.draft?.password, "v1")
        XCTAssertEqual(items.history(itemId: id).map(\.version), [3, 2, 1])
        XCTAssertFalse(try items.restoreVersion(itemId: id, version: 1))
        XCTAssertEqual(items.history(itemId: id).count, 3)

        // 削除 → ゴミ箱に出る(30 日後に消える)→ 戻すと一覧に戻る
        XCTAssertTrue(care.trash().isEmpty)
        try items.delete(itemId: id)
        XCTAssertTrue(items.list().isEmpty)
        let trashed = try XCTUnwrap(care.trash().first)
        XCTAssertEqual(trashed.itemId, id)
        XCTAssertEqual(trashed.name, "銀行")
        XCTAssertTrue(trashed.canRestore)
        XCTAssertEqual(trashed.expiresAt.timeIntervalSince(trashed.deletedAt), 30 * 86_400)
        try care.restoreFromTrash(vaultId: trashed.vaultId, itemId: id)
        XCTAssertTrue(care.trash().isEmpty)
        XCTAssertEqual(items.detail(itemId: id)?.draft?.password, "v1")
        XCTAssertThrowsError(try care.restoreFromTrash(vaultId: trashed.vaultId, itemId: id))

        XCTAssertTrue(care.conflicts().isEmpty)
    }
}

@MainActor
private final class NoCopier: SecretCopying {
    func copy(_ value: String, isSecret: Bool) {}
}
