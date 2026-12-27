import AppKit
import XCTest
@testable import GilKaxa

@MainActor
private final class SpyLocker: SessionLocker {
    var lockCount = 0
    func lockSession() { lockCount += 1 }
}

/// Mac のロックのきっかけ(ADR-022 (d))。通知の口と時計を差し替えて確かめる(本物のスリープ・画面のロックは起こさない)。
@MainActor
final class MacLockMonitorTests: XCTestCase {
    private var defaults: UserDefaults!
    private var now = Date(timeIntervalSince1970: 1_000_000)
    private let workspace = NotificationCenter()
    private let distributed = NotificationCenter()
    private let app = NotificationCenter()
    private var foregroundCount = 0
    private var monitors: [MacLockMonitor] = []

    override func setUp() {
        super.setUp()
        defaults = UserDefaults(suiteName: "gkx.test.maclock.\(UUID().uuidString)")
    }

    override func tearDown() {
        monitors.forEach { $0.stop() }
        monitors = []
        super.tearDown()
    }

    private func make(_ seconds: TimeInterval? = nil, locker: SpyLocker) -> MacLockMonitor {
        if let seconds { defaults.set(seconds, forKey: SecuritySettings.autoLockKey) }
        let m = MacLockMonitor(
            locker: locker, settings: SecuritySettings(defaults: defaults), now: { [unowned self] in now },
            workspaceCenter: workspace, distributedCenter: distributed, appCenter: app,
            onForeground: { [unowned self] in foregroundCount += 1 }
        )
        m.start(watchInput: false)
        monitors.append(m)
        return m
    }

    func testSleepLocks() {
        let spy = SpyLocker()
        _ = make(locker: spy)
        workspace.post(name: NSWorkspace.willSleepNotification, object: nil)
        XCTAssertEqual(spy.lockCount, 1)
        workspace.post(name: NSWorkspace.screensDidSleepNotification, object: nil)
        XCTAssertEqual(spy.lockCount, 2)
    }

    func testScreenLockLocks() {
        let spy = SpyLocker()
        _ = make(locker: spy)
        distributed.post(name: MacLockMonitor.screenIsLocked, object: nil)
        XCTAssertEqual(spy.lockCount, 1)
    }

    func testUserSwitchLocks() {
        let spy = SpyLocker()
        _ = make(locker: spy)
        workspace.post(name: NSWorkspace.sessionDidResignActiveNotification, object: nil)
        XCTAssertEqual(spy.lockCount, 1)
    }

    /// ウインドウが背面に回った・アプリが前面でなくなった・隠された、ではロックしない。
    func testGoingToTheBackDoesNotLock() {
        let spy = SpyLocker()
        _ = make(0, locker: spy) // iOS の「背面に移ったらすぐ」の設定でも、Mac ではロックしない
        for name in [NSApplication.didResignActiveNotification, NSApplication.didHideNotification, NSWindow.didResignKeyNotification, NSWindow.didResignMainNotification, NSWindow.didMiniaturizeNotification] {
            app.post(name: name, object: nil)
            workspace.post(name: name, object: nil)
        }
        workspace.post(name: NSWorkspace.didDeactivateApplicationNotification, object: nil)
        XCTAssertEqual(spy.lockCount, 0)
    }

    func testIdleLocksAfterTheConfiguredTime() {
        let spy = SpyLocker()
        let m = make(60, locker: spy)
        now += 59
        XCTAssertFalse(m.checkIdle())
        now += 1
        XCTAssertTrue(m.checkIdle())
        XCTAssertEqual(spy.lockCount, 1)
    }

    func testActivityRestartsTheIdleTime() {
        let spy = SpyLocker()
        let m = make(60, locker: spy)
        now += 50
        m.noteActivity()
        now += 50
        XCTAssertFalse(m.checkIdle())
        now += 10
        XCTAssertTrue(m.checkIdle())
    }

    func testZeroSettingFallsBackToTheDefaultOnMac() {
        let spy = SpyLocker()
        let m = make(0, locker: spy)
        XCTAssertEqual(m.idleLimit, 300)
        now += 299
        XCTAssertFalse(m.checkIdle())
    }

