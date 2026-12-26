import XCTest

// Page Object 相当: 画面ごとの操作をまとめ、テスト本体は「何を確かめるか」だけを書く。
// 要素は画面側の accessibilityIdentifier(onboarding.* / unlock.* / items.* / detail.* / edit.* / history.* / sync.* / admin.*)で探す。

/// 導入ウィザード(招待 QR → パスワード → キットの保存確認)。
struct OnboardingScreen {
    let app: XCUIApplication

    var unrecoverableNotice: XCUIElement { app.element("onboarding.unrecoverableNotice") }
    var finishButton: XCUIElement { app.buttons["onboarding.finish"] }

    func waitForInviteStep() {
        app.element("onboarding.progress").wait(UIWait.slow).waitForLabel("CONTAINS", "1 / 4")
    }

    /// DEBUG の貼り付け欄に招待 QR の文字列を入れて使う。
    func useInvite(_ invite: String) {
        app.element("onboarding.debug.inviteText").replaceText(invite, in: app)
        app.buttons["onboarding.debug.inviteSubmit"].tapVisible(in: app)
        app.element("onboarding.progress").waitForLabel("CONTAINS", "2 / 4", timeout: UIWait.slow)
    }

    func submitPassword(_ password: String, displayName: String = "母", deviceName: String = "母の iPhone") {
        app.textFields["onboarding.displayName"].replaceText(displayName, in: app)
        app.textFields["onboarding.deviceName"].replaceText(deviceName, in: app)
        app.secureTextFields["onboarding.password"].replaceText(password, in: app)
        app.secureTextFields["onboarding.passwordConfirm"].replaceText(password, in: app)
        app.buttons["onboarding.passwordSubmit"].tapVisible(in: app)
        app.element("onboarding.progress").waitForLabel("CONTAINS", "3 / 4", timeout: UIWait.slow)
    }

    /// キットのシークレットキーと復旧コード(画面の表示から読む)。
    /// キットのサーバー接続 QR の文字列(DEBUG ビルドだけ要素の値に載る)。
    func readConnectQr() -> String {
        let qr = app.element("onboarding.kit.connectQr").wait()
        let value = qr.value as? String ?? ""
        XCTAssertTrue(value.hasPrefix("gkx://connect?"), "接続 QR の文字列: \(value)")
        return value
    }

    func readKit() -> (secretKey: String, recoveryCode: String) {
        (kitValue(id: "onboarding.kit.secretKey", title: "シークレットキー"), kitValue(id: "onboarding.kit.recoveryCode", title: "復旧コード"))
    }

    private func kitValue(id: String, title: String) -> String {
        // 見出しと値は 1 つの要素(ラベル = 見出し、値 = キットの値)
        let element = app.element(id).wait()
        XCTAssertEqual(element.label, title)
        return element.value as? String ?? ""
    }

    func claimSavedByOtherMeans() { app.buttons["onboarding.kit.savedOther"].tapVisible(in: app) }

    func enterKit(secretKey: String, recoveryCode: String) {
        app.textFields["onboarding.kit.enterSecretKey"].replaceText(secretKey, in: app)
        app.textFields["onboarding.kit.enterRecoveryCode"].replaceText(recoveryCode, in: app)
        XCTAssertEqual(app.textFields["onboarding.kit.enterSecretKey"].value as? String, secretKey, "入力欄の値")
        XCTAssertEqual(app.textFields["onboarding.kit.enterRecoveryCode"].value as? String, recoveryCode, "入力欄の値")
        app.buttons["onboarding.kit.confirm"].tapVisible(in: app)
    }

    func finish() {
        finishButton.tapVisible(in: app)
        ItemsScreen(app: app).list.wait(UIWait.slow, "導入の完了後に一覧が出る")
    }

    /// 招待 → パスワード → キットの保存確認 → 完了。キットの値を返す。
    @discardableResult
    func completeAll(invite: String, password: String) -> (secretKey: String, recoveryCode: String) {
        waitForInviteStep()
        useInvite(invite)
        submitPassword(password)
        let kit = readKit()
        claimSavedByOtherMeans()
        enterKit(secretKey: kit.secretKey, recoveryCode: kit.recoveryCode)
        app.element("onboarding.kit.confirmed").wait(UIWait.slow)
        finish()
        return kit
    }
}

