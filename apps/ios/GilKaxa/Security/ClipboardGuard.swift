#if canImport(UIKit)
import UIKit
#elseif canImport(AppKit)
import AppKit
#endif

/// ペーストボードの口(テストで差し替える)。
protocol PasteboardProviding: AnyObject {
    var changeCount: Int { get }
    /// 秘密の文字列を、端末内限定・期限付きで置く。
    func setSensitive(_ text: String, expiresAt: Date)
    func clear()
}

#if canImport(UIKit)
/// 実機のペーストボード。`localOnly`(Universal Clipboard に流さない)と `expirationDate`(アプリが止まっていても OS が消す)を付ける。
final class SystemPasteboard: PasteboardProviding {
    private let board: UIPasteboard
    init(_ board: UIPasteboard = .general) { self.board = board }

    var changeCount: Int { board.changeCount }

    func setSensitive(_ text: String, expiresAt: Date) {
        board.setItems(
            [[UIPasteboard.typeAutomatic: text]],
            options: [.localOnly: true, .expirationDate: expiresAt]
        )
    }

    func clear() { board.items = [] }
}
#elseif canImport(AppKit)
/// Mac のペーストボード(ADR-022 (e))。伏せる指定(`org.nspasteboard.ConcealedType`。クリップボードの履歴を持つアプリが記録しない慣習)を付ける。
/// macOS には期限を OS に預ける口が無いので、消すのはアプリ内のタイマー(`ClipboardGuardService`)だけ。
final class SystemPasteboard: PasteboardProviding {
    static let concealedType = NSPasteboard.PasteboardType("org.nspasteboard.ConcealedType")

    private let board: NSPasteboard
    init(_ board: NSPasteboard = .general) { self.board = board }

    var changeCount: Int { board.changeCount }

    func setSensitive(_ text: String, expiresAt: Date) {
        board.clearContents()
        board.declareTypes([.string, Self.concealedType], owner: nil)
        board.setString(text, forType: .string)
        board.setString("", forType: Self.concealedType)
    }

    func clear() { board.clearContents() }
}
#endif

/// コピーしたパスワードを一定時間後に消す。2 段で消す:
/// 1. `expirationDate` で OS に期限を預ける(アプリが中断・終了しても消える)
/// 2. アプリ内タイマーでも消す。ただし、その間に利用者が別のものをコピーしていたら(`changeCount` が違う)消さない
///
/// 画面からは `ClipboardGuard.copy(_:)` を呼ぶだけ(T53 のパスワードのコピーはここを通す)。
final class ClipboardGuardService {
    typealias Scheduler = (TimeInterval, @escaping () -> Void) -> Void

    private let pasteboard: PasteboardProviding
    private let now: () -> Date
    private let schedule: Scheduler
    private let settings: SecuritySettings

    init(
        pasteboard: PasteboardProviding = SystemPasteboard(),
        settings: SecuritySettings = SecuritySettings(),
        now: @escaping () -> Date = Date.init,
        schedule: @escaping Scheduler = { delay, work in
            DispatchQueue.main.asyncAfter(deadline: .now() + delay, execute: work)
        }
    ) {
        self.pasteboard = pasteboard
        self.settings = settings
        self.now = now
        self.schedule = schedule
    }

    /// [text] をコピーし、[clearAfter](省略時は設定、既定 60 秒)後に消す。
    func copy(_ text: String, clearAfter: TimeInterval? = nil) {
        let delay = clearAfter.flatMap { $0 > 0 ? $0 : nil } ?? settings.clipboardClearSeconds
        pasteboard.setSensitive(text, expiresAt: now().addingTimeInterval(delay))
        let mine = pasteboard.changeCount
        schedule(delay) { [pasteboard] in
            if pasteboard.changeCount == mine { pasteboard.clear() }
        }
    }

    /// 今すぐ消す(ロック時など)。
    func clearNow() { pasteboard.clear() }
}

/// T53 などの画面が使う入口。
enum ClipboardGuard {
    static let defaultClearAfter: TimeInterval = SecuritySettings.defaultClipboardClearSeconds
    static let shared = ClipboardGuardService()

    /// パスワードなどの秘密をコピーする。一定時間後に自動で消える。
    static func copy(_ text: String, clearAfter: TimeInterval? = nil) {
        shared.copy(text, clearAfter: clearAfter)
    }

    static func clearNow() { shared.clearNow() }
}
