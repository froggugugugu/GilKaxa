import GkxApp
import LocalAuthentication
import XCTest
@testable import GilKaxa

/// 拡張からアプリまでの結合(T215。`make mac-bridge-test`)。
/// 拡張の `service_worker.js`(node)→ 実物の中継ヘルパー → このテストのホストの受け口(モックの生体、合成のデータ、本物の共通部の照合)。
/// node が無いときは Skip(`make mac-bridge-test` では失敗にする)。
@MainActor
final class ChromeBridgeIntegrationTests: XCTestCase {
    private final class PassingAuthenticator: BiometricAuthenticating {
        func canEvaluate() -> Bool { true }
        func domainState() -> Data? { Data([1]) }
        func authenticate(reason: String, context: LAContext) async -> BiometricAuthResult { .success }
    }

    private final class MemoryStore: BiometricSecretStore {
        var items: [String: Data] = [:]
        func exists(account: String) -> Bool { items[account] != nil }
        func write(_ data: Data, account: String) -> Bool { items[account] = data; return true }
        func read(account: String, context: LAContext) -> BiometricSecretRead { items[account].map { .data($0) } ?? .invalidated }
        func delete(account: String) { items[account] = nil }
    }

    /// 承認の役: 出た候補が 1 件だけなら、それを選ぶ(利用者が行を押すのと同じ)。
    private final class Approver: BridgePanelPresenting {
        var offered: [[String]] = []
        func show(_ model: BridgeApprovalModel) {
            Task { @MainActor in
                for _ in 0..<400 where model.state == .unlocking { try? await Task.sleep(nanoseconds: 5_000_000) }
                guard model.state == .choose else { return }
                self.offered.append(model.candidates.map(\.name))
                if model.candidates.count == 1 { model.select(model.candidates[0]) } else { model.cancel() }
            }
        }
        func close() {}
    }

    private let extensionId = "abcdefghijklmnopabcdefghijklmnop"
    private let bankPassword = "synthetic-bank-password-7Q"
    private let shopPassword = "synthetic-shop-password-9Z"
    private var dataDirectory: URL!
    private var socketDirectory: URL!

