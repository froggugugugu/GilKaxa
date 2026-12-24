import GkxApp
import XCTest
@testable import GilKaxa

/// macOS のターゲットから shared/app(Kotlin の XCFramework の macos-arm64 のスライス)を呼べることの確認。
/// Keychain と利用者のデータの置き場には触れない(純粋な関数だけを呼ぶ)。
final class MacSharedAppBridgeTests: XCTestCase {
    func testInviteQrParserRejectsNonInvite() {
        let result = InviteQrParser.shared.parse(text: "not an invite")
        guard let invalid = result as? InviteQrResultInvalid else { return XCTFail("Invalid のはず: \(result)") }
        XCTAssertEqual(invalid.reason, InviteQrError.notAnInvite)
    }

    func testInviteQrParserRejectsUnsupportedVersion() {
        let result = InviteQrParser.shared.parse(text: "gkx://invite?v=2&u=https%3A%2F%2Fexample")
        XCTAssertEqual((result as? InviteQrResultInvalid)?.reason, InviteQrError.unsupportedVersion)
    }

    func testAppShowsSharedVersion() {
        XCTAssertFalse(MacSharedInfo.inviteQrVersion.isEmpty)
        XCTAssertEqual(MacSharedInfo.inviteQrVersion, InviteQrParser.shared.SUPPORTED_VERSION)
    }
}
