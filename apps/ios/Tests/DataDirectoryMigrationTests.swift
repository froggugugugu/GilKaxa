import GkxApp
import XCTest
@testable import GilKaxa

/// M1 のデータ(本体のサンドボックス)を、拡張と共有する置き場へ移す(T103。ADR-018)。
@MainActor
final class DataDirectoryMigrationTests: XCTestCase {
    private var root: URL!
    private var old: URL { root.appendingPathComponent("sandbox/GilKaxa", isDirectory: true) }
    private var new: URL { root.appendingPathComponent("group/GilKaxa", isDirectory: true) }
    private var staging: URL { root.appendingPathComponent("group/GilKaxa.incoming", isDirectory: true) }
    private let fm = FileManager.default

    override func setUp() {
        super.setUp()
        root = fm.temporaryDirectory.appendingPathComponent("gkx-migrate-\(UUID().uuidString)", isDirectory: true)
        try? fm.createDirectory(at: root.appendingPathComponent("group"), withIntermediateDirectories: true)
    }

    override func tearDown() {
        try? fm.removeItem(at: root)
        super.tearDown()
    }

    private func write(_ dir: URL, _ files: [String: String]) {
        try? fm.createDirectory(at: dir, withIntermediateDirectories: true)
        for (name, text) in files { fm.createFile(atPath: dir.appendingPathComponent(name).path, contents: Data(text.utf8)) }
    }

    private func read(_ dir: URL) -> [String: String] {
        var out: [String: String] = [:]
        for name in (try? fm.contentsOfDirectory(atPath: dir.path)) ?? [] {
            out[name] = String(data: fm.contents(atPath: dir.appendingPathComponent(name).path) ?? Data(), encoding: .utf8)
        }
        return out
    }

    private let m1Files = ["account.json": "{\"a\":1}", "gilkaxa.db": "db-bytes", "gilkaxa.db-wal": "wal", "gilkaxa.db-shm": "shm", "gilkaxa.db.v1.bak": "bak"]

    func testMovesEveryFileAndRemovesTheOldOnes() {
        write(old, m1Files)
        XCTAssertEqual(DataDirectoryMigration.migrate(from: old, to: new), .moved)
        var expected = m1Files
        expected[DataDirectoryMigration.marker] = ""
        XCTAssertEqual(read(new), expected)
        XCTAssertEqual(read(old), [:])
        XCTAssertFalse(fm.fileExists(atPath: staging.path))
        // 2 回目は何もしない
        XCTAssertEqual(DataDirectoryMigration.migrate(from: old, to: new), .nothingToMove)
        XCTAssertEqual(read(new), expected)
    }

    func testFreshInstallHasNothingToMove() {
        XCTAssertEqual(DataDirectoryMigration.migrate(from: old, to: new), .nothingToMove)
        write(old, ["unrelated.txt": "x"]) // 接続情報も DB も無ければデータとみなさない
        XCTAssertEqual(DataDirectoryMigration.migrate(from: old, to: new), .nothingToMove)
        XCTAssertEqual(read(old), ["unrelated.txt": "x"])
    }

    func testEmptyDestinationDirectoryIsReplaced() {
        write(old, m1Files)
        try? fm.createDirectory(at: new, withIntermediateDirectories: true)
        XCTAssertEqual(DataDirectoryMigration.migrate(from: old, to: new), .moved)
        XCTAssertEqual(read(new)["gilkaxa.db"], "db-bytes")
    }

    /// 複製の途中で落ちた(作りかけが残った): 旧い場所から、やり直して終える。
    func testInterruptedCopyIsRedone() {
        write(old, m1Files)
        write(staging, ["gilkaxa.db": "half"])
        XCTAssertEqual(DataDirectoryMigration.migrate(from: old, to: new), .moved)
        XCTAssertEqual(read(new)["gilkaxa.db"], "db-bytes")
        XCTAssertFalse(fm.fileExists(atPath: staging.path))
        XCTAssertEqual(read(old), [:])
    }

    /// 置き換えの後、旧い場所を消す前に落ちた: 新しい場所はそのまま、旧い場所の残りだけを消す。
    func testInterruptedCleanupOnlyRemovesLeftovers() {
        write(old, m1Files)
        var moved = m1Files
        moved["gilkaxa.db"] = "db-bytes-after-more-use"
        moved[DataDirectoryMigration.marker] = ""
        write(new, moved)
        XCTAssertEqual(DataDirectoryMigration.migrate(from: old, to: new), .cleanedLeftovers)
        XCTAssertEqual(read(new), moved, "新しい場所を旧いデータで上書きしない")
        XCTAssertEqual(read(old), [:])
    }

    /// 新旧の両方にデータがあり、移行の印が無い: どちらも触らない(どちらが正かを決めつけない)。
    func testBothPresentWithoutMarkerTouchesNothing() {
        write(old, m1Files)
        write(new, ["account.json": "{\"b\":2}"])
        XCTAssertEqual(DataDirectoryMigration.migrate(from: old, to: new), .bothPresent)
        XCTAssertEqual(read(old), m1Files)
        XCTAssertEqual(read(new), ["account.json": "{\"b\":2}"])
    }

