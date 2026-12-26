import AppKit
import Foundation

/// Chrome 拡張の受け口の組み立て(ADR-023)。アプリの起動のときに 1 回だけ始める。
/// 署名なしのビルド(App Group が使えない)では待ち受けない。テストのホストでも始めない。
@MainActor
enum BridgeService {
    private static var listener: BridgeListener?
    private static var coordinator: BridgeCoordinator?

    static func startIfPossible() {
        #if DEBUG
        if DebugLaunch.isHostingTests { return }
        #endif
        guard listener == nil, let path = BridgeWire.socketPath() else { return }
        let coordinator = BridgeCoordinator(
            backend: { request in
                var backend = KotlinAutoFillBackend()
                // OS の確認の画面の「"GilKaxa"が〜しようとしています。」の「〜」に入る
                backend.reason = "\(URLComponents(string: request.origin)?.host ?? request.origin) にパスワードを入力"
                return backend
            },
            presenter: BridgePanelController()
        )
        let listener = BridgeListener(path: path, isAllowedPeer: BridgePeer.isOurHelper) { body, respond in
            coordinator.receive(body, respond: respond)
        }
        guard listener.start() else { return }
        // アプリの終了でソケットのファイルを消す(落ちて残ったものは、次の起動で片付ける)
        NotificationCenter.default.addObserver(forName: NSApplication.willTerminateNotification, object: nil, queue: .main) { _ in
            listener.stop()
        }
        self.coordinator = coordinator
        self.listener = listener
    }
}
