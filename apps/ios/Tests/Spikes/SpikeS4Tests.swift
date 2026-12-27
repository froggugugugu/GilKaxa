// 実機・iOS のスパイク。macOS のテストには入れない(Mac の Keychain・Secure Enclave に触れないため。ADR-021 / ADR-022)
#if os(iOS)
#if DEBUG
import XCTest
@testable import GilKaxa

/// S-4 の計測の部品(`apps/ios/Shared/SpikeS4.swift`)が値を返すこと。計測そのものは実機の拡張で行う(`docs/spikes/S-4.md`)。
final class SpikeS4Tests: XCTestCase {
    func testProcessMeasurementsReturnPlausibleValues() throws {
        let f = try XCTUnwrap(SpikeS4.footprint())
        XCTAssertGreaterThan(f.current, 1_000_000)
        XCTAssertGreaterThanOrEqual(f.peak, f.current / 2)
        let age = try XCTUnwrap(SpikeS4.processAgeMillis())
        XCTAssertGreaterThanOrEqual(age, 0)
        XCTAssertLessThan(age, 3_600_000)
    }

    func testRecorderKeepsNameValueRowsAndReplacesSameName() {
        let r = SpikeS4.Recorder()
        r.begin()
        XCTAssertEqual(r.time("計算") { 1 + 1 }, 2)
        r.set("候補の件数", "500")
        r.set("候補の件数", "2000")
        let rows = r.snapshot
        XCTAssertEqual(rows.filter { $0.0 == "候補の件数" }.map(\.1), ["2000"])
        XCTAssertTrue(rows.contains { $0.0 == "計算" && $0.1.hasSuffix(" ms") })
        XCTAssertTrue(rows.first?.1.hasPrefix("1 回目") ?? false)
        r.begin()
        XCTAssertTrue(r.snapshot.first?.1.hasPrefix("2 回目") ?? false)
        XCTAssertFalse(r.snapshot.contains { $0.0 == "計算" })
    }

    func testSpikeLaunchArgumentIsOffByDefault() {
        XCTAssertNil(DebugLaunch.spikeS4Count)
    }
}
#endif
#endif
