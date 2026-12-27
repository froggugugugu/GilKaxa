import XCTest

/// ADR-017: ATS の例外は tailnet の MagicDNS 名(*.ts.net)だけ。全体を外す設定(NSAllowsArbitraryLoads など)は入れない。
/// 例外が消えると、実サーバー(自己署名 + SPKI 固定)に `-1200` / `-9802` でつながらなくなる(localhost の UITest では気づけない)。
final class AppTransportSecurityTests: XCTestCase {
    private var ats: [String: Any] {
        Bundle.main.object(forInfoDictionaryKey: "NSAppTransportSecurity") as? [String: Any] ?? [:]
    }

    func testTsNetIsTheOnlyException() throws {
        let domains = try XCTUnwrap(ats["NSExceptionDomains"] as? [String: Any], "ATS の例外が Info.plist に無い")
        XCTAssertEqual(Array(domains.keys), ["ts.net"])
        let tsNet = try XCTUnwrap(domains["ts.net"] as? [String: Any])
        XCTAssertEqual(tsNet["NSIncludesSubdomains"] as? Bool, true, "gilkaxa.<tailnet>.ts.net を含める")
        XCTAssertEqual(tsNet["NSExceptionAllowsInsecureHTTPLoads"] as? Bool, true, "自己署名の証明書を ATS に止めさせない")
    }

    func testNoGlobalRelaxation() {
        for key in ["NSAllowsArbitraryLoads", "NSAllowsArbitraryLoadsInWebContent", "NSAllowsArbitraryLoadsForMedia", "NSAllowsLocalNetworking"] {
            XCTAssertNil(ats[key], "\(key) で ATS 全体をゆるめない")
        }
    }

    /// 生成される項目(ビルド設定の INFOPLIST_KEY_*)が、Info.plist を足したあとも残っている。
    func testGeneratedKeysAreMerged() {
        XCTAssertNotNil(Bundle.main.object(forInfoDictionaryKey: "NSCameraUsageDescription"))
        #if os(iOS)
        XCTAssertNotNil(Bundle.main.object(forInfoDictionaryKey: "NSFaceIDUsageDescription")) // macOS の Touch ID には要らない
        #endif
        XCTAssertEqual(Bundle.main.object(forInfoDictionaryKey: "CFBundleDisplayName") as? String, "GilKaxa")
    }
}
