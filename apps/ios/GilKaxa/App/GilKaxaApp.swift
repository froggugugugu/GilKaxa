import SwiftUI

/// アプリの入口(ARCH §11.2 の最後の段「SwiftUI の App」)。
/// 依存の組み立て(Platform → Crypto → Storage → Sync → App)は `AppContainer` が行い、画面は環境オブジェクトから受け取る。
@main
struct GilKaxaApp: App {
    @StateObject private var container = AppContainer()
    @StateObject private var imports = ImportCoordinator()

    var body: some Scene {
        WindowGroup {
            RootView()
                #if DEBUG
                .modifier(LoopbackDebugOverlay()) // `-gkxLoopback 1` のときだけ操作パネルの入口を出す(XCUITest 用)
                #endif
                .environmentObject(container)
                .environmentObject(container.router)
                .environmentObject(imports)
        }
    }
}
