import XCTest

/// T55: 通信なし(DEBUG の `-gkxLoopback 1`。プロセス内の模擬サーバーと本物の組み立て)で全シナリオを通す。
/// テストごとにアプリを起動し直し、データディレクトリと模擬サーバーを新しくする(実行順に依存しない)。
final class LoopbackUITests: XCTestCase {
    private let password = "correct horse battery staple"
    private var app: XCUIApplication!

    override func setUpWithError() throws {
        continueAfterFailure = false
        // 導入は生体が使えると Face ID の鍵を預ける。前のテストの登録状態を持ち越さないよう、未登録から始める
        if SimulatorBiometrics.isSimulator { SimulatorBiometrics.setEnrolled(false) }
        app = AppLauncher.launch(.loopback)
    }

    override func tearDownWithError() throws {
        app?.terminate()
    }

    /// 管理者として導入を終え、キットの値を返す。
    @discardableResult
    private func onboardAsAdmin() -> (secretKey: String, recoveryCode: String) {
        var invite = ""
        LoopbackPanel(app: app).with { invite = $0.issueAdminInvite() }
        return OnboardingScreen(app: app).completeAll(invite: invite, password: password)
    }

    // MARK: 1. 導入ウィザード

    func testOnboardingWizardRequiresKitConfirmationBeforeFinishing() {
        let onboarding = OnboardingScreen(app: app)
        onboarding.waitForInviteStep()
        onboarding.unrecoverableNotice.wait()
        XCTAssertTrue(onboarding.unrecoverableNotice.label.contains("両方をなくすと、データは復旧できません"))

        var invite = ""
        LoopbackPanel(app: app).with { invite = $0.issueAdminInvite() }
        onboarding.useInvite(invite)
        XCTAssertTrue(app.staticTexts["onboarding.serverHost"].label.contains("管理者として登録"))
        onboarding.submitPassword(password)

        // キットの段: 「両方なくすと復旧できない」を出し、保存の確認の前は完了できない
        let kit = onboarding.readKit()
        XCTAssertFalse(kit.secretKey.isEmpty)
        XCTAssertFalse(kit.recoveryCode.isEmpty)
        XCTAssertTrue(app.element("onboarding.kit.warning").wait().label.contains("両方をなくすと復旧できません"))
        onboarding.unrecoverableNotice.wait()
        XCTAssertFalse(onboarding.finishButton.exists, "保存の前は完了ボタンが無い")

        // 保存したと申告しても、キットの値を入れ直して合うまで進めない
        onboarding.claimSavedByOtherMeans()
        XCTAssertFalse(app.buttons["onboarding.kit.confirm"].isEnabled, "未入力では確認できない")
        onboarding.enterKit(secretKey: "AAAAAA-BBBBB-CCCCC-DDDDD-EEEEE-FFFFF", recoveryCode: kit.recoveryCode)
        app.element("onboarding.kit.enterSecretKey.mismatch").wait(UIWait.normal, "違うシークレットキーは一致しないと出る")
        XCTAssertFalse(onboarding.finishButton.exists, "一致するまで完了ボタンが無い")

        // 保存からやり直すと入力は空に戻り、保存の申告からやり直しになる
        app.buttons["onboarding.kit.restart"].tapVisible(in: app)
        app.buttons["onboarding.kit.savedOther"].wait()
        XCTAssertFalse(onboarding.finishButton.exists)
        onboarding.claimSavedByOtherMeans()
        onboarding.enterKit(secretKey: kit.secretKey, recoveryCode: kit.recoveryCode)
        app.element("onboarding.kit.confirmed").wait(UIWait.slow)
        onboarding.finish()
        ItemsScreen(app: app).list.wait()
        app.element("sync.bar").wait()
    }

    // MARK: 2. 解錠(パスワード + SK、Face ID の一致 / 不一致)

