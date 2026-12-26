import XCTest
@testable import GilKaxa

/// Mac の資格情報プロバイダ拡張(T209)が本体に同梱され、3 つの機能(パスワード・パスキー・ワンタイムコード)を宣言していること。
/// 読むのはビルドした本体の中の Info.plist だけ(OS への登録や利用者の Mac の設定には触れない)。
final class MacAutoFillBundleTests: XCTestCase {
    private func extensionInfo() throws -> [String: Any] {
        let plugins = try XCTUnwrap(Bundle.main.builtInPlugInsURL, "テストのホストは GilKaxa.app")
        let url = plugins.appendingPathComponent("GilKaxaMacAutoFill.appex/Contents/Info.plist")
        let data = try Data(contentsOf: url)
        return try XCTUnwrap(PropertyListSerialization.propertyList(from: data, format: nil) as? [String: Any])
    }

    func testBundledExtensionDeclaresPasswordsPasskeysAndOneTimeCodes() throws {
        let info = try extensionInfo()
        let ext = try XCTUnwrap(info["NSExtension"] as? [String: Any])
        XCTAssertEqual(ext["NSExtensionPointIdentifier"] as? String, "com.apple.authentication-services-credential-provider-ui")
        XCTAssertEqual(ext["NSExtensionPrincipalClass"] as? String, "GilKaxaMacAutoFill.CredentialProviderViewController")
        let attributes = try XCTUnwrap(ext["NSExtensionAttributes"] as? [String: Any])
        let capabilities = try XCTUnwrap(attributes["ASCredentialProviderExtensionCapabilities"] as? [String: Any])
        XCTAssertEqual(capabilities["ProvidesPasswords"] as? Bool, true)
        XCTAssertEqual(capabilities["ProvidesPasskeys"] as? Bool, true)
        XCTAssertEqual(capabilities["ProvidesOneTimeCodes"] as? Bool, true)
        XCTAssertEqual(Set(capabilities.keys), ["ProvidesPasswords", "ProvidesPasskeys", "ProvidesOneTimeCodes"], "保存の提案など、ほかの機能は宣言しない")
    }

    func testExtensionBundleIdIsUnderTheAppBundleId() throws {
        let info = try extensionInfo()
        let appId = try XCTUnwrap(Bundle.main.bundleIdentifier)
        XCTAssertEqual(info["CFBundleIdentifier"] as? String, appId + ".autofill")
    }
}
