import XCTest

/// T135(FR-028 #3): 管理者がアプリを開くと、サーバーのセルフチェックの異常が一覧の「管理」の入口と管理画面に出る。
/// 模擬サーバーの結果は DEBUG の起動引数 `-gkxSelfCheck bad` で入れる(異常 1 件 = Tailscale)。
final class AdminHealthUITests: XCTestCase {
    private let password = "correct horse battery staple"
    private var app: XCUIApplication!

    override func setUpWithError() throws {
        continueAfterFailure = false
        if SimulatorBiometrics.isSimulator { SimulatorBiometrics.setEnrolled(false) }
        app = AppLauncher.launch(.loopback, extra: ["-gkxSelfCheck", "bad"])
    }

    override func tearDownWithError() throws {
        app?.terminate()
    }

    func testAdminSeesServerProblemOnTheEntryAndInTheAdminScreen() {
        var invite = ""
        LoopbackPanel(app: app).with { invite = $0.issueAdminInvite() }
        _ = OnboardingScreen(app: app).completeAll(invite: invite, password: password)

        // 導入(解錠)の直後に読んだ結果が、一覧の「管理」の入口に出る
        let entry = app.buttons["admin.entry"].wait(UIWait.slow, "管理者には管理の入口が出る")
        entry.waitForLabel("CONTAINS", "サーバーの異常 1 件")

        // 管理を開くと、項目・状態・直し方が出る
        entry.tap()
        app.element("admin.health.warning").wait(UIWait.slow, "管理画面の先頭に警告が出る")
        let problem = app.element("admin.health.problem.0").wait()
        problem.waitForLabel("CONTAINS", "Tailscale の接続")
        problem.waitForLabel("CONTAINS", "直し方")
    }
}
