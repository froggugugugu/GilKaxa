import Foundation

/// セキュリティの設定値(UserDefaults)。設定画面(T53 以降)はこのキーを書く。
/// 値が無い・不正(負・非数)のときは既定に戻す。自動ロックの 0 は「バックグラウンドに移ったらすぐロック」。
struct SecuritySettings {
    static let autoLockKey = "gkx.autoLockSeconds"
    static let clipboardKey = "gkx.clipboardClearSeconds"
    /// 【仮定】既定は 5 分(shared の UnlockedSession と同じ)。
    static let defaultAutoLockSeconds: TimeInterval = 300
    /// 【仮定】既定は 60 秒。
    static let defaultClipboardClearSeconds: TimeInterval = 60

    var defaults: UserDefaults = .standard

    var autoLockSeconds: TimeInterval {
        get { value(for: Self.autoLockKey, default: Self.defaultAutoLockSeconds, allowZero: true) }
        nonmutating set { defaults.set(newValue, forKey: Self.autoLockKey) }
    }

    /// 0 以下は既定に戻す(消さない設定は作らない)。
    var clipboardClearSeconds: TimeInterval {
        get { value(for: Self.clipboardKey, default: Self.defaultClipboardClearSeconds, allowZero: false) }
        nonmutating set { defaults.set(newValue, forKey: Self.clipboardKey) }
    }

    private func value(for key: String, default fallback: TimeInterval, allowZero: Bool) -> TimeInterval {
        guard let n = defaults.object(forKey: key) as? NSNumber else { return fallback }
        let v = n.doubleValue
        guard v.isFinite, v > 0 || (allowZero && v == 0) else { return fallback }
        return v
    }
}