/// 解錠画面。
struct UnlockScreen {
    let app: XCUIApplication

    var root: XCUIElement { app.element("unlock.root") }
    var error: XCUIElement { app.element("unlock.error") }

    /// ホームに戻して前面に戻す(`-gkxAutoLockSeconds 0` で背面に移った時点でロックされる)。
    func lockByBackgrounding() {
        XCUIDevice.shared.press(.home)
        app.activate()
        root.wait(UIWait.normal, "背面に移ったらロックされる")
    }

    /// SK が端末に置いてあれば SK の欄は出ない(マスターパスワードだけを入れる)。
    func unlockWithPassword(secretKey: String, password: String, enableBiometrics: Bool? = nil) {
        let usePassword = app.buttons["unlock.usePassword"]
        let passwordField = app.secureTextFields["unlock.password"]
        if !passwordField.waitForExistence(timeout: 3), usePassword.exists { usePassword.tap() }
        let secretKeyField = app.secureTextFields["unlock.secretKey"]
        if secretKeyField.waitForExistence(timeout: 1) { secretKeyField.replaceText(secretKey, in: app) }
        passwordField.replaceText(password, in: app)
        if let enableBiometrics {
            let toggle = app.switches["unlock.enableBiometrics"].wait(UIWait.normal, "生体が登録済みなら「次回から Face ID」が出る")
            if (toggle.value as? String == "1") != enableBiometrics { toggle.switches.firstMatch.exists ? toggle.switches.firstMatch.tap() : toggle.tap() }
        }
        app.buttons["unlock.submit"].tapVisible(in: app)
    }
}

/// 一覧(検索・追加・管理の入口)。
struct ItemsScreen {
    let app: XCUIApplication

    var list: XCUIElement { app.element("items.list") }

    func row(named name: String) -> XCUIElement { app.button(prefix: "items.row.", containing: name) }

    func add() -> ItemEditScreen {
        app.buttons["items.add"].wait().tap()
        return ItemEditScreen(app: app)
    }

    /// 検索欄に入力する(iOS の版で検索欄の位置が違うので、欄が無ければ検索ボタンを押して出す)。
    func search(_ text: String) {
        let field = app.searchFields.firstMatch
        if !field.waitForExistence(timeout: 3) {
            app.navigationBars.buttons.matching(NSPredicate(format: "label IN %@", ["検索", "Search"])).firstMatch.tap()
        }
        field.wait().tap()
        field.typeText(text)
    }

    func clearSearch() {
        let field = app.searchFields.firstMatch
        let clear = field.buttons.firstMatch
        if clear.exists { clear.tap() }
        let cancel = app.buttons.matching(NSPredicate(format: "label IN %@", ["キャンセル", "Cancel"])).firstMatch
        if cancel.exists { cancel.tap() }
    }

    func open(named name: String) -> ItemDetailScreen {
        row(named: name).wait().tap()
        return ItemDetailScreen(app: app)
    }

    /// 一覧の上部の「パスワード変更を促す一覧」の入口(該当が無ければ出ない)。
    var passwordReviewEntry: XCUIElement { app.buttons["items.passwordReview"] }

    /// 入口から「パスワード変更を促す一覧」を開く。
    func openPasswordReview() -> PasswordReviewScreen {
        passwordReviewEntry.wait(UIWait.normal, "個人保管庫にログインがあれば入口が出る").tap()
        app.element("passwordReview.list").wait()
        return PasswordReviewScreen(app: app)
    }

    func openAdmin() -> AdminScreen {
        app.buttons["admin.entry"].wait(UIWait.normal, "管理者には管理の入口が出る").tap()
        app.element("admin.root").wait()
        return AdminScreen(app: app)
    }

    /// 下部の同期状態バーから詳細を開く。
    func openSync() -> SyncScreen {
        app.element("sync.bar").wait().tap()
        app.element("sync.detail").wait()
        return SyncScreen(app: app)
    }
}

/// 作成・編集。
struct ItemEditScreen {
    let app: XCUIApplication

    func fillLogin(name: String, username: String, password: String, url: String) {
        app.textFields["edit.name"].wait().replaceText(name, in: app)
        app.textFields["edit.username"].replaceText(username, in: app)
        app.secureTextFields["edit.password"].replaceText(password, in: app)
        app.textFields["edit.url"].replaceText(url, in: app)
    }

