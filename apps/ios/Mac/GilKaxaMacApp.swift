#if os(macOS)
import GkxApp
import SwiftUI

// Mac アプリの入口(ターゲット GilKaxaMac。ADR-021)。
// いまは空のウインドウに、共通部(GkxApp)を呼べることの確認だけを出す。画面は iOS と共有するソースを足してから差し替える。

@main
struct GilKaxaMacApp: App {
    var body: some Scene {
        WindowGroup("GilKaxa") {
            MacPlaceholderView()
        }
    }
}

/// 共通部から読んだ値(Swift で組み立てない)。
enum MacSharedInfo {
    /// 招待 QR の対応している版(共通部の定数)。共通部を静的にリンクできていることの確認に使う。
    static var inviteQrVersion: String { InviteQrParser.shared.SUPPORTED_VERSION }
}

struct MacPlaceholderView: View {
    var body: some View {
        VStack(spacing: 8) {
            Text("GilKaxa")
                .font(.title)
            Text("招待 QR の版: \(MacSharedInfo.inviteQrVersion)")
                .foregroundStyle(.secondary)
                .accessibilityIdentifier("mac.sharedVersion")
        }
        .frame(minWidth: 480, minHeight: 320)
        .padding()
    }
}
#endif
