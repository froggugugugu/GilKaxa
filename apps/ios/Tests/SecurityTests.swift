#if canImport(UIKit)
import UIKit
#endif
import XCTest
@testable import GilKaxa

// MARK: - 自動ロック(時計を注入)

@MainActor
private final class SpyLocker: SessionLocker {
    var lockCount = 0
    func lockSession() { lockCount += 1 }
}

@MainActor
final class AutoLockControllerTests: XCTestCase {
    private var defaults: UserDefaults!
    private var now = Date(timeIntervalSince1970: 1_000_000)

    override func setUp() {
        super.setUp()
        defaults = UserDefaults(suiteName: "gkx.test.autolock.\(UUID().uuidString)")
    }

    private func make(_ seconds: TimeInterval?, locker: SpyLocker) -> AutoLockController {
        if let seconds { defaults.set(seconds, forKey: SecuritySettings.autoLockKey) }
        return AutoLockController(locker: locker, settings: SecuritySettings(defaults: defaults), now: { [unowned self] in now })
    }

    func testDefaultIsFiveMinutes() {
        XCTAssertEqual(SecuritySettings(defaults: defaults).autoLockSeconds, 300)
    }

    func testDoesNotLockBeforeTimeout() {
        let spy = SpyLocker()
        let c = make(nil, locker: spy)
        c.didEnterBackground()
        now += 299
        XCTAssertFalse(c.didBecomeActive())
        XCTAssertEqual(spy.lockCount, 0)
    }

    func testLocksAfterTimeout() {
        let spy = SpyLocker()
        let c = make(nil, locker: spy)
        c.didEnterBackground()
        now += 300
        XCTAssertTrue(c.didBecomeActive())
        XCTAssertEqual(spy.lockCount, 1)
    }

    func testUsesConfiguredTime() {
        let spy = SpyLocker()
        let c = make(60, locker: spy)
        c.didEnterBackground()
        now += 61
        XCTAssertTrue(c.didBecomeActive())
    }

    func testZeroLocksImmediatelyOnBackground() {
        let spy = SpyLocker()
        let c = make(0, locker: spy)
        c.didEnterBackground()
        XCTAssertEqual(spy.lockCount, 1)
    }

    func testClockMovedBackwardLocks() {
        let spy = SpyLocker()
        let c = make(nil, locker: spy)
        c.didEnterBackground()
        now -= 3600
        XCTAssertTrue(c.didBecomeActive())
    }

    func testActiveWithoutBackgroundDoesNothing() {
        let spy = SpyLocker()
        let c = make(nil, locker: spy)
        now += 10_000
        XCTAssertFalse(c.didBecomeActive())
        XCTAssertEqual(spy.lockCount, 0)
    }

    func testInvalidSettingFallsBackToDefault() {
        defaults.set(-5.0, forKey: SecuritySettings.autoLockKey)
        XCTAssertEqual(SecuritySettings(defaults: defaults).autoLockSeconds, 300)
        defaults.set(0.0, forKey: SecuritySettings.clipboardKey)
        XCTAssertEqual(SecuritySettings(defaults: defaults).clipboardClearSeconds, 60)
    }
}

// MARK: - クリップボードの自動消去

private final class FakePasteboard: PasteboardProviding {
    var changeCount = 0
    var text: String?
    var expiresAt: Date?
    func setSensitive(_ text: String, expiresAt: Date) {
        self.text = text
        self.expiresAt = expiresAt
        changeCount += 1
    }
    func clear() { text = nil; expiresAt = nil; changeCount += 1 }
    /// 他のアプリ・利用者が別のものをコピーした。
    func externalCopy(_ s: String) { text = s; expiresAt = nil; changeCount += 1 }
}

final class ClipboardGuardTests: XCTestCase {
    private let now = Date(timeIntervalSince1970: 2_000_000)
    private var pending: [(delay: TimeInterval, work: () -> Void)] = []

    private func make(_ board: FakePasteboard, defaults: UserDefaults? = nil) -> ClipboardGuardService {
        pending = []
        let suite = defaults ?? UserDefaults(suiteName: "gkx.test.clip.\(UUID().uuidString)")!
        return ClipboardGuardService(
            pasteboard: board, settings: SecuritySettings(defaults: suite), now: { [now] in now },
            schedule: { [unowned self] d, w in pending.append((d, w)) }
        )
    }

    func testCopySetsExpiryAndClearsAfterDefault60Seconds() {
        let board = FakePasteboard()
        let g = make(board)
        g.copy("p@ssw0rd")
        XCTAssertEqual(board.text, "p@ssw0rd")
        XCTAssertEqual(board.expiresAt, now.addingTimeInterval(60))
        XCTAssertEqual(pending.map(\.delay), [60])
        pending[0].work()
        XCTAssertNil(board.text, "一定時間後に消える")
    }

    func testClearAfterOverrideAndSetting() {
        let board = FakePasteboard()
        let g = make(board)
        g.copy("x", clearAfter: 10)
        XCTAssertEqual(board.expiresAt, now.addingTimeInterval(10))
        let d = UserDefaults(suiteName: "gkx.test.clip.\(UUID().uuidString)")!
        d.set(30.0, forKey: SecuritySettings.clipboardKey)
        let g2 = make(board, defaults: d)
        g2.copy("y")
        XCTAssertEqual(pending.map(\.delay), [30])
    }

    func testDoesNotClearSomethingElseCopiedLater() {
        let board = FakePasteboard()
        let g = make(board)
        g.copy("secret")
        board.externalCopy("別のもの")
        pending[0].work()
        XCTAssertEqual(board.text, "別のもの")
    }

    func testClearNow() {
        let board = FakePasteboard()
        let g = make(board)
        g.copy("secret")
        g.clearNow()
        XCTAssertNil(board.text)
    }

    #if canImport(UIKit)
    /// 実物のペーストボード(名前付き)でも、設定した文字列が読め、タイマーで消える。
    func testSystemPasteboardClearsViaTimer() {
        let board = UIPasteboard.withUniqueName()
        defer { UIPasteboard.remove(withName: board.name) }
        let g = ClipboardGuardService(pasteboard: SystemPasteboard(board), settings: SecuritySettings(defaults: UserDefaults(suiteName: "gkx.test.clip.\(UUID().uuidString)")!))
        g.copy("secret", clearAfter: 0.3)
        XCTAssertEqual(board.string, "secret")
        let exp = expectation(description: "消える")
        DispatchQueue.main.asyncAfter(deadline: .now() + 1.0) { exp.fulfill() }
        wait(for: [exp], timeout: 3)
        XCTAssertNil(board.string)
    }
    #endif
}