    func fillSecureNote(name: String, body: String) {
        let kind = app.segmentedControls["edit.kind"].wait()
        kind.buttons["セキュアメモ"].tap()
        app.textFields["edit.name"].replaceText(name, in: app)
        app.textViews["edit.body"].exists
            ? app.textViews["edit.body"].replaceText(body, in: app)
            : app.textFields["edit.body"].replaceText(body, in: app)
    }

    /// ログインの入力のあとに、ワンタイムコードの設定キーを入れる。
    func setTotp(_ secret: String) {
        app.element("edit.totp").tapVisible(in: app)
        let field = app.textViews["edit.totp"].exists ? app.textViews["edit.totp"] : app.textFields["edit.totp"]
        field.replaceText(secret, in: app)
    }

    func fillCard(name: String, number: String, expiry: String, holder: String, code: String) {
        let kind = app.segmentedControls["edit.kind"].wait()
        kind.buttons["カード"].tap()
        app.textFields["edit.name"].replaceText(name, in: app)
        app.textFields["edit.cardNumber"].wait().replaceText(number, in: app)
        app.textFields["edit.cardExpiry"].replaceText(expiry, in: app)
        app.textFields["edit.cardHolder"].replaceText(holder, in: app)
        app.textFields["edit.cardCode"].replaceText(code, in: app)
    }

    func setCardNumber(_ number: String) { app.textFields["edit.cardNumber"].wait().replaceText(number, in: app) }

    func setPassword(_ password: String) { app.secureTextFields["edit.password"].wait().replaceText(password, in: app) }

    func save() {
        let save = app.buttons["edit.save"].wait()
        save.waitForEnabled()
        save.tap()
        save.waitForDisappearance()
    }
}

/// 詳細(伏せ字・表示の切り替え・履歴・削除)。
struct ItemDetailScreen {
    let app: XCUIApplication

    var password: XCUIElement { app.staticTexts["detail.field.password"] }
    var totpCode: XCUIElement { app.staticTexts["detail.totp.code"] }
    var cardNumber: XCUIElement { app.staticTexts["detail.field.number"] }

    func toggleReveal() { app.buttons["detail.reveal"].tapVisible(in: app) }

    func edit() -> ItemEditScreen {
        app.buttons["detail.edit"].wait().tap()
        return ItemEditScreen(app: app)
    }

    /// 履歴を開いて、版の行の数を返す(閉じてから戻る)。
    func historyVersionCount() -> Int {
        app.buttons["detail.history"].tapVisible(in: app)
        app.element("history.row.1").wait(UIWait.normal, "最初の版が履歴に出る")
        // 行の識別子は行の中の各要素にも付くので、要素の数ではなく版番号ごとの有無で数える
        let n = (1...20).filter { app.element("history.row.\($0)").exists }.count
        app.navigationBars["履歴"].buttons["閉じる"].tap()
        app.element("history.row.1").waitForDisappearance()
        return n
    }

    func delete() {
        app.buttons["detail.delete"].tapVisible(in: app)
        app.tapHittable(id: "detail.delete.confirm", orLabel: "削除")
    }
}

/// 同期の詳細。
struct SyncScreen {
    let app: XCUIApplication

    var barLabel: XCUIElement { app.staticTexts["sync.bar.label"] }
    var title: XCUIElement { app.staticTexts["sync.detail.title"] }

    func syncNow() { app.buttons["sync.syncNow"].wait().tap() }

    func back() {
        app.navigationBars.buttons.element(boundBy: 0).tap()
        app.element("sync.detail").waitForDisappearance()
    }
}

/// 管理画面(家族と端末・承認・無効化)。
struct AdminScreen {
    let app: XCUIApplication

    /// 承認待ちのメンバーを開き、指紋の一致を確かめたことにして承認する。
    func approvePending(named name: String) {
        app.element("admin.pending.section").wait(UIWait.slow, "承認待ちが先頭に出る")
        app.button(prefix: "admin.pending.row.", containing: name).wait().tap()
        app.element("admin.approval.words").wait()
        let toggle = app.switches["admin.approval.match"].wait()
        toggle.switches.firstMatch.exists ? toggle.switches.firstMatch.tap() : toggle.tap()
        app.buttons["admin.approval.approve"].waitForEnabled()
        app.buttons["admin.approval.approve"].tap()
        app.element("admin.approval.done").wait(UIWait.slow)
        app.buttons["一覧に戻る"].tap()
        app.element("admin.root").wait()
    }

