import AppKit
import SwiftUI

/// 設定の「Chrome の連携」(ADR-025 (b))。利用者が Chrome のフォルダを選び、そこへホストの登録を書く・消す。
struct ChromeSetupView: View {
    @StateObject private var model = ChromeSetupModel(
        registration: .bundled(),
        enabled: ChromeSetupView.enabled,
        pickFolder: ChromeSetupView.pickChromeFolder
    )

    @ObservedObject private var bridge = BridgeService.shared

    var body: some View {
        Form {
            if bridge.state == .failed {
                Section {
                    Label("Chrome からの依頼を受け付けられません。GilKaxa をもう 1 つ開いていたら、閉じてください。", systemImage: Theme.Symbol.failure)
                        .foregroundStyle(Theme.Palette.warning)
                        .fixedSize(horizontal: false, vertical: true)
                        .accessibilityElement(children: .combine)
                        .accessibilityIdentifier("chrome.bridgeFailed")
                    Button("再試行") { bridge.start() }.accessibilityIdentifier("chrome.bridgeRetry")
                }
            }
            Section {
                Text("Chrome の拡張「GilKaxa」から、このアプリで承認したパスワードを入力できるようにします。Chrome のフォルダを選ぶと、そこに連携の設定を 1 つ書きます。")
                    .fixedSize(horizontal: false, vertical: true)
                if model.isAvailable {
                    Button("Chrome のフォルダを選んで有効にする") { Task { await model.register() } }
                        .accessibilityIdentifier("chrome.register")
                    Button("連携を解除する") { Task { await model.unregister() } }
                        .accessibilityIdentifier("chrome.unregister")
                } else {
                    Label("この版では Chrome の連携を使えません", systemImage: Theme.Symbol.failure)
                        .foregroundStyle(Theme.Palette.secondaryText)
                        .accessibilityElement(children: .combine)
                        .accessibilityIdentifier("chrome.unavailable")
                }
                if let notice = model.notice {
                    Label(notice.text, systemImage: notice.isFailure ? Theme.Symbol.failure : Theme.Symbol.done)
                        .foregroundStyle(notice.isFailure ? Theme.Palette.warning : Theme.Palette.success)
                        .fixedSize(horizontal: false, vertical: true)
                        .accessibilityElement(children: .combine)
                        .accessibilityIdentifier("chrome.notice")
                }
            } header: {
                Text("Chrome の連携")
            } footer: {
                Text("フォルダは「ライブラリ > Application Support > Google > Chrome」です。選ぶ画面は、その場所を開いた状態で出ます。アプリを別の場所へ移したときは、もう一度有効にしてください。")
            }
        }
        .formStyle(.grouped)
        .frame(width: 520, height: 360)
    }

    /// 署名なしのビルド(受け口が待ち受けない)とテストのホストでは、登録を出さない。
    private static var enabled: Bool {
        #if DEBUG
        if DebugLaunch.isHostingTests { return false }
        #endif
        return BridgePeer.ownTeamIdentifier != nil
    }

    /// Chrome のフォルダを選ぶ画面。サンドボックスの中の `homeDirectory` はコンテナなので、利用者の本当のホームから場所を作る。
    @MainActor
    private static func pickChromeFolder() async -> URL? {
        let panel = NSOpenPanel()
        panel.canChooseDirectories = true
        panel.canChooseFiles = false
        panel.allowsMultipleSelection = false
        panel.canCreateDirectories = false
        panel.showsHiddenFiles = true
        panel.prompt = "このフォルダを使う"
        panel.message = "Chrome のフォルダ(Google > Chrome)を選んでください。"
        if let home = getpwuid(getuid())?.pointee.pw_dir {
            panel.directoryURL = URL(fileURLWithPath: String(cString: home), isDirectory: true)
                .appendingPathComponent("Library/Application Support/Google/Chrome", isDirectory: true)
        }
        return await panel.begin() == .OK ? panel.url : nil
    }
}

extension ChromeSetupModel.Notice {
    var isFailure: Bool { if case .failed = self { return true } else { return false } }

    var text: String {
        switch self {
        case .registered: return "Chrome の連携を有効にしました。Chrome を開き直すと使えます。"
        case .unregistered: return "Chrome の連携を解除しました。"
        case .nothingToUnregister: return "このフォルダに、連携の設定はありませんでした。"
        case .failed(.notChromeFolder): return "Chrome のフォルダではありません。「Google」の中の「Chrome」を選んでください。"
        case .failed(.foreignFile): return "同じ名前の、GilKaxa のものではない設定があります。変更していません。"
        case .failed(.unavailable): return "この版では Chrome の連携を使えません。"
        case .failed(.translocated): return "GilKaxa を「アプリケーション」フォルダへ移してから開き直し、もう一度お試しください。いまの場所では、連携を設定できません。"
        case .failed(.writeFailed): return "設定を書き込めませんでした。フォルダを選び直して、もう一度お試しください。"
        }
    }
}
