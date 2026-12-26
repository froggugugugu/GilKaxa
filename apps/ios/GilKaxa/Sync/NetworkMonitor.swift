import Foundation
import Network

/// 接続の復帰を知らせる(`NWPathMonitor`)。使える経路が無い状態から戻ったときだけ `onRestored` をメインスレッドで呼ぶ。
/// 同期するかどうかの判断は Kotlin 側(`AppRuntime.onNetworkAvailable` → 自動同期)にあり、ここでは知らせるだけ。
@MainActor
final class NetworkMonitor {
    private let monitor = NWPathMonitor()
    private let queue = DispatchQueue(label: "gkx.network-monitor")
    private var wasSatisfied: Bool?
    private let onRestored: @MainActor () -> Void

    init(onRestored: @escaping @MainActor () -> Void) {
        self.onRestored = onRestored
    }

    func start() {
        monitor.pathUpdateHandler = { [weak self] path in
            let satisfied = path.status == .satisfied
            Task { @MainActor in self?.update(satisfied: satisfied) }
        }
        monitor.start(queue: queue)
    }

    func stop() { monitor.cancel() }

    /// 端末に使える経路があるか。まだ分からないあいだは true(「Tailscale を開く」の案内の判定に渡す)。
    var isOnline: Bool { wasSatisfied ?? true }

    /// 経路の状態の変化(テストから直接呼ぶ)。最初の通知は基準にするだけで、知らせない。
    func update(satisfied: Bool) {
        defer { wasSatisfied = satisfied }
        guard let was = wasSatisfied, !was, satisfied else { return }
        onRestored()
    }
}