    /// 端末を無効化して、案内のシートを返す。
    func revoke(deviceId: String) {
        app.element("admin.device.row.\(deviceId)").wait(UIWait.slow, "2 台目の端末が一覧に出る")
        app.buttons["admin.device.revoke.\(deviceId)"].tapVisible(in: app)
        app.tapHittable(id: "admin.revoke.confirm", orLabel: "無効化する")
        // 案内はシート(NavigationStack)で出る。シート全体の識別子は出ないので、閉じるボタンで待つ
        let close = app.buttons["admin.revoke.guidance.close"]
        if !close.waitForExistence(timeout: UIWait.slow) {
            let alert = app.alerts.firstMatch
            XCTFail("無効化のあとに案内が出ない(警告: \(alert.exists ? alert.label + " " + alert.staticTexts.allElementsBoundByIndex.map(\.label).joined(separator: " ") : "なし"))")
        }
    }
}

/// 「パスワード変更を促す一覧」(FR-011。本人の端末)。
struct PasswordReviewScreen {
    let app: XCUIApplication

    func row(named name: String) -> XCUIElement { app.button(prefix: "passwordReview.row.", containing: name) }

    var rowCount: Int { app.count(prefix: "passwordReview.row.") }

    /// 行から詳細へ進む。
    func open(named name: String) -> ItemDetailScreen {
        row(named: name).wait().tap()
        return ItemDetailScreen(app: app)
    }

    func back() { app.navigationBars.buttons.element(boundBy: 0).tap() }
}

/// DEBUG の Loopback 操作パネル(`-gkxLoopback 1` のときだけ)。
struct LoopbackPanel {
    let app: XCUIApplication

    func open() {
        app.buttons["debug.loopback.open"].wait().tap()
        app.buttons["debug.loopback.close"].wait()
    }

    func close() {
        app.buttons["debug.loopback.close"].tap()
        app.buttons["debug.loopback.close"].waitForDisappearance()
    }

    /// 合成の取り込みを届ける(パネルは自分で閉じ、確認画面が開く)。
    func deliverSampleImport() {
        open()
        app.buttons["debug.loopback.importSample"].tapVisible(in: app)
        app.buttons["debug.loopback.close"].waitForDisappearance()
    }

    /// 自動入力拡張がパスキーを登録したのと同じ状態を作る(受け渡し領域に合成の 1 件を置く)。`<件数>:<識別子>` を返す。
    func stageSamplePasskey() -> String {
        var staged = ""
        with { _ in
            app.buttons["debug.loopback.stagePasskey"].tapVisible(in: app)
            let text = app.staticTexts["debug.loopback.stagedPasskey"]
            text.waitForLabel("CONTAINS", "/")
            staged = text.label.replacingOccurrences(of: "stagedPasskey=", with: "")
        }
        return staged
    }

    /// 家族リカバリーの相手役の操作を押し、段階の印が [status] で始まるまで待つ。印を返す。
    @discardableResult
    func family(_ button: String, until status: String) -> String {
        scrollIntoView(app.buttons["debug.loopback.family.\(button)"]).tapVisible(in: app)
        let text = app.staticTexts["debug.loopback.family.status"]
        text.waitForLabel("BEGINSWITH", "family=\(status)", timeout: UIWait.slow)
        return text.label.replacingOccurrences(of: "family=", with: "")
    }

    /// 家族リカバリーの相手役が出した文字列(招待・承認者の QR)。
    func familyText(_ id: String, prefix: String) -> String {
        let text = scrollIntoView(app.staticTexts["debug.loopback.family.\(id)"])
        text.waitForLabel("BEGINSWITH", prefix)
        return text.label
    }

    /// パネルを開いて操作し、閉じる。
    func with(_ body: (LoopbackPanel) -> Void) {
        open()
        body(self)
        close()
    }

    func issueAdminInvite() -> String {
        app.buttons["debug.loopback.issueAdmin"].tap()
        let text = app.staticTexts["debug.loopback.invite"]
        text.waitForLabel("BEGINSWITH", "gkx://invite?")
        return text.label
    }

