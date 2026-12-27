// 実機・iOS のスパイク。macOS のテストには入れない(Mac の Keychain・Secure Enclave に触れないため。ADR-021 / ADR-022)
#if os(iOS)
import GkxApp
import XCTest

/// スパイク S-3: Argon2id の実機ベンチ(`docs/spikes/S-3.md`)。
///
/// 実機: 候補のパラメータを 3 回ずつ計り、`GKX-S3 ...` の行を出す(合否はつけない。判定は S-3.md で人間と行う)。
/// シミュレータ: 計測口がつながっていることだけを最小の値で確かめる(数値は Mac の速さなので意味がない)。
///
/// 実行: `make ios-spike-s3 IOS_DEVICE=<UDID>`
final class S3KdfBenchmarkTests: XCTestCase {
    /// (ops, MiB)。既定 3 / 256 と、S-3 の代替 3 / 64、その間。
    private static let candidates: [(Int32, Int32)] = [(3, 256), (3, 128), (3, 64), (2, 64)]

    func testKdfTimings() throws {
        #if targetEnvironment(simulator)
        let samples = KdfBenchmark.shared.measure(opsLimit: 2, memLimitMiB: 64, rounds: 1)
        XCTAssertEqual(samples.count, 1)
        print("GKX-S3 simulator ops=2 mem=64MiB ms=\(samples[0].millis)(Mac の速さ。判定には使わない)")
        #else
        print("GKX-S3 device=\(Self.machine()) os=\(UIDevice.current.systemVersion)")
        for (ops, mib) in Self.candidates {
            let samples = KdfBenchmark.shared.measure(opsLimit: ops, memLimitMiB: mib, rounds: 3)
            let ms = samples.map { $0.millis }
            print("GKX-S3 ops=\(ops) mem=\(mib)MiB ms=\(ms.map(String.init).joined(separator: ",")) median=\(ms.sorted()[ms.count / 2])")
        }
        #endif
    }

    /// 機種の識別子(例: iPhone15,2)。
    private static func machine() -> String {
        var info = utsname()
        uname(&info)
        return withUnsafeBytes(of: &info.machine) { raw in
            String(decoding: raw.prefix(while: { $0 != 0 }), as: UTF8.self)
        }
    }
}
#endif
