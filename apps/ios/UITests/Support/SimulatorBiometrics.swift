import notify
import XCTest

/// シミュレータの Face ID を操作する(T55)。シミュレータの「Features > Face ID」メニューと同じ Darwin 通知を、
/// テストの実行プロセス(同じシミュレータの中で動く)から送る。実機では効かない(実機の Face ID は T62 で確かめる)。
///
/// - 登録: `com.apple.BiometricKit.enrollmentChanged` の状態を 1(登録済み)/ 0(未登録)にして通知する
/// - 認証: 顔の提示 `com.apple.BiometricKit_Sim.pearl.match`(一致)/ `.pearl.nomatch`(不一致)
enum SimulatorBiometrics {
    static var isSimulator: Bool {
        #if targetEnvironment(simulator)
        return true
        #else
        return false
        #endif
    }

    static func setEnrolled(_ enrolled: Bool) {
        var token: Int32 = 0
        notify_register_check("com.apple.BiometricKit.enrollmentChanged", &token)
        notify_set_state(token, enrolled ? 1 : 0)
        notify_post("com.apple.BiometricKit.enrollmentChanged")
        notify_cancel(token)
    }

    static func presentMatchingFace() { post("com.apple.BiometricKit_Sim.pearl.match") }

    static func presentNonMatchingFace() { post("com.apple.BiometricKit_Sim.pearl.nomatch") }

    private static func post(_ name: String) {
        let status = notify_post(name)
        XCTAssertEqual(status, UInt32(NOTIFY_STATUS_OK), "notify_post \(name)")
    }

    /// Face ID の利用許可(初回だけ出るシステムの確認)が出ていれば許可する。
    static func allowFaceIDIfAsked(timeout: TimeInterval = 3) {
        let springboard = XCUIApplication(bundleIdentifier: "com.apple.springboard")
        let allow = springboard.buttons.matching(NSPredicate(format: "label IN %@", ["OK", "許可", "Allow"])).firstMatch
        if allow.waitForExistence(timeout: timeout) { allow.tap() }
    }

    /// Face ID のシステムの画面(不一致のあとの「もう一度」「キャンセル」)でキャンセルを押す。出ていなければ何もしない。
    static func cancelFaceIDPromptIfShown(timeout: TimeInterval = 5) {
        let cancel = faceIDPromptCancelButton
        if cancel.waitForExistence(timeout: timeout) { cancel.tap() }
    }

    /// 不一致のあとに出るシステムの画面の「キャンセル」。
    static var faceIDPromptCancelButton: XCUIElement {
        XCUIApplication(bundleIdentifier: "com.apple.springboard")
            .buttons.matching(NSPredicate(format: "label IN %@", ["キャンセル", "Cancel"])).firstMatch
    }
}