    func testLockThenUnlockWithPasswordAndFaceID() throws {
        let kit = onboardAsAdmin()
        let unlock = UnlockScreen(app: app)
        let items = ItemsScreen(app: app)

        // 間違ったパスワードでは解錠しない。導入で SK を端末に置いたので、SK の欄は出ない(マスターパスワードだけ)
        unlock.lockByBackgrounding()
        app.secureTextFields["unlock.password"].wait()
        XCTAssertFalse(app.secureTextFields["unlock.secretKey"].exists, "導入で SK を端末に置いたので、SK の欄は出ない")
        unlock.unlockWithPassword(secretKey: kit.secretKey, password: "wrong password")
        unlock.error.wait(UIWait.slow).waitForLabel("CONTAINS", "違います")
        XCTAssertFalse(items.list.exists)

        // パスワード + SK で解錠。生体を登録しておき、次回から Face ID を使う
        guard SimulatorBiometrics.isSimulator else { throw XCTSkip("Face ID の操作はシミュレータだけ") }
        SimulatorBiometrics.setEnrolled(true)
        unlock.unlockWithPassword(secretKey: kit.secretKey, password: password, enableBiometrics: true)
        items.list.wait(UIWait.slow, "パスワードと SK で解錠できる")

        // Face ID(一致)で解錠。ロック画面を開くと Face ID が 1 回だけ自動で出る
        unlock.lockByBackgrounding()
        app.buttons["unlock.biometric"].wait(UIWait.normal, "Face ID の鍵を預けたので Face ID のボタンが出る")
        SimulatorBiometrics.allowFaceIDIfAsked()
        // Face ID の待ち受けが始まる前に届いた顔は捨てられるので、解錠されるまで(最大 6 回)提示し直す
        SimulatorBiometrics.presentMatchingFace()
        for _ in 0..<5 where !items.list.waitForExistence(timeout: 3) { SimulatorBiometrics.presentMatchingFace() }
        items.list.wait(UIWait.slow, "一致する顔で解錠できる")

        // Face ID(不一致)では解錠せず、パスワードに切り替えられる
        unlock.lockByBackgrounding()
        app.buttons["unlock.biometric"].wait()
        SimulatorBiometrics.presentNonMatchingFace()
        for _ in 0..<5 where !unlock.error.exists && !SimulatorBiometrics.faceIDPromptCancelButton.waitForExistence(timeout: 3) {
            SimulatorBiometrics.presentNonMatchingFace()
        }
        SimulatorBiometrics.cancelFaceIDPromptIfShown()
        unlock.error.wait(UIWait.slow, "不一致・取り消しは失敗として出す").waitForLabel("CONTAINS", "Face ID")
        XCTAssertTrue(unlock.root.exists)
        XCTAssertFalse(items.list.exists, "不一致の顔では解錠しない")
        unlock.unlockWithPassword(secretKey: kit.secretKey, password: password)
        items.list.wait(UIWait.slow)
    }

    // MARK: 3. アイテムの CRUD

    func testItemCreateListSearchDetailEditHistoryDelete() {
        onboardAsAdmin()
        let items = ItemsScreen(app: app)
        XCTAssertEqual(app.count(prefix: "items.row."), 0, "導入直後は空")

        let edit = items.add()
        edit.fillLogin(name: "銀行", username: "hanako", password: "s3cret", url: "https://bank.example")
        edit.save()
        items.add().fillSecureNote(name: "Wi-Fi", body: "ルーターの裏")
        ItemEditScreen(app: app).save()
        items.row(named: "銀行").wait()
        items.row(named: "Wi-Fi").wait()

        // 検索欄はタイトルの下に常に出ていて、下端の同期の帯と重ならない(iOS 26 の下に浮かぶ検索は帯と重なって押せなかった)
        let searchField = app.searchFields.firstMatch.wait()
        let syncBar = app.element("sync.bar").wait()
        XCTAssertLessThanOrEqual(searchField.frame.maxY, syncBar.frame.minY, "検索欄が同期の帯に重なっている")
        XCTAssertLessThan(searchField.frame.midY, app.windows.firstMatch.frame.midY, "検索欄は画面の上半分(タイトルの下)にある")

        // 検索(ユーザー名)
        items.search("hanako")
        items.row(named: "Wi-Fi").waitForDisappearance()
        XCTAssertTrue(items.row(named: "銀行").exists)
        items.clearSearch()
        items.row(named: "Wi-Fi").wait()

        // 詳細: 秘密は伏せ字、切り替えで表示
        let detail = items.open(named: "銀行")
        detail.password.wait()
        XCTAssertNotEqual(detail.password.label, "s3cret", "既定は伏せ字")
        detail.toggleReveal()
        detail.password.waitForLabel("==", "s3cret")
        detail.toggleReveal()
        detail.password.waitForLabel("!=", "s3cret")

        // 編集 → 詳細に反映
        let editing = detail.edit()
        editing.setPassword("changed")
        editing.save()
        detail.password.wait()
        detail.toggleReveal()
        detail.password.waitForLabel("==", "changed")

        // 履歴: 作成と編集の 2 版
        XCTAssertEqual(detail.historyVersionCount(), 2)

        // 削除 → 一覧から消える
        detail.delete()
        items.list.wait()
        items.row(named: "銀行").waitForDisappearance()
        XCTAssertTrue(items.row(named: "Wi-Fi").exists)
    }