    /// 複製できない(行き先の親が無く、作れない)ときは失敗を返し、旧い場所を残す。呼び出し側は旧い場所を使い続ける。
    func testFailureKeepsTheOldDirectoryInUse() {
        write(old, m1Files)
        let blocker = root.appendingPathComponent("blocked")
        fm.createFile(atPath: blocker.path, contents: Data()) // ファイルなので、その下にディレクトリは作れない
        let unreachable = blocker.appendingPathComponent("group/GilKaxa", isDirectory: true)
        guard case .failed = DataDirectoryMigration.migrate(from: old, to: unreachable) else { return XCTFail("失敗するはず") }
        XCTAssertEqual(read(old), m1Files)
        XCTAssertEqual(AppContainer.dataDirectory(legacy: old, shared: unreachable), old.path)
        // App Group が使えないときも旧い場所
        XCTAssertEqual(AppContainer.dataDirectory(legacy: old, shared: nil), old.path)
        XCTAssertEqual(read(old), m1Files)
    }

    func testDataDirectoryPrefersTheSharedContainer() {
        write(old, m1Files)
        XCTAssertEqual(AppContainer.dataDirectory(legacy: old, shared: new), new.path)
        XCTAssertEqual(read(new)["account.json"], "{\"a\":1}")
        XCTAssertEqual(AppContainer.dataDirectory(legacy: old, shared: new), new.path)
    }

    /// 本物の DB と接続情報(導入済みの端末)を移しても、新しい場所で「導入済み・ロック中」として起動できる。
    func testEnrolledDeviceStillLaunchesAfterTheMove() async throws {
        let server = LoopbackServer(serverId: LoopbackServer.companion.DEFAULT_SERVER_ID)
        try fm.createDirectory(at: old, withIntermediateDirectories: true)
        let runtime = try AppFactory(dataDirectory: old.path, loopback: server).launch()
        let setup = try XCTUnwrap((runtime.currentState as? AppStateNotEnrolled)?.setup)
        let backend = LiveOnboardingBackend(setup: setup)
        let scan = await backend.scanInvite(server.issueInvite(role: "admin"))
        XCTAssertNil(scan)
        let submit = await backend.submitPassword(displayName: "母", deviceName: "iPhone", masterPassword: "correct horse battery staple")
        XCTAssertNil(submit)
        guard case .savingKit(let progress) = backend.step else { throw XCTSkip("キットの保存の段に進んでいない") }
        backend.markKitSaved(.printed)
        backend.confirmKit(secretKey: progress.kit.secretKey, recoveryCode: progress.kit.recoveryCode)
        _ = await backend.finish()
        let vault = try XCTUnwrap((runtime.currentState as? AppStateUnlocked)?.vault)
        _ = try await vault.syncNow()
        _ = try KotlinItemsGateway(vault: vault).create(.login(name: "銀行", username: "hanako", password: "pw"))
        runtime.close()

        // DB はバイナリなので、名前と内容(バイト列)で比べる
        let before = try fm.contentsOfDirectory(atPath: old.path).sorted()
        XCTAssertTrue(before.contains("account.json") && before.contains("gilkaxa.db"), "\(before)")
        let dbBefore = try XCTUnwrap(fm.contents(atPath: old.appendingPathComponent("gilkaxa.db").path))
        XCTAssertEqual(DataDirectoryMigration.migrate(from: old, to: new), .moved)
        XCTAssertEqual(try fm.contentsOfDirectory(atPath: new.path).sorted(), ([DataDirectoryMigration.marker] + before).sorted())
        XCTAssertEqual(fm.contents(atPath: new.appendingPathComponent("gilkaxa.db").path), dbBefore)
        XCTAssertEqual(try fm.contentsOfDirectory(atPath: old.path), [])

        let relaunched = try AppFactory(dataDirectory: new.path, loopback: server).launch()
        defer { relaunched.close() }
        // 接続情報と DB を新しい場所で読めている(未導入に戻っていない)。Loopback の端末鍵はメモリだけなので、
        // 作り直した組み立てでは「端末鍵が無い」になる(本番の端末鍵は Keychain にあり、場所の移動の影響を受けない)
        let state = relaunched.currentState
        XCTAssertTrue(state is AppStateDeviceKeyMissing || state is AppStateLocked, "導入済みの端末として起動する: \(state)")
    }

    func testAppHasTheSharedContainerEntitlement() throws {
        #if os(macOS)
        // 署名なしの Mac のビルドにはエンタイトルメントが無く、共有の置き場を使わない(MacHostSafetyTests)
        try XCTSkipUnless(SharedContainer.hasAppGroupEntitlement, "署名した版で確かめる(S-8)")
        #endif
        // シミュレータでも App Group のコンテナが引ける(エンタイトルメントが本体に付いている)
        XCTAssertNotNil(SharedContainer.directory())
        XCTAssertTrue(AppContainer.defaultDataDirectory().hasSuffix("/GilKaxa"))
    }
}