    func testClockRollbackLocks() {
        let spy = SpyLocker()
        let m = make(locker: spy)
        now -= 10
        XCTAssertTrue(m.checkIdle())
    }

    /// 前面に来たら同期などを起こす。無操作の時間は延ばさない(過ぎていればロックし、同期は起こさない)。
    func testBecomingActiveCallsForegroundButDoesNotExtendTheIdleTime() {
        let spy = SpyLocker()
        let m = make(60, locker: spy)
        now += 30
        app.post(name: NSApplication.didBecomeActiveNotification, object: nil)
        XCTAssertEqual(foregroundCount, 1)
        XCTAssertEqual(spy.lockCount, 0)
        now += 30 // 前面に来てから 30 秒 = 最後の操作から 60 秒
        XCTAssertTrue(m.checkIdle(), "前面に来ただけでは期限が延びない")
        now += 61
        app.post(name: NSApplication.didBecomeActiveNotification, object: nil)
        XCTAssertEqual(foregroundCount, 1, "期限が過ぎていたらロックして、同期は起こさない")
        XCTAssertEqual(spy.lockCount, 2)
    }

    func testStopRemovesObservers() {
        let spy = SpyLocker()
        let m = make(locker: spy)
        m.stop()
        workspace.post(name: NSWorkspace.willSleepNotification, object: nil)
        XCTAssertEqual(spy.lockCount, 0)
    }
}

/// Mac のクリップボード(ADR-022 (e))。名前付きのペーストボードを使い、利用者のクリップボードには触れない。
@MainActor
final class MacClipboardTests: XCTestCase {
    func testSensitiveCopyIsMarkedConcealedAndClearedByTheTimer() {
        let board = NSPasteboard.withUniqueName()
        defer { board.releaseGlobally() }
        let g = ClipboardGuardService(pasteboard: SystemPasteboard(board), settings: SecuritySettings(defaults: UserDefaults(suiteName: "gkx.test.clip.\(UUID().uuidString)")!))
        g.copy("secret", clearAfter: 0.3)
        XCTAssertEqual(board.string(forType: .string), "secret")
        XCTAssertTrue(board.types?.contains(SystemPasteboard.concealedType) ?? false, "伏せる指定(org.nspasteboard.ConcealedType)が付く")
        XCTAssertEqual(SystemPasteboard.concealedType.rawValue, "org.nspasteboard.ConcealedType")
        let exp = expectation(description: "消える")
        DispatchQueue.main.asyncAfter(deadline: .now() + 1.0) { exp.fulfill() }
        wait(for: [exp], timeout: 3)
        XCTAssertNil(board.string(forType: .string))
        XCTAssertFalse(board.types?.contains(SystemPasteboard.concealedType) ?? false)
    }

    /// 消す前に利用者が別のものをコピーしていたら、それは消さない。
    func testDoesNotClearWhatTheUserCopiedAfterwards() {
        let board = NSPasteboard.withUniqueName()
        defer { board.releaseGlobally() }
        let g = ClipboardGuardService(pasteboard: SystemPasteboard(board), settings: SecuritySettings(defaults: UserDefaults(suiteName: "gkx.test.clip.\(UUID().uuidString)")!))
        g.copy("secret", clearAfter: 0.3)
        board.clearContents()
        board.setString("別の文字列", forType: .string)
        let exp = expectation(description: "待つ")
        DispatchQueue.main.asyncAfter(deadline: .now() + 1.0) { exp.fulfill() }
        wait(for: [exp], timeout: 3)
        XCTAssertEqual(board.string(forType: .string), "別の文字列")
    }
}

/// Mac の文言は Touch ID(ADR-022 (c))。
@MainActor
final class MacBiometryWordingTests: XCTestCase {
    func testUnlockMessagesSayTouchID() {
        XCTAssertEqual(BiometryWording.name, "Touch ID")
        XCTAssertEqual(BiometryWording.symbol, "touchid")
        for failure in [UnlockFailure.biometricCancelled, .biometricUnavailable, .biometricKeyMismatch] {
            XCTAssertTrue(failure.message.contains("Touch ID"), failure.message)
            XCTAssertFalse(failure.message.contains("Face ID"), failure.message)
        }
    }
}