    override func setUp() async throws {
        dataDirectory = FileManager.default.temporaryDirectory.appendingPathComponent("gkx-bridge-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: dataDirectory, withIntermediateDirectories: true)
        socketDirectory = URL(fileURLWithPath: "/tmp/gkx-bi-\(UUID().uuidString.prefix(8))", isDirectory: true)
        try FileManager.default.createDirectory(at: socketDirectory, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
    }

    override func tearDown() async throws {
        try? FileManager.default.removeItem(at: dataDirectory)
        try? FileManager.default.removeItem(at: socketDirectory)
    }

    func testExtensionThroughTheRealHelperGetsOnlyTheApprovedLoginForItsOrigin() async throws {
        let environment = ProcessInfo.processInfo.environment
        let required = environment["GKX_BRIDGE_REQUIRED"] == "1"
        let node = [environment["GKX_NODE"], "/opt/homebrew/bin/node", "/usr/local/bin/node", "/usr/bin/node"]
            .compactMap { $0 }.first { FileManager.default.isExecutableFile(atPath: $0) }
        if node == nil, required { return XCTFail("node が見つからない(make mac-bridge-test には node が要る)") }
        let nodePath = try XCTUnwrap(node.map { Optional($0) } ?? { throw XCTSkip("node が無い") }())

        // 合成のデータ: プロセス内の模擬サーバーで導入し、ログインを 2 件入れ、生体の口(メモリ)に鍵を預ける
        let auth = PassingAuthenticator(), store = MemoryStore()
        let defaults = try XCTUnwrap(UserDefaults(suiteName: "gkx.test.bridge.\(UUID().uuidString)"))
        let bio = FaceIDBiometricUnlock(authenticator: auth, store: store, defaults: defaults)
        let server = LoopbackServer(serverId: LoopbackServer.companion.DEFAULT_SERVER_ID)
        let password = "correct horse battery staple"
        let runtime = try AppFactory(dataDirectory: dataDirectory.path, loopback: server, biometrics: bio).launch()
        let setup = try XCTUnwrap((runtime.currentState as? AppStateNotEnrolled)?.setup)
        let onboarding = LiveOnboardingBackend(setup: setup)
        let scan = await onboarding.scanInvite(server.issueInvite(role: "admin"))
        XCTAssertNil(scan)
        let submit = await onboarding.submitPassword(displayName: "母", deviceName: "Mac", masterPassword: password)
        XCTAssertNil(submit)
        guard case .savingKit(let progress) = onboarding.step else { throw XCTSkip("キットの保存の段に進んでいない") }
        onboarding.markKitSaved(.printed)
        onboarding.confirmKit(secretKey: progress.kit.secretKey, recoveryCode: progress.kit.recoveryCode)
        _ = await onboarding.finish()
        let first = try XCTUnwrap((runtime.currentState as? AppStateUnlocked)?.vault)
        _ = try await first.syncNow()
        first.lock()
        let gate = try XCTUnwrap((runtime.currentState as? AppStateLocked)?.gate)
        let unlocked = try await gate.unlockWithPassword(secretKey: progress.kit.secretKey, masterPassword: password, enableBiometrics: true)
        let vault = try XCTUnwrap((unlocked as? AppResultOk<AnyObject>)?.value as? UnlockedVault)
        let items = KotlinItemsGateway(vault: vault)
        _ = try items.create(.login(name: "銀行", username: "hanako", password: bankPassword, url: "https://bank.example/login"))
        _ = try items.create(.login(name: "通販", username: "hanako-shop", password: shopPassword, url: "https://shop.example"))
        runtime.close() // 本体は閉じる。受け口は、置き場を読み取り専用で開き直す(本番と同じ口)
        XCTAssertEqual(store.items.count, 1)

        // 受け口: 本番と同じ組み立て(置き場・生体の口・パネルだけを差し替える)
        let approver = Approver()
        let directory = dataDirectory!
        let coordinator = BridgeCoordinator(
            backend: { _ in KotlinAutoFillBackend(directory: { directory }, authenticator: auth, store: store) },
            presenter: approver, cooldown: 0, shortCooldown: 0
        )
        let socket = socketDirectory.appendingPathComponent("host.sock").path
        let listener = BridgeListener(path: socket, isAllowedPeer: { _ in true }) { body, respond in coordinator.receive(body, respond: respond) }
        XCTAssertTrue(listener.start())
        defer { listener.stop() }

        // 拡張(node)を起動する
        let root = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
        let helper = Bundle.main.bundleURL.appendingPathComponent("Contents/Helpers/GilKaxaNativeHost.app/Contents/MacOS/GilKaxaNativeHost")
        let process = Process()
        process.executableURL = URL(fileURLWithPath: nodePath)
        process.arguments = [root.appendingPathComponent("tools/chrome-bridge-test/run.mjs").path]
        process.environment = [
            "GKX_BRIDGE_HELPER": helper.path,
            "GKX_BRIDGE_EXTENSION_ID": extensionId,
            "GKX_BRIDGE_SOCKET": socket,
            "GKX_BRIDGE_EXPECT_USER": "hanako",
            "GKX_BRIDGE_EXPECT_PASSWORD": bankPassword,
            "GKX_BRIDGE_MATCH_ORIGIN": "https://www.bank.example", // 保存した URL のホストの下位ドメイン
            "GKX_BRIDGE_NOMATCH_ORIGIN": "https://nomatch.example",
        ]
        let output = Pipe(), errors = Pipe()
        process.standardOutput = output
        process.standardError = errors
        try process.run()
        let watchdog = DispatchWorkItem { if process.isRunning { process.terminate() } }
        DispatchQueue.global().asyncAfter(deadline: .now() + 90, execute: watchdog)
        let stdout = await Task.detached { output.fileHandleForReading.readDataToEndOfFile() }.value
        let stderr = await Task.detached { errors.fileHandleForReading.readDataToEndOfFile() }.value
        await Task.detached { process.waitUntilExit() }.value
        watchdog.cancel()

        let outText = String(decoding: stdout, as: UTF8.self), errText = String(decoding: stderr, as: UTF8.self)
        XCTAssertEqual(process.terminationStatus, 0, "node の判定: \(outText) \(errText)")
        let results = try XCTUnwrap(JSONSerialization.jsonObject(with: stdout) as? [String: [String: Any]], outText)
        // 合うページ: 承認された 1 件が入る。出た候補は銀行だけ(通販は出ていない)
        XCTAssertTrue(results["match"]?["code"] is NSNull, outText)
        XCTAssertEqual(results["match"]?["filledAsExpected"] as? Bool, true)
        XCTAssertEqual(approver.offered, [["銀行"]], "パネルに出たのは、要求した origin に合う 1 件だけ")
        // 合わないページ: no_match で何も入らない
        XCTAssertEqual(results["noMatch"]?["code"] as? String, "no_match")
        XCTAssertEqual(results["noMatch"]?["untouched"] as? Bool, true)
        // ほかの拡張: ヘルパーが断り、アプリには届かない
        XCTAssertEqual(results["otherExtension"]?["helperExit"] as? Int, 2)
        XCTAssertEqual(results["otherExtension"]?["untouched"] as? Bool, true)
        // ログに値が出ない(node の出力・ヘルパーの標準エラー)
        for secret in [bankPassword, shopPassword, "hanako"] {
            XCTAssertFalse(outText.contains(secret), "node の標準出力に値が出ている")
            XCTAssertFalse(errText.contains(secret), "node の標準エラーに値が出ている")
        }
        XCTAssertEqual(results["match"]?["helperStderrBytes"] as? Int, 0)
        XCTAssertEqual(results["noMatch"]?["helperStderrBytes"] as? Int, 0)

        // 無効化の印(ADR-018 (g)): 本体が残した印がある置き場では、候補の有無を出さずに not_ready(パネルで生体も求めない)
        let account = try JSONSerialization.jsonObject(with: Data(contentsOf: dataDirectory.appendingPathComponent("account.json"))) as? [String: Any]
        let deviceId = try XCTUnwrap(account?["device_id"] as? String)
        try Data(deviceId.utf8).write(to: dataDirectory.appendingPathComponent("device-revoked"))
        let offeredBefore = approver.offered.count
        let requestId = UUID().uuidString.lowercased()
        let request = try JSONSerialization.data(withJSONObject: ["version": 1, "type": "fill", "requestId": requestId, "origin": "https://www.bank.example"])
        var answer: [String: Any]?
        _ = coordinator.receive(request) { answer = (try? JSONSerialization.jsonObject(with: $0)) as? [String: Any] }
        for _ in 0..<400 where answer == nil { try? await Task.sleep(nanoseconds: 5_000_000) }
        XCTAssertEqual(answer?["type"] as? String, "error")
        XCTAssertEqual(answer?["code"] as? String, "not_ready")
        XCTAssertEqual(answer?["requestId"] as? String, requestId)
        XCTAssertEqual(approver.offered.count, offeredBefore, "候補を出していない")
    }
}