    // MARK: 3b. ワンタイムコードとカード(T114)

    func testTotpCodeAndCreditCardCreateEditDelete() {
        onboardAsAdmin()
        let items = ItemsScreen(app: app)

        // ログインに設定キーを入れると、詳細に 6 桁のコードと残り秒数が出る
        let edit = items.add()
        edit.fillLogin(name: "GitHub", username: "taro", password: "pw", url: "https://github.com")
        edit.setTotp("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ")
        edit.save()
        let login = items.open(named: "GitHub")
        login.totpCode.wait()
        let spoken = login.totpCode.label.replacingOccurrences(of: " ", with: "")
        XCTAssertEqual(spoken.count, 6, "6 桁のコード")
        XCTAssertTrue(spoken.allSatisfy(\.isNumber))
        XCTAssertTrue(app.element("detail.totp.remaining").exists)
        XCTAssertFalse(app.element("detail.field.totp").exists, "設定の文字列は出さない")
        // 編集で別の項目を変えても、コードは残る
        let relogin = login.edit()
        relogin.setPassword("pw2")
        relogin.save()
        login.totpCode.wait()
        app.navigationBars.buttons.element(boundBy: 0).tap()

        // カード: 作成 → 伏せ字(下 4 桁)→ 表示 → 編集 → 削除
        items.add().fillCard(name: "メインのカード", number: "4111 1111 1111 1111", expiry: "07/31", holder: "TARO YAMADA", code: "123")
        XCTAssertFalse(app.element("edit.cardNumberWarning").exists)
        ItemEditScreen(app: app).save()
        let card = items.open(named: "メインのカード")
        card.cardNumber.wait()
        XCTAssertEqual(card.cardNumber.label, "•••• 1111", "既定は下 4 桁だけ")
        XCTAssertEqual(app.staticTexts["detail.field.expiry"].label, "07/31")
        card.toggleReveal()
        card.cardNumber.waitForLabel("==", "4111 1111 1111 1111")
        card.toggleReveal()

        let editing = card.edit()
        editing.setCardNumber("5555 5555 5555 4445") // 末尾を 1 つ変えた番号(検査に合わない)
        app.element("edit.cardNumberWarning").wait(UIWait.normal, "入力の誤りの警告が出る")
        editing.setCardNumber("5555 5555 5555 4444")
        app.element("edit.cardNumberWarning").waitForDisappearance()
        editing.save()
        card.cardNumber.waitForLabel("==", "•••• 4444")
        XCTAssertEqual(card.historyVersionCount(), 2)

        card.delete()
        items.list.wait()
        items.row(named: "メインのカード").waitForDisappearance()
        XCTAssertTrue(items.row(named: "GitHub").exists)
    }

    // MARK: 3d. 拡張で作ったパスキーの取り込み(T119。合成の値)

    /// 拡張が受け渡し領域に置いたパスキーは、次の解錠の直後に保管庫のアイテムになり、繰り返しても増えない。
    /// (XCUITest は背面に移るとすぐロックする設定なので、解錠の側を通す。前面への復帰の側は Kotlin の `AutoFillPasskeyTest`)
    func testPasskeyStagedByTheExtensionIsImportedOnTheNextUnlock() {
        let kit = onboardAsAdmin()
        let items = ItemsScreen(app: app)
        let panel = LoopbackPanel(app: app)
        let unlock = UnlockScreen(app: app)
        items.list.wait()

        // 置いただけでは一覧に出ない(保管庫には書かれていない)
        XCTAssertTrue(panel.stageSamplePasskey().hasPrefix("1:"))
        XCTAssertEqual(app.count(prefix: "items.row."), 0)

        // ロック → 解錠の直後に取り込まれる(名前は RP ID)
        unlock.lockByBackgrounding()
        unlock.unlockWithPassword(secretKey: kit.secretKey, password: password)
        items.row(named: "passkey1.example").wait(UIWait.slow, "解錠の直後に取り込まれる")
        XCTAssertEqual(app.count(prefix: "items.row."), 1)

        // もう 1 件置いて、もう一度。1 件目は増えない
        XCTAssertTrue(panel.stageSamplePasskey().hasPrefix("2:"))
        unlock.lockByBackgrounding()
        unlock.unlockWithPassword(secretKey: kit.secretKey, password: password)
        items.row(named: "passkey2.example").wait(UIWait.slow)
        XCTAssertEqual(app.count(prefix: "items.row."), 2)
    }

