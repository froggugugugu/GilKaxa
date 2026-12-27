import XCTest

/// T55: Docker の実サーバー(gilkaxad)に対して、シナリオ 1(導入)・3(アイテムの CRUD)・4(オフライン → 復帰後の同期)と、
/// リカバリーキットでの新しい端末の登録・パスワードを忘れたときの復旧(FR-009 / FR-014。T62 の手順をアプリで通す)を通す。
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
        // 導入は生体が使えると Face ID の鍵を預ける。前のテストの登録状態を持ち越さないよう、未登録から始める
        if SimulatorBiometrics.isSimulator { SimulatorBiometrics.setEnrolled(false) }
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

    // MARK: 5. キット: 新しい端末の登録 / パスワードを忘れたときの復旧

    /// 1 台目で導入してアイテムを 1 件送り、キットの値を控えて終了する(2 台目は新しいデータディレクトリで起動する)。
    private func firstDeviceWithItem() -> (secretKey: String, recoveryCode: String, connectQr: String) {
        let onboarding = OnboardingScreen(app: app)
        onboarding.waitForInviteStep()
        onboarding.useInvite(invite)
        onboarding.submitPassword(password)
        let kit = onboarding.readKit()
        let qr = onboarding.readConnectQr()
        onboarding.claimSavedByOtherMeans()
        onboarding.enterKit(secretKey: kit.secretKey, recoveryCode: kit.recoveryCode)
        app.element("onboarding.kit.confirmed").wait(UIWait.slow)
        onboarding.finish()
        let items = ItemsScreen(app: app)
        SyncScreen(app: app).barLabel.waitForLabel("==", "同期済み", timeout: UIWait.slow)
        items.add().fillSecureNote(name: "金庫の番号", body: "1234")
        ItemEditScreen(app: app).save()
        let sync = items.openSync()
        sync.syncNow()
        sync.barLabel.waitForLabel("==", "同期済み", timeout: UIWait.slow)
        sync.back()
        app.terminate()
        return (kit.secretKey, kit.recoveryCode, qr)
    }

    func testEnrollNewDeviceWithKitAgainstRealServer() {
        let kit = firstDeviceWithItem()
        app = AppLauncher.launch(.realServer) // 新しいデータディレクトリ = 買い替えた端末
        OnboardingScreen(app: app).waitForInviteStep()
        let screen = KitAccessScreen.open(app, recover: false)
        screen.useConnectQr(kit.connectQr)
        XCTAssertTrue(app.staticTexts["kitAccess.serverHost"].label.contains("127.0.0.1"), "接続先はキットの QR のホスト")
        // パスワード違いは登録しない
        screen.fill(secretKey: kit.secretKey, recoveryCode: nil, password: "wrong password", deviceName: "新しい iPhone")
        screen.submit()
        app.element(containing: "マスターパスワードかシークレットキーが違います").wait(UIWait.slow)
        app.secureTextFields["kitAccess.password"].replaceText(password, in: app)
        screen.submit()
        // 登録すると解錠され、1 台目のアイテムが同期で届く
        ItemsScreen(app: app).row(named: "金庫の番号").wait(UIWait.slow, "1 台目のアイテムが新しい端末に届く")
    }

    func testRecoverForgottenPasswordWithKitAgainstRealServer() {
        let kit = firstDeviceWithItem()
        app = AppLauncher.launch(.realServer)
        OnboardingScreen(app: app).waitForInviteStep()
        let screen = KitAccessScreen.open(app, recover: true)
        screen.useConnectQr(kit.connectQr)
        let newPassword = "a brand new passphrase 2026"
        screen.fill(secretKey: kit.secretKey, recoveryCode: kit.recoveryCode, password: newPassword, deviceName: "復旧した iPhone")
        screen.submit()
        let items = ItemsScreen(app: app)
        items.row(named: "金庫の番号").wait(UIWait.slow, "復旧した端末に元のアイテムが届く")
        // 管理者(この家の初代)の画面に、直近の復旧が出る(FR-009)
        items.openAdmin()
        app.element("admin.root").wait()
        let row = app.element("admin.recovery.row")
        for _ in 0..<6 where !row.exists {
            XCTAssertFalse(app.staticTexts["復旧の記録はありません"].exists, "サーバーに復旧の記録が無い")
            app.swipeUp()
        }
        row.wait(UIWait.slow, "直近の復旧が管理画面に出る")
        XCTAssertTrue(row.label.contains("復旧した iPhone"), row.label)
    }
}
