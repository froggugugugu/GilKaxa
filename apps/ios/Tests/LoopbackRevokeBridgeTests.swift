import GkxApp
import XCTest
@testable import GilKaxa

/// T55: XCUITest の「管理者による端末の無効化」と同じ手順を、画面なしで本物の組み立て(LoopbackServer)に通す。
/// 2 台目(メンバー)を同じ模擬サーバーに導入 → 管理者が無効化 → 2 台目の同期が止まる。
@MainActor
final class LoopbackRevokeBridgeTests: XCTestCase {
    private var dirs: [URL] = []

    private func tempDir() -> String {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("gkx-revoke-\(UUID().uuidString)", isDirectory: true)
        dirs.append(url)
        return url.path
    }

    override func tearDown() {
        for d in dirs { try? FileManager.default.removeItem(at: d) }
        dirs = []
        super.tearDown()
    }

    private func onboard(_ runtime: AppRuntime, invite: String, name: String) async throws -> UnlockedVault {
        let setup = try XCTUnwrap((runtime.currentState as? AppStateNotEnrolled)?.setup)
        let backend = LiveOnboardingBackend(setup: setup)
        let scan = await backend.scanInvite(invite)
        XCTAssertNil(scan)
        let submit = await backend.submitPassword(displayName: name, deviceName: "\(name)の iPhone", masterPassword: "pw for \(name) 1234")
        XCTAssertNil(submit)
        guard case .savingKit(let progress) = backend.step else { throw XCTSkip("キットの段に進んでいない") }
        backend.markKitSaved(.other)
        backend.confirmKit(secretKey: progress.kit.secretKey, recoveryCode: progress.kit.recoveryCode)
        _ = await backend.finish()
        return try XCTUnwrap((runtime.currentState as? AppStateUnlocked)?.vault)
    }

    func testRevokedSecondDeviceStopsSyncing() async throws {
        let server = LoopbackServer(serverId: LoopbackServer.companion.DEFAULT_SERVER_ID)
        let adminRt = try AppFactory(dataDirectory: tempDir(), loopback: server).launch()
        defer { adminRt.close() }
        let admin = try await onboard(adminRt, invite: server.issueInvite(role: "admin"), name: "母")
        let memberRt = try AppFactory(dataDirectory: tempDir(), loopback: server).launch()
        defer { memberRt.close() }
        let member = try await onboard(memberRt, invite: server.issueInvite(role: "member"), name: "子")

        let gateway = try XCTUnwrap(KotlinAdminGateway.make(from: adminRt.currentState))
        guard case .success(let pending) = await gateway.pendingMembers(), let p = pending.first else { return XCTFail("承認待ちが無い") }
        guard case .success = await gateway.approve(memberId: p.id, confirmedFingerprint: p.fingerprintWords.joined(separator: " ")) else {
            return XCTFail("承認できない")
        }
        guard case .success(let g) = await gateway.revoke(deviceId: member.deviceId) else { return XCTFail("無効化できない") }
        XCTAssertTrue(g.passwordChangePrompt.contains("子さん"))

        _ = try await member.syncNow()
        let state = SyncState(kotlin: member.currentSyncStatus)
        XCTAssertEqual(state, .authFailed(code: "device_revoked"), "無効化された端末は同期が止まる(今: \(state))")
        _ = admin
    }
}
