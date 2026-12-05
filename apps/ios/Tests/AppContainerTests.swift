import XCTest
@testable import GilKaxa

@MainActor
final class AppContainerTests: XCTestCase {
    /// ARCH §11.2: Platform → Crypto → Storage → Sync → App の順に組み立てる。
    func testBootOrderFollowsArchitecture() {
        let container = AppContainer(router: AppRouter(phase: .onboarding))
        XCTAssertEqual(container.bootLog, [.platform, .crypto, .storage, .sync, .app])
        if case .failed = container.bootState { XCTFail("起動に失敗した") }
    }

    /// 段が失敗したら、それ以降は組み立てず、失敗した段を保持する。
    func testBootStopsAtFailedStage() {
        struct Boom: Error {}
        var factory = StageFactory.live
        factory.storage = { _, _ in throw Boom() }
        let container = AppContainer(factory: factory, router: AppRouter(phase: .onboarding))
        XCTAssertEqual(container.bootLog, [.platform, .crypto])
        guard case .failed(let stage, _) = container.bootState else { return XCTFail("失敗するはず") }
        XCTAssertEqual(stage, .storage)
        XCTAssertNil(container.app)
    }

    func testLockClearsNavigationPath() {
        let router = AppRouter(phase: .unlocked)
        router.push(.admin)
        router.lock()
        XCTAssertEqual(router.phase, .locked)
        XCTAssertTrue(router.path.isEmpty)
    }
}
