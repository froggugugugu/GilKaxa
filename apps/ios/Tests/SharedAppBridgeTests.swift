import GkxApp
import XCTest
@testable import GilKaxa

/// Swift から shared/app(Kotlin の XCFramework)の型を呼べることの確認。
final class SharedAppBridgeTests: XCTestCase {
    func testInviteQrParserRejectsNonInvite() {
        let result = InviteQrParser.shared.parse(text: "not an invite")
        guard let invalid = result as? InviteQrResultInvalid else { return XCTFail("Invalid のはず: \(result)") }
        XCTAssertEqual(invalid.reason, InviteQrError.notAnInvite)
    }

    func testInviteQrParserRejectsUnsupportedVersion() {
        let result = InviteQrParser.shared.parse(text: "gkx://invite?v=2&u=https%3A%2F%2Fexample")
        XCTAssertEqual((result as? InviteQrResultInvalid)?.reason, InviteQrError.unsupportedVersion)
    }

    func testAppStageWrapperReturnsReason() {
        XCTAssertEqual(AppStage().inviteQrError(for: "garbage"), .notAnInvite)
    }
}