    // MARK: 3c. 他のアプリからの取り込み(T113。合成の値)

    func testImportConfirmCancelThenApproveAndSecondImportAddsNothing() {
        onboardAsAdmin()
        let items = ItemsScreen(app: app)
        let panel = LoopbackPanel(app: app)

        // 確認画面: 件数・まとめ・取り込まないものが出る。キャンセルすると何も増えない
        panel.deliverSampleImport()
        let summary = app.element("import.summary").wait(UIWait.slow, "確認画面が開く")
        XCTAssertTrue(summary.label.contains("4 件"), summary.label)
        XCTAssertTrue(app.element("import.merged").exists, "重複をまとめた件数")
        XCTAssertTrue(app.element("import.passkeys").exists || app.staticTexts["github.com / taro"].exists, "パスキーの案内")
        app.element("import.unsupported").tapVisible(in: app)
        app.buttons["import.cancel"].tap()
        app.buttons["import.cancel"].waitForDisappearance()
        XCTAssertEqual(app.count(prefix: "items.row."), 0, "キャンセルでは何も書かない")

        // 承認: 4 件が入る(銀行は新しい方の 1 件)
        panel.deliverSampleImport()
        app.buttons["import.approve"].wait(UIWait.slow).tap()
        app.element("import.done").wait()
        app.buttons["import.cancel"].tap()
        app.buttons["import.cancel"].waitForDisappearance()
        items.row(named: "銀行").wait()
        items.row(named: "通販").wait()
        items.row(named: "Wi-Fi").wait()
        items.row(named: "予備のカード").wait()
        XCTAssertEqual(app.count(prefix: "items.row."), 4)
        let bank = items.open(named: "銀行")
        bank.toggleReveal()
        bank.password.waitForLabel("==", "new-pw")
        app.navigationBars.buttons.element(boundBy: 0).tap()

        // 同じ取り込みをもう一度: 新しく取り込むものは無い
        panel.deliverSampleImport()
        let again = app.element("import.summary").wait(UIWait.slow)
        XCTAssertTrue(again.label.contains("ありません"), again.label)
        XCTAssertTrue(app.element("import.alreadyPresent").exists)
        XCTAssertFalse(app.buttons["import.approve"].exists, "取り込むものが無ければ承認のボタンを出さない")
        app.buttons["import.cancel"].tap()
        app.buttons["import.cancel"].waitForDisappearance()
        XCTAssertEqual(app.count(prefix: "items.row."), 4)
    }

    // MARK: 4. オフラインの編集 → 復帰後の同期

    func testOfflineEditIsSentAfterReconnecting() {
        onboardAsAdmin()
        let items = ItemsScreen(app: app)
        let panel = LoopbackPanel(app: app)
        var writesBefore = -1
        panel.with { p in
            writesBefore = p.itemWrites
            p.setOnline(false)
        }

        // オフラインでも作成できる(端末に残り、未送信の印が付く)
        let edit = items.add()
        edit.fillLogin(name: "オフラインで追加", username: "taro", password: "offline-pass", url: "")
        edit.save()
        items.row(named: "オフラインで追加").wait()
        XCTAssertEqual(app.count(prefix: "items.badge.pending."), 1, "未送信の印が付く")

        // 「今すぐ同期」は押さない: 保存の後の自動同期がオフラインを見つける
        let sync = items.openSync()
        sync.barLabel.waitForLabel("BEGINSWITH", "オフライン", timeout: UIWait.slow)
        sync.title.waitForLabel("==", "オフライン")
        app.element("sync.offlineNote").wait()
        sync.back()

        // 復帰 → 押さずに自動で送られる(接続の復帰の知らせ。本物の端末では NWPathMonitor、Loopback は操作パネルが知らせる)
        panel.with { $0.setOnline(true) }
        let synced = items.openSync()
        synced.barLabel.waitForLabel("==", "同期済み", timeout: UIWait.slow)
        synced.back()
        XCTAssertEqual(app.count(prefix: "items.badge.pending."), 0, "送信後は未送信の印が消える")
        panel.with { XCTAssertEqual($0.itemWrites, writesBefore + 1, "復帰後にアイテムが 1 件送られた") }
    }

