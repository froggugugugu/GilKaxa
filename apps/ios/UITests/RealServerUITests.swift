import XCTest

/// T55: Docker の実サーバー(gilkaxad)に対して、シナリオ 1(導入)・3(アイテムの CRUD)・4(オフライン → 復帰後の同期)を通す。
/// サーバーはテストごとに新しく起動する(ホストの操作口 `GKX_UITEST_CONTROL`。`make ios-uitest-server` が用意する)。
/// 操作口が無い(`make ios-test` など)ときは Skip する。アプリは本番の組み立て(SPKI 固定の TLS・Keychain の端末鍵)で、
/// データディレクトリだけを起動ごとに新しくする(`-gkxFreshData 1`)。
final class RealServerUITests: XCTestCase {
    private let password = "correct horse battery staple"
    private var app: XCUIApplication!
    private var control: ServerControl!
    private var invite = ""

    override func setUpWithError() throws {
        continueAfterFailure = false
        control = try ServerControl.fromEnvironment()
        invite = try control.newServer()
        app = AppLauncher.launch(.realServer)
    }

    override func tearDownWithError() throws {
        app?.terminate()
    }

    // MARK: 1. 導入ウィザード

    func testOnboardingAgainstRealServer() {
        let onboarding = OnboardingScreen(app: app)
        onboarding.waitForInviteStep()
        onboarding.unrecoverableNotice.wait()
        onboarding.useInvite(invite)
        XCTAssertTrue(app.staticTexts["onboarding.serverHost"].label.contains("127.0.0.1"), "接続先は招待 QR のホスト")
        onboarding.submitPassword(password)
        let kit = onboarding.readKit()
        XCTAssertFalse(onboarding.finishButton.exists, "保存の確認の前は完了できない")
        onboarding.claimSavedByOtherMeans()
        onboarding.enterKit(secretKey: kit.secretKey, recoveryCode: kit.recoveryCode)
        app.element("onboarding.kit.confirmed").wait(UIWait.slow)
        onboarding.finish()
        // 導入の完了で初回の同期が走り、実サーバーから個人保管庫が届く
        ItemsScreen(app: app).list.wait()
        SyncScreen(app: app).barLabel.waitForLabel("==", "同期済み", timeout: UIWait.slow)
    }

    // MARK: 3. アイテムの CRUD

    func testItemCrudAgainstRealServer() {
        OnboardingScreen(app: app).completeAll(invite: invite, password: password)
        let items = ItemsScreen(app: app)
        SyncScreen(app: app).barLabel.waitForLabel("==", "同期済み", timeout: UIWait.slow)

        let edit = items.add()
        edit.fillLogin(name: "銀行", username: "hanako", password: "s3cret", url: "https://bank.example")
        edit.save()
        items.add().fillSecureNote(name: "Wi-Fi", body: "ルーターの裏")
        ItemEditScreen(app: app).save()

        items.search("hanako")
        items.row(named: "Wi-Fi").waitForDisappearance()
        XCTAssertTrue(items.row(named: "銀行").exists)
        items.clearSearch()

        let detail = items.open(named: "銀行")
        detail.password.wait()
        XCTAssertNotEqual(detail.password.label, "s3cret")
        detail.toggleReveal()
        detail.password.waitForLabel("==", "s3cret")
        let editing = detail.edit()
        editing.setPassword("changed")
        editing.save()
        detail.password.wait()
        XCTAssertEqual(detail.historyVersionCount(), 2)
        detail.delete()
        items.row(named: "銀行").waitForDisappearance()

        // 作成・編集・削除を実サーバーへ送り、送れていない変更が残らない
        let sync = items.openSync()
        sync.syncNow()
        sync.barLabel.waitForLabel("==", "同期済み", timeout: UIWait.slow)
        sync.back()
        XCTAssertEqual(app.count(prefix: "items.badge.pending."), 0)
    }

    // MARK: 4. オフラインの編集 → 復帰後の同期

    func testOfflineEditIsSentAfterServerComesBack() throws {
        OnboardingScreen(app: app).completeAll(invite: invite, password: password)
        let items = ItemsScreen(app: app)
        SyncScreen(app: app).barLabel.waitForLabel("==", "同期済み", timeout: UIWait.slow)

        try control.stop()
        let edit = items.add()
        edit.fillLogin(name: "停止中に追加", username: "taro", password: "offline-pass", url: "")
        edit.save()
        items.row(named: "停止中に追加").wait()
        XCTAssertEqual(app.count(prefix: "items.badge.pending."), 1, "未送信の印が付く")

        var sync = items.openSync()
        sync.syncNow()
        sync.barLabel.waitForLabel("BEGINSWITH", "オフライン", timeout: UIWait.slow)
        sync.back()

        try control.start()
        sync = items.openSync()
        sync.syncNow()
        sync.barLabel.waitForLabel("==", "同期済み", timeout: UIWait.slow)
        sync.back()
        XCTAssertEqual(app.count(prefix: "items.badge.pending."), 0, "復帰後の同期で送られた")
    }
}
