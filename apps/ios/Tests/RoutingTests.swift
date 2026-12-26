import GkxApp
import XCTest
@testable import GilKaxa

/// `AppRuntime.watchState` → `AppRouter.phase` の写し(T52)。
@MainActor
final class RoutingTests: XCTestCase {
    private var dirs: [URL] = []
    private var deviceIds: [String] = []

    override func tearDown() {
        UserDefaults.standard.removeObject(forKey: "gkxPhase")
        for d in dirs { try? FileManager.default.removeItem(at: d) }
        let vault = KeychainDeviceKeyVault()
        for id in deviceIds { vault.remove(deviceId: id) }
        dirs = []; deviceIds = []
        super.tearDown()
    }

    private func tempDir() -> URL {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("gkx-\(UUID().uuidString)", isDirectory: true)
        try? FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
        dirs.append(url)
        return url
    }

    /// 導入済みの接続情報を書く。[withKey] が false なら端末鍵は作らない(DeviceKeyMissing)。
    private func enrolledDirectory(withKey: Bool) throws -> String {
        if withKey { try TestKeychain.requireUsable() }
        let url = tempDir()
        let deviceId = UUID().uuidString.lowercased()
        if withKey {
            deviceIds.append(deviceId)
            _ = KeychainDeviceKeyVault().createKey(deviceId: deviceId)
        }
        let b64 = Data((0..<32).map { UInt8($0) }).base64EncodedString()
        let json = """
        {"v":1,"member_id":"11111111-1111-4111-8111-111111111111","device_id":"\(deviceId)","role":"member",\
        "server_url":"https://example.invalid","fingerprint":"\(String(repeating: "ab", count: 32))",\
        "server_id":"\(UUID().uuidString.lowercased())","admin_sign_pk":"\(b64)","personal_pk":"\(b64)","enrolled_at":1}
        """
        try? json.write(to: url.appendingPathComponent("account.json"), atomically: true, encoding: .utf8)
        return url.path
    }

    func testPhaseMappingForEachState() {
        XCTAssertEqual(AppRouter.phase(for: AppStateDeviceKeyMissing(memberId: "m", deviceId: "d")), .deviceKeyMissing)
        XCTAssertNil(AppRouter.phase(for: AppStateClosed.shared))
    }

    func testNotEnrolledShowsOnboarding() {
        let container = AppContainer(factory: .make(dataDirectory: tempDir().path), router: AppRouter(phase: .locked))
        XCTAssertEqual(container.router.phase, .onboarding)
        container.app?.runtime?.close()
    }

    func testEnrolledShowsLocked() throws {
        let container = AppContainer(factory: .make(dataDirectory: try enrolledDirectory(withKey: true)), router: AppRouter(phase: .onboarding))
        XCTAssertEqual(container.router.phase, .locked)
        container.app?.runtime?.close()
    }

    func testMissingDeviceKeyShowsGuidance() throws {
        let container = AppContainer(factory: .make(dataDirectory: try enrolledDirectory(withKey: false)), router: AppRouter(phase: .onboarding))
        XCTAssertEqual(container.router.phase, .deviceKeyMissing)
        container.app?.runtime?.close()
    }

    func testClosedChangesNothing() throws {
        let container = AppContainer(factory: .make(dataDirectory: try enrolledDirectory(withKey: true)), router: AppRouter(phase: .onboarding))
        let runtime = try XCTUnwrap(container.app?.runtime)
        runtime.close()
        XCTAssertTrue(runtime.currentState is AppStateClosed)
        XCTAssertEqual(container.router.phase, .locked)
    }

    func testLockClearsPathWhenLeavingUnlocked() throws {
        let container = AppContainer(factory: .make(dataDirectory: try enrolledDirectory(withKey: true)), router: AppRouter(phase: .unlocked))
        let router = container.router
        router.phase = .unlocked
        router.push(.admin)
        router.apply(try XCTUnwrap(container.app?.runtime?.currentState)) // Locked
        XCTAssertEqual(router.phase, .locked)
        XCTAssertTrue(router.path.isEmpty)
        container.app?.runtime?.close()
    }

    func testLockSessionWhenNotUnlockedIsNoOp() throws {
        let container = AppContainer(factory: .make(dataDirectory: try enrolledDirectory(withKey: true)), router: AppRouter(phase: .onboarding))
        container.lockSession()
        XCTAssertEqual(container.router.phase, .locked)
        container.app?.runtime?.close()
    }

    func testWatchStateIsLiveOnContainer() throws {
        let container = AppContainer(factory: .make(dataDirectory: try enrolledDirectory(withKey: true)), router: AppRouter(phase: .onboarding))
        container.router.phase = .onboarding // 手で崩しても、次の状態の通知で戻る
        let exp = expectation(description: "最初の値が通知される")
        let runtime = try XCTUnwrap(container.app?.runtime)
        let w = runtime.watchState { _ in exp.fulfill() }
        wait(for: [exp], timeout: 5)
        w.cancel()
        container.app?.runtime?.close()
    }

    #if DEBUG
    func testLaunchArgumentTakesPrecedenceInDebug() {
        UserDefaults.standard.set("unlocked", forKey: "gkxPhase")
        let container = AppContainer(factory: .make(dataDirectory: tempDir().path), router: AppRouter())
        XCTAssertEqual(container.router.phase, .unlocked, "NotEnrolled でも引数を優先する")
        container.app?.runtime?.close()
    }
    #endif
}
