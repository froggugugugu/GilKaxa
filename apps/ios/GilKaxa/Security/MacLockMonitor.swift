#if os(macOS)
import AppKit

/// Mac のロックのきっかけ(ADR-022 (d))。
/// - 画面のロック・スリープ(本体 / 画面)・ユーザーの切り替えの通知でロックする
/// - 無操作の時間(設定 `gkx.autoLockSeconds`)が過ぎたらロックする。数えるのはこのアプリへの操作(キー・クリック・スクロール)だけ
/// - **ウインドウが背面に回っただけではロックしない**(ほかのアプリと並べて使うため)。背面化の通知は見ない
/// - 前面に来たら [onForeground](同期と設定の渡し直し)
///
/// 鍵の破棄は `SessionLocker`(`AppContainer.lockSession` → Kotlin の `UnlockedSession`)が行う。ここはきっかけだけを持つ。
/// 通知の口と時計は注入できる(テストで通知を流し、時計を進める)。
@MainActor
final class MacLockMonitor {
    /// 画面がロックされたときの通知(分散通知。公開の定数は無く、名前で受ける)。
    static let screenIsLocked = Notification.Name("com.apple.screenIsLocked")

    /// ロックする通知(`NSWorkspace` の通知の口に届くもの)。
    static let workspaceLockNotifications: [Notification.Name] = [
        NSWorkspace.willSleepNotification,               // 本体のスリープ
        NSWorkspace.screensDidSleepNotification,         // 画面のスリープ
        NSWorkspace.sessionDidResignActiveNotification,  // ユーザーの切り替え
    ]

    private weak var locker: SessionLocker?
    private let settings: SecuritySettings
    private let now: () -> Date
    private let workspaceCenter: NotificationCenter
    private let distributedCenter: NotificationCenter
    private let appCenter: NotificationCenter
    private let onForeground: () -> Void

    private var observers: [(NotificationCenter, NSObjectProtocol)] = []
    private var eventMonitor: Any?
    private var timer: Timer?
    private(set) var lastActivity: Date

    init(
        locker: SessionLocker,
        settings: SecuritySettings = SecuritySettings(),
        now: @escaping () -> Date = Date.init,
        workspaceCenter: NotificationCenter = NSWorkspace.shared.notificationCenter,
        distributedCenter: NotificationCenter = DistributedNotificationCenter.default(),
        appCenter: NotificationCenter = .default,
        onForeground: @escaping () -> Void = {}
    ) {
        self.locker = locker
        self.settings = settings
        self.now = now
        self.workspaceCenter = workspaceCenter
        self.distributedCenter = distributedCenter
        self.appCenter = appCenter
        self.onForeground = onForeground
        self.lastActivity = now()
    }

    /// 無操作でロックするまでの時間。設定の 0(iOS の「背面に移ったらすぐ」)は Mac に当てはまらないので既定(5 分)にする。
    var idleLimit: TimeInterval {
        let s = settings.autoLockSeconds
        return s > 0 ? s : SecuritySettings.defaultAutoLockSeconds
    }

    /// 通知の受け取りを始める。[watchInput] が true なら、アプリへの操作の監視と無操作の見張りのタイマーも始める(テストでは false)。
    func start(watchInput: Bool = true) {
        guard observers.isEmpty else { return }
        for name in Self.workspaceLockNotifications {
            observe(workspaceCenter, name) { $0.lock() }
        }
        observe(distributedCenter, Self.screenIsLocked) { $0.lock() }
        observe(appCenter, NSApplication.didBecomeActiveNotification) { $0.didBecomeActive() }
        guard watchInput else { return }
        eventMonitor = NSEvent.addLocalMonitorForEvents(matching: [.keyDown, .leftMouseDown, .rightMouseDown, .otherMouseDown, .scrollWheel]) { [weak self] event in
            MainActor.assumeIsolated { self?.noteActivity() }
            return event
        }
        let t = Timer(timeInterval: 5, repeats: true) { [weak self] _ in
            MainActor.assumeIsolated { _ = self?.checkIdle() }
        }
        t.tolerance = 2
        RunLoop.main.add(t, forMode: .common)
        timer = t
    }

    func stop() {
        for (center, token) in observers { center.removeObserver(token) }
        observers = []
        if let eventMonitor { NSEvent.removeMonitor(eventMonitor) }
        eventMonitor = nil
        timer?.invalidate()
        timer = nil
    }

    /// 利用者がアプリを操作した(無操作の時間を数え直す)。
    func noteActivity() { lastActivity = now() }

    /// 無操作の時間が過ぎていたらロックする(ロックしたら true)。時計が巻き戻っていた(経過が負)ときも、安全側に倒してロックする。
    @discardableResult
    func checkIdle() -> Bool {
        let elapsed = now().timeIntervalSince(lastActivity)
        guard elapsed < 0 || elapsed >= idleLimit else { return false }
        lock()
        return true
    }

    private func lock() {
        locker?.lockSession()
        lastActivity = now() // ロック中は数えない(次の解錠の後の操作から数え直す)
    }

    /// 前面に来た。無操作の時間が過ぎていればロックし、そうでなければ同期などを起こす。前面に来ただけでは無操作の時間を延ばさない。
    private func didBecomeActive() {
        if !checkIdle() { onForeground() }
    }

    private func observe(_ center: NotificationCenter, _ name: Notification.Name, _ action: @escaping @MainActor (MacLockMonitor) -> Void) {
        let token = center.addObserver(forName: name, object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated { if let self { action(self) } }
        }
        observers.append((center, token))
    }
}
#endif
