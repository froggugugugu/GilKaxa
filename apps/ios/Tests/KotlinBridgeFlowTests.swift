import GkxApp
import XCTest
@testable import GilKaxa

/// 本物の `AppFactory` / `UnlockedVault` を、プロセス内の模擬サーバー(`LoopbackServer`。DEBUG・テスト専用)で動かす結合テスト。
/// 導入 → 解錠 → ログインの作成 → 一覧と検索 → 詳細 → 編集 → 履歴 → 削除。
@MainActor
final class KotlinBridgeFlowTests: XCTestCase {
    private var dirs: [URL] = []
    private let password = "correct horse battery staple"

    private func tempDir() -> String {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("gkx-flow-\(UUID().uuidString)", isDirectory: true)
        dirs.append(url)
        return url.path
    }

    override func tearDown() {
        for d in dirs { try? FileManager.default.removeItem(at: d) }
        dirs = []
        super.tearDown()
    }

    /// 導入(招待 QR → パスワード → キット保存 → 完了)。完了後の解錠中の束と SK を返す。
    private func onboard(_ runtime: AppRuntime, invite: String) async throws -> (UnlockedVault, String) {
        let setup = try XCTUnwrap((runtime.currentState as? AppStateNotEnrolled)?.setup)
        let backend = LiveOnboardingBackend(setup: setup)
        let scan = await backend.scanInvite(invite)
        XCTAssertNil(scan)
        let submit = await backend.submitPassword(displayName: "母", deviceName: "iPhone", masterPassword: password)
        XCTAssertNil(submit)
        guard case .savingKit(let progress) = backend.step else { throw XCTSkip("キットの保存の段に進んでいない: \(backend.step)") }
        backend.markKitSaved(.printed)
        backend.confirmKit(secretKey: progress.kit.secretKey, recoveryCode: progress.kit.recoveryCode)
        _ = await backend.finish()
        let vault = try XCTUnwrap((runtime.currentState as? AppStateUnlocked)?.vault)
        return (vault, progress.kit.secretKey)
    }

