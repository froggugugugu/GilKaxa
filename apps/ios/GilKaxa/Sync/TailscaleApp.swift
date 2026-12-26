#if os(macOS)
import AppKit
#else
import UIKit
#endif

/// Tailscale のアプリを開く(同期の「つながらない」の案内。出すかどうかは Kotlin の `connectionHint` が決める)。
/// 【仮定】iOS は URL スキーム `tailscale://`、Mac は Bundle ID(App Store 版と単体配布版)。実機で確かめる。開けなければ false。
@MainActor
enum TailscaleApp {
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
