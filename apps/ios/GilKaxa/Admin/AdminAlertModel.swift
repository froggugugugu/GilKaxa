import Combine
import Foundation
import GkxApp

/// 一覧の「管理」の入口に付ける印の元(FR-028 #3)。いつ読むか・異常の判定は Kotlin の `ServerHealthMonitor` が決め、
/// ここは異常の件数を受け取って表示に渡すだけ。
@MainActor
protocol ServerHealthSource {
    /// 今の異常の件数(結果なし・すべて正常・読めなかったは 0)。
    var problemCount: Int { get }
    /// 件数の変化を受け取る(最初に現在の値が届く)。戻り値を呼ぶと止まる。
    func watch(_ onChange: @escaping @MainActor (Int) -> Void) -> () -> Void
}

@MainActor
final class KotlinServerHealthSource: ServerHealthSource {
    private let monitor: ServerHealthMonitor

    init(monitor: ServerHealthMonitor) { self.monitor = monitor }

    var problemCount: Int { Int(monitor.current.problemCount) }

    func watch(_ onChange: @escaping @MainActor (Int) -> Void) -> () -> Void {
        let watch = monitor.watch { health in
            let count = Int(health.problemCount)
            // Kotlin 側はメインスレッドで呼ぶ(`Watch` の契約)。
            MainActor.assumeIsolated { onChange(count) }
        }
        return { watch.cancel() }
    }
}

/// 「管理」の入口の印の状態。
@MainActor
final class AdminAlertModel: ObservableObject {
    @Published private(set) var problemCount: Int
    private var cancel: (() -> Void)?

    init(source: ServerHealthSource) {
        problemCount = source.problemCount
        cancel = source.watch { [weak self] count in self?.problemCount = count }
    }

    deinit { cancel?() }

    var hasProblems: Bool { problemCount > 0 }

    /// 読み上げと XCUITest のラベル。異常があることを入口でも伝える。
    var entryLabel: String { hasProblems ? "管理(サーバーの異常 \(problemCount) 件)" : "管理" }
}