    func testOnboardUnlockCreateSearchDetailEditHistoryDelete() async throws {
        let server = LoopbackServer(serverId: LoopbackServer.companion.DEFAULT_SERVER_ID)
        let factory = AppFactory(dataDirectory: tempDir(), loopback: server)
        factory.autoLockAfterMillis = 120_000
        let runtime = try factory.launch()
        defer { runtime.close() }

        // 1) 導入(管理者)→ 初回の同期で個人保管庫が届く
        let (first, secretKey) = try await onboard(runtime, invite: server.issueInvite(role: "admin"))
        _ = try await first.syncNow()
        if case .idle = SyncState(kotlin: first.currentSyncStatus) {} else { XCTFail("同期済みのはず: \(SyncState(kotlin: first.currentSyncStatus))") }
        XCTAssertNotNil(first.personalVaultIdOrNull())

        // 2) ロック → パスワードと SK で解錠。設定した自動ロックの時間が渡っている
        first.lock()
        let gate = try XCTUnwrap((runtime.currentState as? AppStateLocked)?.gate)
        let unlocked = try await gate.unlockWithPassword(secretKey: secretKey, masterPassword: password, enableBiometrics: false)
        let vault = try XCTUnwrap((unlocked as? AppResultOk<AnyObject>)?.value as? UnlockedVault)
        XCTAssertEqual(vault.session.autoLockAfterMillis, 120_000)
        XCTAssertTrue(vault.isAdmin)

        let gateway = KotlinItemsGateway(vault: vault)

        // 検証は Kotlin が返す(書かない)
        XCTAssertThrowsError(try gateway.create(.login(name: " ", username: "u", password: "p"))) { e in
            guard case ItemsGatewayError.invalid(let errors) = e else { return XCTFail("\(e)") }
            XCTAssertEqual(errors.map(\.field), [.name])
        }

        // 3) ログインの作成(+ セキュアメモ)
        let id = try gateway.create(.login(name: "銀行", username: "hanako", password: "s3cret", url: "https://bank.example"))
        _ = try gateway.create(.secureNote(name: "Wi-Fi", body: "ルーターの裏"))

        // 4) 一覧と検索(タイトル・ユーザー名・URL)
        let list = ItemListViewModel(gateway: gateway)
        list.reload()
        XCTAssertEqual(list.items.map(\.name), ["Wi-Fi", "銀行"])
        list.query = "hanako"; XCTAssertEqual(list.filtered.map(\.itemId), [id])
        list.query = "BANK.example"; XCTAssertEqual(list.filtered.map(\.itemId), [id])
        list.query = "s3cret"; XCTAssertTrue(list.filtered.isEmpty, "パスワードは検索の対象にしない")

        // 5) 詳細で内容が読める(秘密は Kotlin の伏せ字)
        let detail = ItemDetailViewModel(itemId: id, gateway: gateway, copier: SpyCopier())
        detail.reload()
        XCTAssertEqual(detail.detail?.draft, .login(name: "銀行", username: "hanako", password: "s3cret", url: "https://bank.example"))
        XCTAssertNil(detail.detail?.summary.issue)
        XCTAssertEqual(detail.fields.map(\.field), [.username, .password, .url])
        XCTAssertEqual(detail.fields.first { $0.field == .password }?.displayText, ItemDisplayFormatter.mask)
        detail.toggleReveal()
        XCTAssertEqual(detail.fields.first { $0.field == .password }?.displayText, "s3cret")

        // 6) 編集
        let edit = ItemEditViewModel(itemId: id, gateway: gateway)
        edit.load()
        XCTAssertNil(edit.failure)
        edit.draft.password = "changed"
        XCTAssertTrue(edit.save())
        detail.reload()
        XCTAssertEqual(detail.detail?.draft?.password, "changed")

        // 同期して送る
        _ = try await vault.syncNow()
        XCTAssertEqual(KotlinSyncStatusSource(vault: vault).current, SyncState(kotlin: vault.currentSyncStatus))
        if case .idle = SyncState(kotlin: vault.currentSyncStatus) {} else { XCTFail("同期済みのはず: \(SyncState(kotlin: vault.currentSyncStatus))") }

        // 7) 履歴(新しい版が先頭。内容が読める)
        let history = gateway.history(itemId: id)
        XCTAssertEqual(history.map(\.version), [2, 1])
        XCTAssertEqual(history.map { $0.draft?.password }, ["changed", "s3cret"])
        XCTAssertFalse(history.contains { $0.isPending })

        // 8) 削除
        XCTAssertTrue(detail.delete())
        list.reload()
        XCTAssertEqual(list.items.map(\.name), ["Wi-Fi"])
        XCTAssertThrowsError(try gateway.update(itemId: id, .secureNote(name: "x", body: ""))) { e in
            XCTAssertEqual(e as? ItemsGatewayError, .notFound)
        }
        XCTAssertFalse(gateway.retryRejected(id: 99), "拒否された変更でなければ false(落ちない)")
        XCTAssertThrowsError(try gateway.restorePreRestoreVersion(orphanId: 99)) { e in
            XCTAssertEqual(e as? ItemsGatewayError, .notFound)
        }
        _ = try await vault.syncNow()
        XCTAssertEqual(server.itemWriteCount, 4)

        // ロック後の書き込みは落ちずに locked
        vault.lock()
        XCTAssertThrowsError(try gateway.create(.secureNote(name: "x", body: ""))) { e in
            XCTAssertEqual(e as? ItemsGatewayError, .locked)
        }
        XCTAssertTrue(gateway.list().isEmpty)
    }

    /// メンバーの導入後は、承認されるまで同期状態が承認待ちで、一覧の上部に案内を出す。
    func testMemberShowsAwaitingApprovalInListUntilApproved() async throws {
        let server = LoopbackServer(serverId: LoopbackServer.companion.DEFAULT_SERVER_ID)
        let runtime = try AppFactory(dataDirectory: tempDir(), loopback: server).launch()
        defer { runtime.close() }
        let (vault, _) = try await onboard(runtime, invite: server.issueInvite(role: "member"))
        _ = try await vault.syncNow()
        XCTAssertEqual(SyncState(kotlin: vault.currentSyncStatus), .awaitingApproval)
        XCTAssertNil(vault.admin, "一般メンバーには管理の入口を出さない")

        let source = KotlinSyncStatusSource(vault: vault)
        let list = ItemListViewModel(gateway: KotlinItemsGateway(vault: vault), source: source)
        list.start()
        XCTAssertTrue(list.awaitingApproval)

        server.approveMember(memberId: vault.memberId)
        let changed = expectation(description: "承認後に案内が消える")
        let token = source.watch { s in if case .idle = s { changed.fulfill() } }
        _ = try await vault.syncNow()
        await fulfillment(of: [changed], timeout: 5)
        token.cancel()
        XCTAssertFalse(list.awaitingApproval)
        list.stop()
    }
}
