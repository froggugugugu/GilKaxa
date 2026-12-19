import GkxApp
import XCTest
@testable import GilKaxa

/// T135(FR-028 #3): サーバーのセルフチェックを、本物の組み立て(LoopbackServer)と Kotlin の橋渡しに通す。
/// 判定(異常の項目・結果の有無)は Kotlin の `ServerHealth` が行い、Swift は値を写すだけであることを確かめる。
@MainActor
final class AdminServerHealthBridgeTests: XCTestCase {
    private var dirs: [URL] = []

    private func tempDir() -> String {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("gkx-health-\(UUID().uuidString)", isDirectory: true)
        dirs.append(url)
        return url.path
    }

    override func tearDown() {
        for d in dirs { try? FileManager.default.removeItem(at: d) }
        dirs = []
        super.tearDown()
    }

    private func onboardAdmin(_ runtime: AppRuntime, server: LoopbackServer) async throws {
        let setup = try XCTUnwrap((runtime.currentState as? AppStateNotEnrolled)?.setup)
        let backend = LiveOnboardingBackend(setup: setup)
        let scan = await backend.scanInvite(server.issueInvite(role: "admin"))
        XCTAssertNil(scan)
        let submit = await backend.submitPassword(displayName: "母", deviceName: "母の iPhone", masterPassword: "pw for health 1234")
        XCTAssertNil(submit)
        guard case .savingKit(let progress) = backend.step else { throw XCTSkip("キットの段に進んでいない") }
        backend.markKitSaved(.other)
        backend.confirmKit(secretKey: progress.kit.secretKey, recoveryCode: progress.kit.recoveryCode)
        _ = await backend.finish()
    }

    func testServerHealthThroughTheKotlinBridge() async throws {
        let server = LoopbackServer(serverId: LoopbackServer.companion.DEFAULT_SERVER_ID)
        let rt = try AppFactory(dataDirectory: tempDir(), loopback: server).launch()
        defer { rt.close() }
        try await onboardAdmin(rt, server: server)
        let gateway = try XCTUnwrap(KotlinAdminGateway.make(from: rt.currentState))

        // 結果の無いサーバー: nil(画面は何も出さない)
        guard case .success(let none) = await gateway.serverHealth() else { return XCTFail("読めない") }
        XCTAssertNil(none)

        // まだ 1 回も確かめていない(null): nil
        server.selfCheckJson = "null"
        guard case .success(let pending) = await gateway.serverHealth() else { return XCTFail("読めない") }
        XCTAssertNil(pending)

        // すべて正常: 時刻だけ
        server.selfCheckJson = #"{"checked_at":1800000000,"ok":true,"items":[{"id":"disk","ok":true,"code":"ok","message":"空きは十分です。"}]}"#
        guard case .success(let ok) = await gateway.serverHealth() else { return XCTFail("読めない") }
        XCTAssertEqual(ok, ServerHealthInfo(checkedAt: Date(timeIntervalSince1970: 1_800_000_000), problems: []))

        // 異常(既知の項目と未知の項目): 項目の名前・状態・直し方がそのまま届く
        server.selfCheckJson = #"""
        {"checked_at":1800000600,"ok":false,"items":[
          {"id":"disk","ok":true,"code":"ok","message":"空きは十分です。"},
          {"id":"tailscale","ok":false,"code":"tailscale_no_address","message":"つながっていません。","fix":"手順書を見てください。"},
          {"id":"memory","ok":false,"code":"memory_low","message":"メモリが足りません。"}]}
        """#
        guard case .success(let bad) = await gateway.serverHealth() else { return XCTFail("読めない") }
        XCTAssertEqual(bad?.checkedAt, Date(timeIntervalSince1970: 1_800_000_600))
        XCTAssertEqual(bad?.problems, [
            ServerHealthProblemInfo(id: "tailscale", title: "Tailscale の接続", code: "tailscale_no_address", message: "つながっていません。", fix: "手順書を見てください。"),
            ServerHealthProblemInfo(id: "memory", title: "memory", code: "memory_low", message: "メモリが足りません。", fix: nil),
        ])

        // ViewModel まで通す
        let vm = AdminViewModel(gateway: gateway)
        await vm.reload()
        XCTAssertEqual(vm.loadState, .loaded)
        XCTAssertEqual(vm.health?.problems.count, 2)

        // 管理画面の読み込みで、一覧の「管理」の入口の印(Kotlin の見張り)もそろう
        let monitor = try XCTUnwrap((rt.currentState as? AppStateUnlocked)?.vault.admin?.health)
        let alert = AdminAlertModel(source: KotlinServerHealthSource(monitor: monitor))
        XCTAssertEqual(alert.entryLabel, "管理(サーバーの異常 2 件)")
        server.selfCheckJson = #"{"checked_at":1800001200,"ok":true,"items":[]}"#
        _ = await gateway.serverHealth()
        await Task.yield()
        XCTAssertEqual(monitor.current.problemCount, 0)

        // ロックで消える
        server.selfCheckJson = #"{"checked_at":1800001800,"ok":false,"items":[{"id":"disk","ok":false,"code":"disk_low","message":"空きが少なくなっています。"}]}"#
        _ = await gateway.serverHealth()
        XCTAssertEqual(monitor.current.problemCount, 1)
        (rt.currentState as? AppStateUnlocked)?.vault.lock()
        XCTAssertEqual(monitor.current.problemCount, 0)
    }
}
