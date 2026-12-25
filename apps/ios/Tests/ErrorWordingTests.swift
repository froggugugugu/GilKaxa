import GkxApp
import XCTest
@testable import GilKaxa

/// 共通部が足した失敗の種類を、既定の「予期しないエラー」に落とさず文言へ写す。
@MainActor
final class ErrorWordingTests: XCTestCase {
    /// 端末鍵の保管先(Keychain)が使えない(署名なしの Mac など)。落ちずに、導入の画面に理由が出る。
    func testDeviceKeyUnavailableIsExplainedDuringOnboarding() {
        let failure = OnboardingMapper.failure(OnboardingErrorDeviceKeyUnavailable.shared as OnboardingError)
        XCTAssertEqual(failure, .deviceKeyUnavailable)
        XCTAssertEqual(failure.title, "鍵を保存できません")
        XCTAssertTrue(failure.message.contains("この端末に鍵を保存できません"))
        XCTAssertEqual(failure.kitMessage, failure.message)
    }

    func testRejectedChangeReasonsFromDeleteConflicts() {
        func text(_ reason: String) -> String {
            RejectedChangeModel(id: 1, kind: .put, itemId: "i", reason: reason, attempts: 1, createdAt: Date(timeIntervalSince1970: 0)).reasonText
        }
        XCTAssertEqual(text("deleted_on_server"), "サーバーで削除済みのアイテムです。再送すると復活します")
        XCTAssertEqual(text("edited_on_server"), "別の端末で編集されたため、削除しませんでした。再送すると削除します")
        XCTAssertTrue(text("something_new").contains("something_new"), "知らない理由はコードを添えて出す")
    }
}
