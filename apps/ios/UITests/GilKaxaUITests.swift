import XCTest

/// T55 が導入ウィザード・解錠・アイテム CRUD・オフライン編集・端末無効化のシナリオを足す(空の骨格)。
/// 骨格の間はスキームで skip している(ios-test を速く保つ)。T55 で skip を外す。
/// DEBUG ビルドは起動引数 `-gkxPhase onboarding|locked|unlocked` で開始画面を選べる。
final class GilKaxaUITests: XCTestCase {
    override func setUpWithError() throws {
        continueAfterFailure = false
    }

    func testLaunchShowsOnboarding() throws {
        let app = XCUIApplication()
        app.launch()
        XCTAssertTrue(app.buttons["onboarding.finish"].waitForExistence(timeout: 5))
    }
}
