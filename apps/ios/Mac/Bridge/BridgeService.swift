import AppKit
import Foundation

/// Chrome 拡張の受け口の組み立てと状態(ADR-023)。アプリの起動のときに 1 回だけ始める。
/// 署名なしのビルド(App Group が使えない)では待ち受けない。テストのホストでも始めない。
@MainActor
final class BridgeService: ObservableObject {
    enum State: Equatable {
        /// この版では使わない(署名なしのビルド・テストのホスト)。まだ始めていない。
        case off
        case listening
        /// 待ち受けを始められなかった(GilKaxa がもう 1 つ動いている・置き場に書けない)。時間をおいて試し直している。
        case failed
    }

    static let shared = BridgeService()

    @Published private(set) var state: State = .off

    private var startListener: (() -> Bool)?
    private var stopListener: (() -> Void)?
    private var cancelActive: (() -> Void)?
    private var retryNanoseconds: UInt64 = 10_000_000_000
    private var retry: Task<Void, Never>?
    private var observers: [(NotificationCenter, NSObjectProtocol)] = []

    /// 本番の組み立て。待ち受けられない版では何もしない。
    func startIfPossible() {
        #if DEBUG
        if DebugLaunch.isHostingTests { return }
        #endif
        guard startListener == nil, let path = BridgeWire.socketPath() else { return }
        let coordinator = BridgeCoordinator(
            backend: { request in
                var backend = KotlinAutoFillBackend()
                // OS の確認の画面の「"GilKaxa"が〜しようとしています。」の「〜」に入る
                backend.reason = "\(request.host) にパスワードを入力"
                return backend
            },
            presenter: BridgePanelController()
        )
        let listener = BridgeListener(path: path, isAllowedPeer: BridgePeer.isOurHelper) { body, respond in
            coordinator.receive(body, respond: respond)
        }
        configure(start: { listener.start() }, stop: { listener.stop() }, cancelActive: { coordinator.cancelActive() })
        // アプリの終了でソケットのファイルを消す(落ちて残ったものは、次の起動で片付ける)
        observe(.default, NSApplication.willTerminateNotification) { $0.stopListener?() }
        // 画面のロック・スリープ・ユーザーの切り替えで、進行中の要求を取り消す(本体のロックと同じきっかけ)
        watchLock(workspaceCenter: NSWorkspace.shared.notificationCenter, distributedCenter: DistributedNotificationCenter.default())
        start()
    }

    /// 待ち受けの始め方・止め方と、進行中の要求の取り消し方を渡す(テストでは偽物を渡す)。
    func configure(start: @escaping () -> Bool, stop: @escaping () -> Void, cancelActive: @escaping () -> Void, retryAfter seconds: TimeInterval = 10) {
        startListener = start
        stopListener = stop
        self.cancelActive = cancelActive
        retryNanoseconds = UInt64(max(0, seconds) * 1_000_000_000)
    }

    /// 待ち受けを始める。失敗したら黙らず `failed` にして、始められるまで間をおいて試し直す。
    func start() {
        guard let startListener, state != .listening else { return }
        retry?.cancel()
        retry = nil
        if startListener() {
            state = .listening
            return
        }
        state = .failed
        let wait = retryNanoseconds
        retry = Task { [weak self] in
            try? await Task.sleep(nanoseconds: wait)
            guard !Task.isCancelled else { return }
            self?.start()
        }
    }

    func watchLock(workspaceCenter: NotificationCenter, distributedCenter: NotificationCenter) {
        for name in MacLockMonitor.workspaceLockNotifications {
            observe(workspaceCenter, name) { $0.cancelActive?() }
        }
        observe(distributedCenter, MacLockMonitor.screenIsLocked) { $0.cancelActive?() }
    }

    func stop() {
        retry?.cancel()
        retry = nil
        for (center, token) in observers { center.removeObserver(token) }
        observers = []
        stopListener?()
        state = .off
    }

    private func observe(_ center: NotificationCenter, _ name: Notification.Name, _ work: @escaping @MainActor (BridgeService) -> Void) {
        let token = center.addObserver(forName: name, object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated { if let self { work(self) } }
        }
        observers.append((center, token))
    }
}
