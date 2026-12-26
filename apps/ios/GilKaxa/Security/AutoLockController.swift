import Foundation

/// 解錠中のセッションをロックする口(`AppContainer` が実装)。何度呼んでもよい。
@MainActor
protocol SessionLocker: AnyObject {
    func lockSession()
}

/// バックグラウンドに移ってから設定時間が過ぎたらロックする。復号済みの鍵と保管庫の鍵は、
/// ロックで `UnlockedSession` が破棄する(shared/app)。時計は注入できる(テストで進める)。
///
/// 端末の時計を巻き戻された場合(経過が負)も、安全側に倒してロックする。
@MainActor
final class AutoLockController {
    private let locker: SessionLocker
    private let settings: SecuritySettings
    private let now: () -> Date
    private(set) var backgroundedAt: Date?

    init(locker: SessionLocker, settings: SecuritySettings = SecuritySettings(), now: @escaping () -> Date = Date.init) {
        self.locker = locker
        self.settings = settings
        self.now = now
    }

    /// バックグラウンドに移った。設定が 0 ならここですぐロックする。
    func didEnterBackground() {
        backgroundedAt = now()
        if settings.autoLockSeconds == 0 { locker.lockSession() }
    }

    /// 前面に戻った。設定時間が過ぎていたらロックする(ロックしたら true)。
    @discardableResult
    func didBecomeActive() -> Bool {
        defer { backgroundedAt = nil }
        guard let since = backgroundedAt else { return false }
        let elapsed = now().timeIntervalSince(since)
        if elapsed < 0 || elapsed >= settings.autoLockSeconds {
            locker.lockSession()
            return true
        }
        return false
    }
}
