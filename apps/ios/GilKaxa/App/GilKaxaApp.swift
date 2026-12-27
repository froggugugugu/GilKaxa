import SwiftUI

/// アプリの入口(ARCH §11.2 の最後の段「SwiftUI の App」)。
/// 依存の組み立て(Platform → Crypto → Storage → Sync → App)は `AppContainer` が行い、画面は環境オブジェクトから受け取る。
@main
struct GilKaxaApp: App {
    @StateObject private var container = AppContainer()
    @StateObject private var imports = ImportCoordinator()

    #if os(macOS)
    init() {
        // Chrome 拡張の受け口(ADR-023)。署名なしのビルドとテストのホストでは始まらない
        BridgeService.shared.startIfPossible()
    }
    #endif

    var body: some Scene {
        WindowGroup {
            #if DEBUG
            #if os(iOS)
            // `-gkxSpikeS4 <件数>`: S-4 の計測の用意だけを行う(SpikeS4Setup.swift)
            if let count = DebugLaunch.spikeS4Count { SpikeS4View(count: count) } else { root }
            #else
            // 単体テストのホストとして起動されたときは、本物の組み立て(データの置き場・Keychain・候補ストア)を作らない。
            // Mac のテストは利用者の Mac の上で動くので、起動しただけで実データの置き場に触れないようにする
            if DebugLaunch.isHostingTests { Color.clear } else { root }
            #endif
            #else
            root
            #endif
        }
        #if os(macOS)
        .defaultSize(width: 1040, height: 680)
        #endif
        #if os(macOS)
        // 設定(⌘,): Chrome の連携(ADR-025 (b))
        Settings { ChromeSetupView() }
        #endif
    }

    private var root: some View {
        RootView()
            #if DEBUG
            .modifier(LoopbackDebugOverlay()) // `-gkxLoopback 1` のときだけ操作パネルの入口を出す(XCUITest 用)
            #endif
            .environmentObject(container)
            .environmentObject(container.router)
            .environmentObject(imports)
    }
}