    // MARK: 5. 管理者による端末の無効化

    func testAdminRevokesSecondDeviceAndSeesGuidance() {
        onboardAsAdmin()
        let items = ItemsScreen(app: app)
        let panel = LoopbackPanel(app: app)

        // 本人の端末の「パスワード変更を促す一覧」: ログインが無いうちは入口を出さない
        items.list.wait()
        XCTAssertFalse(items.passwordReviewEntry.exists, "個人保管庫にログインが無ければ入口を出さない")
        items.add().fillLogin(name: "家の銀行", username: "haha", password: "home-secret", url: "https://bank.example")
        ItemEditScreen(app: app).save()
        items.add().fillSecureNote(name: "金庫の番号", body: "1234")
        ItemEditScreen(app: app).save()
        items.row(named: "金庫の番号").wait()
        items.passwordReviewEntry.wait().waitForLabel("CONTAINS", "パスワード変更を促す一覧(1 件)")
        let review = items.openPasswordReview()
        XCTAssertEqual(review.rowCount, 1, "ログインだけを出す(セキュアメモは出さない)")
        XCTAssertFalse(app.element(containing: "home-secret").exists, "一覧にパスワードは出さない")
        let detail = review.open(named: "家の銀行")
        detail.password.wait(UIWait.normal, "一覧から詳細へ進める")
        review.back() // 詳細 → 一覧
        app.element("passwordReview.list").wait()
        review.back() // 一覧 → アイテム一覧
        items.list.wait()

        var secondId = ""
        panel.with { secondId = $0.enrollSecondDevice() }
        XCTAssertFalse(secondId.isEmpty)

        let admin = items.openAdmin()
        admin.approvePending(named: "子")
        // 承認のあと、2 台目(子の端末)の個人保管庫にログインを 1 件作っておく
        var added = ""
        panel.with { added = $0.addLoginOnSecondDevice() }
        XCTAssertEqual(added, "同期済み", "承認のあと 2 台目は書き込んで同期できる")
        admin.revoke(deviceId: secondId)
        app.staticTexts["admin.revoke.guidance.prompt"].wait().waitForLabel("CONTAINS", "子さん")
        app.element("admin.revoke.guidance.notice").wait()
        app.element(containing: "暗号化されたデータは消せません").wait(UIWait.normal, "端末内のデータは消せない旨の案内")
        app.buttons["admin.revoke.guidance.close"].tap()
        app.buttons["admin.revoke.guidance.close"].waitForDisappearance()
        app.element("admin.device.row.\(secondId)").wait()
            .descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS %@", "無効化済み")).firstMatch
            .wait(UIWait.slow, "一覧の 2 台目に「無効化済み」が出る")
        XCTAssertFalse(app.buttons["admin.device.revoke.\(secondId)"].exists, "無効化済みの端末には無効化ボタンを出さない")

        // 無効化された 2 台目は同期できなくなる
        var secondSync = ""
        panel.with { secondSync = $0.syncSecondDevice() }
        // 401 device_revoked は専用の案内(時刻のずれを疑わせる「認証に失敗しました」ではない)
        XCTAssertEqual(secondSync, "この端末は無効化されました", "無効化した端末には専用の文言が出る")

        // 本人(子)の端末では、管理者の案内が指す「パスワード変更を促す一覧」に自分の個人保管庫のログインが出る。
        // 2 台目は画面を持たない(プロセス内の 2 つ目の組み立て)ので、一覧は同じ口(UnlockedVault.passwordChangeReview)で読む
        var secondReview = ""
        panel.with { secondReview = $0.secondDeviceReview() }
        XCTAssertEqual(secondReview, "1:子の銀行", "本人の端末の一覧には自分の個人保管庫のログインだけが出る")
    }
}