    func setOnline(_ online: Bool) {
        app.buttons[online ? "debug.loopback.goOnline" : "debug.loopback.goOffline"].tap()
        app.staticTexts["debug.loopback.onlineState"].waitForLabel("==", online ? "online" : "offline")
    }

    var itemWrites: Int {
        Int(app.staticTexts["debug.loopback.itemWrites"].wait().label.replacingOccurrences(of: "itemWrites=", with: "")) ?? -1
    }

    /// 2 台目の端末(メンバー「子」)を導入し、その端末 ID を返す。
    func enrollSecondDevice() -> String {
        app.buttons["debug.loopback.enrollSecond"].tap()
        app.staticTexts["debug.loopback.second"].waitForLabel("==", "second=enrolled", timeout: UIWait.slow)
        return app.staticTexts["debug.loopback.secondDeviceId"].label
    }

    /// 2 台目の端末にログインを 1 件作って同期し、同期状態の文言を返す。
    func addLoginOnSecondDevice() -> String {
        waitForSecondSync(after: "debug.loopback.addSecondLogin")
    }

    /// 2 台目の端末(本人)の「パスワード変更を促す一覧」(`<件数>:<名前,…>`)。
    func secondDeviceReview() -> String {
        scrollIntoView(app.buttons["debug.loopback.readSecondReview"]).tapVisible(in: app)
        let text = app.staticTexts["debug.loopback.secondReview"]
        text.waitForLabel("!=", "secondReview=")
        return text.label.replacingOccurrences(of: "secondReview=", with: "")
    }

    /// 2 台目の端末で同期し、同期状態の文言を返す。
    func syncSecondDevice() -> String {
        waitForSecondSync(after: "debug.loopback.syncSecond")
    }

    /// パネルの List は画面外の行を作らないので、要素が出るまで上へ送る。
    private func scrollIntoView(_ element: XCUIElement) -> XCUIElement {
        var tries = 0
        while !element.exists && tries < 5 {
            app.swipeUp(velocity: .slow)
            tries += 1
        }
        return element
    }

    /// ボタンを押し、2 台目の同期が終わるのを待つ(押した時点でパネルが `syncing` にするので、前の結果を完了と見誤らない)。
    private func waitForSecondSync(after button: String) -> String {
        scrollIntoView(app.buttons[button]).tapVisible(in: app)
        let text = app.staticTexts["debug.loopback.secondSync"]
        let exp = XCTNSPredicateExpectation(
            predicate: NSPredicate(format: "label BEGINSWITH 'secondSync=' AND NOT (label IN {'secondSync=', 'secondSync=syncing'})"), object: text
        )
        let result = XCTWaiter().wait(for: [exp], timeout: UIWait.slow)
        XCTAssertEqual(result, .completed, "2 台目の同期が終わらない(今: \(text.exists ? text.label : "<なし>"))")
        return text.label.replacingOccurrences(of: "secondSync=", with: "")
    }
}

/// キットの入口(新しい端末の登録・パスワードを忘れたときの復旧)。
struct KitAccessScreen {
    let app: XCUIApplication

    static func open(_ app: XCUIApplication, recover: Bool) -> KitAccessScreen {
        app.buttons[recover ? "onboarding.kitAccess.recover" : "onboarding.kitAccess.newDevice"].tapVisible(in: app)
        app.element("kitAccess.title").wait()
        return KitAccessScreen(app: app)
    }

    func useConnectQr(_ qr: String) {
        app.element("kitAccess.debug.qrText").replaceText(qr, in: app)
        app.buttons["kitAccess.debug.qrSubmit"].tapVisible(in: app)
        app.element("kitAccess.serverHost").wait()
    }

    func fill(secretKey: String, recoveryCode: String?, password: String, deviceName: String) {
        app.textFields["kitAccess.secretKey"].replaceText(secretKey, in: app)
        if let recoveryCode { app.textFields["kitAccess.recoveryCode"].replaceText(recoveryCode, in: app) }
        app.textFields["kitAccess.deviceName"].replaceText(deviceName, in: app)
        app.secureTextFields["kitAccess.password"].replaceText(password, in: app)
        if recoveryCode != nil { app.secureTextFields["kitAccess.passwordConfirm"].replaceText(password, in: app) }
    }

    func submit() {
        let button = app.buttons["kitAccess.submit"]
        button.waitForEnabled()
        button.tapVisible(in: app)
    }
}
