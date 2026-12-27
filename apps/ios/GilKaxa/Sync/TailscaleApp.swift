#if os(macOS)
import AppKit
#else
import UIKit
#endif

/// Tailscale のアプリを開く(同期の「つながらない」の案内。出すかどうかは Kotlin の `connectionHint` が決める)。
/// 【仮定】iOS は URL スキーム `tailscale://`、Mac は Bundle ID(App Store 版と単体配布版)。実機で確かめる。開けなければ false。
@MainActor
enum TailscaleApp {
    /// App Store の Tailscale のページ(アプリを開けなかったとき = 入っていないときの行き先)。
    /// 【仮定】ID は iOS 版が 1470499037、Mac 版が 1475387142(実機で開いて確かめる)。
    static var storeURL: URL? {
        #if os(macOS)
        URL(string: "https://apps.apple.com/app/id1475387142")
        #else
        URL(string: "https://apps.apple.com/app/id1470499037")
        #endif
    }

    /// App Store の Tailscale のページを開く。
    static func openStore() {
        guard let url = storeURL else { return }
        #if os(macOS)
        NSWorkspace.shared.open(url)
        #else
        UIApplication.shared.open(url)
        #endif
    }

    static func open(completion: @escaping @MainActor (Bool) -> Void) {
        #if os(macOS)
        let ids = ["io.tailscale.ipn.macos", "io.tailscale.ipn.macsys"]
        guard let url = ids.lazy.compactMap({ NSWorkspace.shared.urlForApplication(withBundleIdentifier: $0) }).first else { return completion(false) }
        NSWorkspace.shared.openApplication(at: url, configuration: NSWorkspace.OpenConfiguration()) { app, _ in
            let opened = app != nil
            Task { @MainActor in completion(opened) }
        }
        #else
        guard let url = URL(string: "tailscale://") else { return completion(false) }
        UIApplication.shared.open(url, options: [:]) { opened in Task { @MainActor in completion(opened) } }
        #endif
    }
}
