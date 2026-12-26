#if DEBUG
import Darwin
import Foundation
import os

// **DEBUG 専用**の計測(S-4: 自動入力拡張のメモリと起動。`docs/spikes/S-4.md`)。ファイル全体が `#if DEBUG` なので、Release には型ごと含まれない。
// 本体(`-gkxSpikeS4 <件数>`)が合成のログインを別の置き場に作り、拡張はその置き場があるあいだだけそこを読んで計測値を画面に出す。
// 実データの置き場(`SharedContainer.directory()`)と実サーバーには触れない。本体を普通に起動すると片付ける。

enum SpikeS4 {
    static let directoryName = "GilKaxa-S4"
    /// 用意が終わった印。
    static let markerName = "s4-ready"
    /// 合成のメンバー ID を書いたファイル(片付けで生体の口の項目を消すのに使う。用意の途中で止まっても残る)。
    static let memberName = "s4-member"

    /// 計測用の置き場(App Group のコンテナの中。実データの隣)。
    /// macOS では計測しない(常に nil。S-4 は iOS の拡張の計測)。
    static func directory(fileManager: FileManager = .default) -> URL? {
        #if os(macOS)
        return nil
        #else
        return fileManager.containerURL(forSecurityApplicationGroupIdentifier: SharedContainer.appGroup)?
            .appendingPathComponent(directoryName, isDirectory: true)
        #endif
    }

    static func marker() -> URL? { directory()?.appendingPathComponent(markerName) }

    /// 用意が終わった計測用の置き場があるか(あるあいだ、DEBUG の拡張はそこを読む)。
    static var isActive: Bool {
        guard let m = marker() else { return false }
        return FileManager.default.fileExists(atPath: m.path)
    }

    /// 合成のメンバー ID。
    static func memberId() -> String? {
        guard let m = directory()?.appendingPathComponent(memberName), let text = try? String(contentsOf: m, encoding: .utf8) else { return nil }
        let id = text.trimmingCharacters(in: .whitespacesAndNewlines)
        return id.isEmpty ? nil : id
    }

    // MARK: - プロセスの計測

    /// いまのメモリ使用量(`phys_footprint`。OS が上限と比べる値)と、これまでの最大。バイト。
    static func footprint() -> (current: UInt64, peak: UInt64)? {
        var info = task_vm_info_data_t()
        var count = mach_msg_type_number_t(MemoryLayout<task_vm_info_data_t>.size / MemoryLayout<natural_t>.size)
        let kr = withUnsafeMutablePointer(to: &info) {
            $0.withMemoryRebound(to: integer_t.self, capacity: Int(count)) {
                task_info(mach_task_self_, task_flavor_t(TASK_VM_INFO), $0, &count)
            }
        }
        guard kr == KERN_SUCCESS else { return nil }
        return (info.phys_footprint, UInt64(max(0, info.ledger_phys_footprint_peak)))
    }

    /// 上限までの残り(`os_proc_available_memory`)。バイト。
    static func available() -> UInt64 {
        #if os(macOS)
        return 0 // macOS には無い(S-4 は iOS の拡張の計測)
        #else
        return UInt64(os_proc_available_memory())
        #endif
    }

    /// プロセスが始まってからの時間(ミリ秒)。取れなければ nil。
    static func processAgeMillis() -> Int? {
        var mib = [CTL_KERN, KERN_PROC, KERN_PROC_PID, getpid()]
        var info = kinfo_proc()
        var size = MemoryLayout<kinfo_proc>.stride
        guard sysctl(&mib, UInt32(mib.count), &info, &size, nil, 0) == 0, size > 0 else { return nil }
        let start = info.kp_proc.p_starttime
        var now = timeval()
        gettimeofday(&now, nil)
        return (now.tv_sec - start.tv_sec) * 1000 + Int(now.tv_usec - start.tv_usec) / 1000
    }

    static func mb(_ bytes: UInt64) -> String { String(format: "%.1f MB", Double(bytes) / 1_048_576) }

    // MARK: - 記録(拡張の画面と Console に出す。秘密は入れない)

    /// 1 回の呼び出しの計測値。名前と値の組だけ(件数・時間・メモリ)。
    final class Recorder: @unchecked Sendable {
        static let shared = Recorder()
        private let lock = NSLock()
        private var rows: [(String, String)] = []
        /// このプロセスで拡張が呼ばれた回数(1 = プロセスの起動を含む)。
        private var calls = 0
        private let log = Logger(subsystem: "app.gilkaxa.ios", category: "S4")

        /// 拡張が呼ばれたとき。前回の値を捨て、起動からの時間とメモリを記録する。
        func begin() {
            lock.lock()
            rows = []
            calls += 1
            let n = calls
            lock.unlock()
            set("呼び出し", n == 1 ? "1 回目(プロセスの起動を含む)" : "\(n) 回目(プロセスは起動済み)")
            if n == 1, let age = SpikeS4.processAgeMillis() { set("プロセスの開始から画面の用意まで", "\(age) ms") }
            memory("画面の用意")
        }

        func set(_ name: String, _ value: String) {
            lock.lock()
            if let i = rows.firstIndex(where: { $0.0 == name }) { rows[i].1 = value } else { rows.append((name, value)) }
            lock.unlock()
            log.notice("GKX-S4 \(name, privacy: .public): \(value, privacy: .public)")
        }

        func memory(_ at: String) {
            guard let f = SpikeS4.footprint() else { return }
            set("メモリ(\(at))", "使用 \(SpikeS4.mb(f.current)) / 最大 \(SpikeS4.mb(f.peak)) / 残り \(SpikeS4.mb(SpikeS4.available()))")
        }

        /// [work] の時間を測って記録する。
        func time<T>(_ name: String, _ work: () -> T) -> T {
            let start = ContinuousClock.now
            let out = work()
            let d = ContinuousClock.now - start
            set(name, "\(Int((Double(d.components.seconds) * 1000 + Double(d.components.attoseconds) / 1e15).rounded())) ms")
            return out
        }

        var snapshot: [(String, String)] {
            lock.lock()
            defer { lock.unlock() }
            return rows
        }
    }
}
#endif
