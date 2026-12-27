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

    // MARK: 3a. 共有の保管庫へ移すときの確認(T123。FR-021)

    func testMovingToASharedVaultAsksFirstAndCancelKeepsItPersonal() {
        onboardAsAdmin()
        let items = ItemsScreen(app: app)
        let edit = items.add()
        edit.fillLogin(name: "銀行", username: "hanako", password: "s3cret", url: "https://bank.example")
        edit.save()
        items.row(named: "銀行").wait()

        // 共有の保管庫を作る(一覧の「保管庫」のメニュー → 保管庫を管理 → 作成)
        app.buttons["items.menu"].wait().tap()
        app.buttons["保管庫を管理"].wait().tap()
        app.buttons["vaults.create"].wait().tap()
        // 色とアイコンを選ぶ(FR-021)。選ぶ前は「指定なし」が選択中で、選ぶと見本と選択中の印が変わる
        app.textFields["vaults.create.name"].wait()
        XCTAssertEqual(app.element("vaults.create.preview").wait().label, "見本: 色 指定なし、アイコン 指定なし")
        XCTAssertTrue(app.buttons["vaults.create.color.none"].wait().isSelected, "選ばなければ指定なし")
        let green = app.buttons["vaults.create.color.green"].wait()
        XCTAssertEqual(green.label, "緑", "選択肢に名前が付く")
        green.tap()
        app.buttons["vaults.create.icon.home"].tapVisible(in: app)
        XCTAssertTrue(app.buttons["vaults.create.color.green"].isSelected)
        XCTAssertFalse(app.buttons["vaults.create.color.none"].isSelected)
        app.element("vaults.create.preview").waitForLabel("==", "見本: 色 緑、アイコン 家")
        app.element("vaults.create.look.footer").waitForLabel("CONTAINS", "作成の後からは変えられません")
        app.textFields["vaults.create.name"].tapVisible(in: app)
        app.typeText("家族")
        app.buttons["vaults.create.confirm"].waitForEnabled()
        app.buttons["vaults.create.confirm"].tap()
        let made = app.button(prefix: "vaults.row.", containing: "家族").wait(UIWait.slow, "共有の保管庫が一覧に出る")
        XCTAssertEqual(made.value as? String, "green/home", "選んだ色とアイコンが、作った保管庫に付く")
        app.navigationBars.buttons.element(boundBy: 0).tap()

        // 新しいアイテムは個人にある。移す前に確認が出て、取り消すと移らない
        _ = items.open(named: "銀行")
        let vaultRow = app.element("detail.vault").wait()
        vaultRow.waitForLabel("==", "保管庫: 個人")
        app.buttons["detail.move"].tapVisible(in: app)
        let destination = app.button(prefix: "move.to.", containing: "家族")
        destination.wait().tap()
        XCTAssertEqual(app.element("move.confirm.title").wait().label, "「家族」へ移しますか?")
        XCTAssertTrue(app.element("move.confirm.audience").wait().label.contains("あなただけの保管庫"), "見える人の案内が出る")
        app.buttons["move.cancel"].tap()
        XCTAssertTrue(destination.exists, "取り消すと、移す先を選ぶ画面に戻る")
        app.navigationBars.buttons["キャンセル"].wait().tap()
        app.element("detail.vault").wait().waitForLabel("==", "保管庫: 個人")

        // 承認すると移り、一覧に共有の印が付く
        app.buttons["detail.move"].tapVisible(in: app)
        destination.wait().tap()
        app.element("move.confirm.title").wait()
        app.buttons["move.confirm"].tapVisible(in: app)
        items.list.wait()
        items.row(named: "銀行").wait()
        XCTAssertEqual(app.count(prefix: "items.row."), 1, "移したあとも 1 件(元は削除、移動先に 1 件)")
        XCTAssertEqual(app.count(prefix: "items.badge.shared."), 1)
        _ = items.open(named: "銀行")
        app.element("detail.vault").wait().waitForLabel("==", "保管庫: 家族")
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

    /// 家族の削除(FR-022): 管理者には削除のボタンが出ず、子は名前を出した確認の後にだけ削除され、「削除済み」になる。
    func testAdminRemovesAFamilyMemberAfterConfirmingTheName() {
        onboardAsAdmin()
        let items = ItemsScreen(app: app)
        let panel = LoopbackPanel(app: app)
        items.list.wait()
        var secondId = ""
        panel.with { secondId = $0.enrollSecondDevice() }
        XCTAssertFalse(secondId.isEmpty)
        let admin = items.openAdmin()
        admin.approvePending(named: "子")

        // 家族の節: 削除のボタンは 1 つだけ(子)。管理者(自分)には出ない
        // (確認の中のボタンにも同じ識別子が付くので、文言でも絞る)
        let removeButtons = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH %@ AND label == %@", "admin.family.remove.", "家族から削除"))
        let remove = removeButtons.firstMatch
        remove.tapVisible(in: app)
        XCTAssertEqual(removeButtons.count, 1)
        // 確認には相手の名前が出る。キャンセルでは削除しない
        app.element(containing: "「子」を家族から削除しますか?").wait(UIWait.normal, "名前を出した確認")
        app.element(containing: "取り消せません").wait()
        app.tapHittable(id: "admin.family.remove.confirm", orLabel: "「子」を削除")

        app.element("admin.family.removed").wait(UIWait.slow, "削除の結果が出る")
        app.element("admin.family.removed.hint").wait(UIWait.normal, "共有の保管庫のパスワードの変更を案内する")
        remove.waitForDisappearance(UIWait.slow)
        // 結果と案内のぶん、削除した人の行は画面の下へ出る(List は画面の外の行を作らない)
        app.swipeUp()
        app.element(containing: "家族から削除済み").wait(UIWait.slow, "一覧で「削除済み」になる")

        // 削除された人の端末は同期できない
        var secondSync = ""
        panel.with { secondSync = $0.syncSecondDevice() }
        XCTAssertNotEqual(secondSync, "同期済み", "削除された人の端末は同期できない: \(secondSync)")
    }

    /// 共有の保管庫の「パスワード変更を促す一覧」(FR-022): メンバーを外すと、その保管庫に前からあったログインが一覧に出て、
    /// パスワードを変えると消える。
    func testRemovingAMemberFromASharedVaultListsItsLoginsUntilThePasswordChanges() {
        onboardAsAdmin()
        let items = ItemsScreen(app: app)
        let panel = LoopbackPanel(app: app)
        items.list.wait()
        var secondId = ""
        panel.with { secondId = $0.enrollSecondDevice() }
        XCTAssertFalse(secondId.isEmpty)
        let admin = items.openAdmin()
        admin.approvePending(named: "子")
        app.navigationBars["管理"].buttons.element(boundBy: 0).tap()

        let edit = items.add()
        edit.fillLogin(name: "家族の銀行", username: "hanako", password: "first-pw", url: "https://bank.example")
        edit.save()

        // 共有の保管庫を作り、子を足す
        func openFamilyVault() {
            app.buttons["items.menu"].wait().tap()
            app.buttons["保管庫を管理"].wait().tap()
            app.button(prefix: "vaults.row.", containing: "家族").wait(UIWait.slow).tap()
            app.element("vault.members").wait(UIWait.slow)
        }
        func backToItems() {
            app.navigationBars.buttons.element(boundBy: 0).tap()
            app.element("vaults.list").wait()
            app.navigationBars.buttons.element(boundBy: 0).tap()
            items.list.wait()
        }
        app.buttons["items.menu"].wait().tap()
        app.buttons["保管庫を管理"].wait().tap()
        app.buttons["vaults.create"].wait().tap()
        app.textFields["vaults.create.name"].wait().tap()
        app.typeText("家族")
        app.buttons["vaults.create.confirm"].waitForEnabled()
        app.buttons["vaults.create.confirm"].tap()
        app.button(prefix: "vaults.row.", containing: "家族").wait(UIWait.slow).tap()
        app.buttons["vault.addMember"].wait(UIWait.slow).tap()
        app.buttons["子"].wait(UIWait.slow).tap()
        app.buttons["vault.add.confirm"].waitForEnabled()
        app.buttons["vault.add.confirm"].tap()
        app.element(containing: "メンバー(2 人)").wait(UIWait.slow, "子がメンバーに入る")
        backToItems()

        // ログインを共有の保管庫へ移す。メンバーが外れる前は、入口は出ない
        _ = items.open(named: "家族の銀行")
        app.buttons["detail.move"].tapVisible(in: app)
        app.button(prefix: "move.to.", containing: "家族").wait().tap()
        app.element("move.confirm.title").wait()
        app.buttons["move.confirm"].tapVisible(in: app)
        items.list.wait()
        items.row(named: "家族の銀行").wait()
        XCTAssertEqual(app.count(prefix: "items.vaultReview."), 0, "メンバーが外れる前は出さない")

        // 子を外す → 保管庫の画面と、アイテムの一覧の上に入口が出る
        openFamilyVault()
        XCTAssertFalse(app.element("vault.passwordReview").exists)
        app.button(prefix: "vault.member.", containing: "子").wait().tap()
        app.buttons["保管庫から外す"].wait().tap()
        app.tapHittable(id: "vault.member.remove.confirm", orLabel: "外す")
        app.element(containing: "メンバー(1 人)").wait(UIWait.slow, "子が外れる")
        app.element("vault.passwordReview").wait(UIWait.slow, "保管庫の画面に入口が出る")
        backToItems()
        let entry = app.button(prefix: "items.vaultReview.", containing: "「家族」の")
        entry.wait(UIWait.slow, "一覧の上に、保管庫ごとの入口が出る")
        XCTAssertTrue(entry.label.contains("1 件"), entry.label)
        entry.tap()

        // 一覧にはその保管庫のログインが出る。詳細でパスワードを変えると消える
        app.element("vaultReview.list").wait()
        let row = app.button(prefix: "vaultReview.row.", containing: "家族の銀行")
        row.wait(UIWait.slow).tap()
        let editing = ItemDetailScreen(app: app).edit()
        editing.setPassword("second-pw")
        editing.save()
        app.navigationBars.buttons.element(boundBy: 0).tap()
        app.element("vaultReview.list").wait()
        row.waitForDisappearance(UIWait.slow)
        app.navigationBars.buttons.element(boundBy: 0).tap()
        items.list.wait()
        entry.waitForDisappearance(UIWait.slow)
        items.row(named: "家族の銀行").wait()
    }

    // MARK: 家族リカバリー(T129)

    /// 承認者にサーバーの管理者を選ぶと注意が出る(選べる)。別の端末が始めた復旧は、本人の端末の知らせから止められ、48 時間が過ぎても完了できない。
    func testChoosingTheServerAdminAsApproverWarnsAndTheMemberCanStopARecovery() {
        let panel = LoopbackPanel(app: app)
        var invite = ""
        panel.with {
            $0.family("father", until: "father")
            invite = $0.familyText("invite", prefix: "gkx://invite?")
        }
        // 父(管理者)の本物の招待で、この端末を「子」として導入する
        let onboarding = OnboardingScreen(app: app)
        onboarding.waitForInviteStep()
        onboarding.useInvite(invite)
        onboarding.submitPassword(password, displayName: "子", deviceName: "子の iPhone")
        let kit = onboarding.readKit()
        onboarding.claimSavedByOtherMeans()
        onboarding.enterKit(secretKey: kit.secretKey, recoveryCode: kit.recoveryCode)
        app.element("onboarding.kit.confirmed").wait(UIWait.slow)
        onboarding.finish()
        panel.with { $0.family("approveMember", until: "approved") }

        // 設定: 選べるのは父(サーバーの管理者)。選ぶと「異なる人にしてください」が出るが、設定はできる
        app.buttons["items.menu"].wait().tap()
        app.buttons["items.menu.familyRecovery"].wait().tap()
        app.element("recovery.current.none").wait(UIWait.slow)
        app.buttons["父(サーバーの管理者)"].tapVisible(in: app)
        XCTAssertTrue(app.element("recovery.adminWarning").wait().label.contains("異なる人にしてください"))
        app.secureTextFields["recovery.password"].replaceText(password, in: app)
        app.buttons["recovery.submit"].tapVisible(in: app)
        app.element("recovery.current.approver").wait(UIWait.slow)
        XCTAssertTrue(app.element("recovery.current.adminWarning").wait().label.contains("異なる人にしてください"))

        // 別の端末がこの人の復旧を始め、父が承認する → どの画面でも上に知らせが出て、止められる
        panel.with { $0.family("recoverMain", until: "requested") }
        let alert = app.element("recovery.alert").wait(UIWait.slow)
        XCTAssertTrue(alert.label.contains("あと 4"), "残り時間: \(alert.label)")
        XCTAssertTrue(alert.label.contains("承認者: 父"), alert.label)
        app.buttons["recovery.alert.stop"].tap()
        app.tapHittable(id: "recovery.alert.stop.confirm", orLabel: "止める")
        alert.waitForDisappearance(UIWait.slow)

        // 止めた復旧は、48 時間が過ぎても完了できない
        var result = ""
        panel.with { result = $0.family("finishOther", until: "finish=") }
        XCTAssertEqual(result, "finish=notAvailableYet")
    }

    /// 新しい端末: 承認者の QR → 復旧の QR と照合の語 → 承認から 48 時間は完了できない → 過ぎたら新しいパスワードで完了し、新しいキットを保存するまで進めない。
    func testFamilyRecoveryOnANewDeviceWaits48HoursThenSavesANewKit() {
        let panel = LoopbackPanel(app: app)
        var connectQr = ""
        panel.with {
            $0.family("stage", until: "staged")
            connectQr = $0.familyText("connectQr", prefix: "gkx://connect?")
        }
        let entry = app.buttons["onboarding.familyRecovery"]
        entry.tapVisible(in: app)
        app.element("recovery.new.debug.qrText").replaceText(connectQr, in: app)
        app.buttons["recovery.new.debug.qrSubmit"].tapVisible(in: app)
        app.element("recovery.new.qr").wait(UIWait.slow)
        let words = app.element("recovery.words").wait().label
        XCTAssertTrue(words.hasPrefix("照合の語: "), words)

        // 閉じても、始めた復旧は残る(続きから)。父が承認する
        app.buttons["recovery.new.close"].tap()
        entry.wait().waitForLabel("CONTAINS", "続き")
        panel.with { $0.family("approvePending", until: "approvedPending") }

        // 48 時間が過ぎる前は完了できない
        func tryFinish() {
            entry.tapVisible(in: app)
            XCTAssertEqual(app.element("recovery.words").wait().label, words, "開き直しても同じ照合の語")
            app.secureTextFields["recovery.new.password"].replaceText("brand new password 1", in: app)
            app.secureTextFields["recovery.new.passwordConfirm"].replaceText("brand new password 1", in: app)
            app.buttons["recovery.new.finish"].tapVisible(in: app)
        }
        tryFinish()
        XCTAssertTrue(app.element("recovery.error.message").wait(UIWait.slow).label.contains("48 時間"))
        app.buttons["recovery.error.dismiss"].tapVisible(in: app)
        app.buttons["recovery.new.close"].tap()

        panel.with { $0.family("advance", until: "advanced") }
        tryFinish()

        // 完了: 新しいキットの保存を確認するまで、一覧へ進めない
        app.element("recovery.kit.note").wait(UIWait.slow)
        XCTAssertFalse(ItemsScreen(app: app).list.exists)
        let onboarding = OnboardingScreen(app: app)
        let kit = onboarding.readKit()
        XCTAssertFalse(kit.secretKey.isEmpty)
        onboarding.claimSavedByOtherMeans()
        onboarding.enterKit(secretKey: kit.secretKey, recoveryCode: kit.recoveryCode)
        app.element("onboarding.kit.confirmed").wait(UIWait.slow)
        XCTAssertEqual(onboarding.finishButton.label, "保存を確認して閉じる")
        onboarding.finish()
    }

    /// 承認者: 復旧の QR → 本人の名前と照合の語 →「本人が目の前に居て、語が同じ」を入れるまで承認できない → 承認すると待機が始まる。
    func testApproverChecksTheWordsBeforeApprovingARecovery() {
        onboardAsAdmin()
        let panel = LoopbackPanel(app: app)
        var recoveryQr = ""
        panel.with {
            $0.family("needsHelp", until: "needsHelp")
            recoveryQr = $0.familyText("recoveryQr", prefix: "gkx://")
        }
        app.buttons["items.menu"].wait().tap()
        app.buttons["items.menu.familyRecovery"].wait().tap()
        app.buttons["recovery.help.approve"].tapVisible(in: app)
        app.element("recovery.approve.debug.qrText").replaceText(recoveryQr, in: app)
        app.buttons["recovery.approve.debug.qrSubmit"].tapVisible(in: app)

        XCTAssertTrue(app.element("recovery.approve.member").wait(UIWait.slow).label.contains("子"))
        XCTAssertTrue(app.element("recovery.words").wait().label.hasPrefix("照合の語: "))
        let submit = app.buttons["recovery.approve.submit"]
        XCTAssertFalse(submit.wait().isEnabled, "見比べたと答えるまで承認できない")
        app.switches["recovery.approve.confirmed"].tapVisible(in: app)
        if !submit.isEnabled { app.switches["recovery.approve.confirmed"].switches.firstMatch.tap() } // 行の中央を押しても切り替わらない版がある
        submit.waitForEnabled()
        submit.tapVisible(in: app)
        app.element("recovery.approve.done").wait(UIWait.slow)
        app.buttons["recovery.approve.close"].tap()
        // 設定の画面に、進んでいる復旧が出る(承認者は止められる)
        XCTAssertTrue(app.element(containing: "子の復旧(承認者: ").wait(UIWait.slow).exists)
    }

    // MARK: ゴミ箱(FR-025)

    /// 削除したアイテムはゴミ箱に出て、戻すと一覧に戻る。
    /// 取り消せる完了が 1 件だけのとき、取り消した後に「復旧を取り消しました」が出る(帯ごと画面が消えない)。見本の口で確かめる。
    func testUndoingTheOnlyRecoveryShowsTheDoneScreen() {
        let app = AppLauncher.launch(.loopback, extra: ["-gkxDemoItems", "1", "-gkxPhase", "unlocked", "-gkxDemoRecovery", "undoOne"])
        app.buttons["recovery.undo.open"].wait(UIWait.slow).tap()
        app.secureTextFields["recovery.undo.password"].replaceText("old-password-for-demo", in: app)
        app.buttons["recovery.undo.submit"].tapVisible(in: app)
        app.element("recovery.undo.done").wait(UIWait.slow)
        app.buttons["recovery.undo.close"].tap()
        app.element("recovery.undo").waitForDisappearance(UIWait.slow)
    }

    /// 履歴の版を選んで戻す(T132): 前の版を「新しい版として保存」すると、内容が戻り、履歴は 1 版増える。
    func testRestoringAnOlderVersionFromTheHistorySavesItAsANewVersion() {
        onboardAsAdmin()
        let items = ItemsScreen(app: app)
        let edit = items.add()
        edit.fillLogin(name: "銀行", username: "hanako", password: "first-pw", url: "https://bank.example")
        edit.save()
        let detail = items.open(named: "銀行")
        let editing = detail.edit()
        editing.setPassword("second-pw")
        editing.save()
        detail.password.wait()
        detail.toggleReveal()
        detail.password.waitForLabel("==", "second-pw")

        app.buttons["detail.history"].tapVisible(in: app)
        app.element("history.row.2").wait(UIWait.normal, "編集の版が履歴に出る")
        XCTAssertFalse(app.buttons["history.restore.2"].exists, "いまの版には、戻すボタンを出さない")
        app.buttons["history.restore.1"].tapVisible(in: app)
        app.tapHittable(id: "history.restore.confirm", orLabel: "保存")
        app.element("history.row.3").wait(UIWait.slow, "戻した内容が新しい版として残る")
        app.navigationBars["履歴"].buttons["閉じる"].tap()
        app.element("history.row.1").waitForDisappearance()
        detail.password.waitForLabel("==", "first-pw")
        XCTAssertEqual(detail.historyVersionCount(), 3, "前の版も、戻す前の版も残る")
    }

    func testDeletedItemGoesToTheTrashAndCanBeRestored() {
        onboardAsAdmin()
        let items = ItemsScreen(app: app)
        let edit = items.add()
        edit.fillLogin(name: "捨てる銀行", username: "hanako", password: "pw-1", url: "https://bank.example")
        edit.save()
        items.open(named: "捨てる銀行").delete()
        items.row(named: "捨てる銀行").waitForDisappearance()

        app.buttons["items.menu"].wait().tap()
        app.buttons["items.menu.trash"].wait().tap()
        let row = app.descendants(matching: .any).matching(NSPredicate(format: "identifier BEGINSWITH 'trash.remaining.'")).firstMatch
        // 日数は端末の時計で数える。Loopback の模擬サーバーの時計は端末とずれているので、数は確かめない(数え方は単体テスト)
        XCTAssertTrue(row.wait(UIWait.slow).label.hasSuffix("日でゴミ箱から消えます"), row.label)
        let restore = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH 'trash.restore.'")).firstMatch
        restore.tap()
        XCTAssertTrue(app.element("trash.restored").wait().label.contains("捨てる銀行"))
        restore.waitForDisappearance()
        app.navigationBars.buttons.element(boundBy: 0).tap()
        items.row(named: "捨てる銀行").wait(UIWait.slow)
    }

    // MARK: タグと検索(FR-026)

    /// 詳細でタグを付ける → 一覧のメニューでタグで絞る → タグでも検索に当たる。
    func testTagAnItemThenFilterByTagAndSearchByTag() {
        onboardAsAdmin()
        let items = ItemsScreen(app: app)
        var edit = items.add()
        edit.fillLogin(name: "タグの銀行", username: "hanako", password: "pw-1", url: "https://bank.example")
        edit.save()
        edit = items.add()
        edit.fillLogin(name: "タグなしの通販", username: "taro", password: "pw-2", url: "https://shop.example")
        edit.save()

        _ = items.open(named: "タグの銀行")
        app.buttons["detail.tags.edit"].tapVisible(in: app)
        app.textFields["tags.input"].replaceText("お金/銀行", in: app)
        app.buttons["tags.save"].tap()
        app.element("detail.tag.お金/銀行").wait(UIWait.slow, "付けたタグが詳細に出る")
        app.navigationBars.buttons.element(boundBy: 0).tap()

        // メニューの「タグ」で絞る(上のタグを選ぶと、下のタグが付いたものも出る)
        app.buttons["items.menu"].wait().tap()
        app.buttons["タグ"].wait().tap()
        app.buttons["お金(1)"].wait().tap()
        items.row(named: "タグの銀行").wait()
        XCTAssertFalse(items.row(named: "タグなしの通販").exists, "タグの無いアイテムは出ない")

        app.buttons["items.menu"].tap()
        app.buttons["タグ"].wait().tap()
        app.buttons["すべてのタグ"].wait().tap()
        items.row(named: "タグなしの通販").wait()

        // タグも検索の対象
        items.search("お金")
        items.row(named: "タグの銀行").wait()
        XCTAssertFalse(items.row(named: "タグなしの通販").exists)
        items.clearSearch()
    }

    // MARK: 編集の衝突(FR-024)

    /// 2 台で同じアイテム(共有の保管庫)を別々に編集 → 一覧の上に入口が 1 件 → 違う項目の名前だけが出る → この端末の編集を残す。
    func testConflictingEditsOnTwoDevicesAreListedAndOneIsKept() {
        let panel = LoopbackPanel(app: app)
        var invite = ""
        panel.with {
            $0.family("father", until: "father")
            invite = $0.familyText("invite", prefix: "gkx://invite?")
        }
        let onboarding = OnboardingScreen(app: app)
        onboarding.waitForInviteStep()
        onboarding.useInvite(invite)
        onboarding.submitPassword(password, displayName: "子", deviceName: "子の iPhone")
        let kit = onboarding.readKit()
        onboarding.claimSavedByOtherMeans()
        onboarding.enterKit(secretKey: kit.secretKey, recoveryCode: kit.recoveryCode)
        app.element("onboarding.kit.confirmed").wait(UIWait.slow)
        onboarding.finish()
        panel.with {
            $0.family("approveMember", until: "approved")
            $0.family("sharedLogin", until: "sharedReady")
        }
        let items = ItemsScreen(app: app)
        items.row(named: "衝突の銀行").wait(UIWait.slow, "父が共有の保管庫に入れたアイテムが届く")

        // オフラインのまま、この端末で編集する(未送信)
        panel.with { $0.setOnline(false) }
        let edit = items.open(named: "衝突の銀行").edit()
        edit.setPassword("from-the-second-device")
        edit.save()
        app.navigationBars.buttons.element(boundBy: 0).tap()

        // 父が先に同じアイテムを編集して送る → この端末の編集は衝突の写しになる
        panel.with { $0.family("fatherEdit", until: "fatherEdited") }
        let entry = app.buttons["items.conflicts"]
        XCTAssertTrue(entry.wait(UIWait.slow).label.contains("1 件"), entry.label)
        entry.tap()

        let diff = app.descendants(matching: .any).matching(NSPredicate(format: "identifier BEGINSWITH 'conflict.diff.'")).firstMatch
        XCTAssertEqual(diff.wait().label, "違う項目: パスワード")
        XCTAssertFalse(app.element(containing: "from-the-").exists, "秘密の値は出さない")
        let keepCopy = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH 'conflict.keepCopy.'")).firstMatch
        keepCopy.tapVisible(in: app)
        keepCopy.waitForDisappearance()
        app.navigationBars.buttons.element(boundBy: 0).tap()
        entry.waitForDisappearance(UIWait.slow)

        // 残したのは、この端末の編集
        let detail = items.open(named: "衝突の銀行")
        detail.toggleReveal()
        XCTAssertEqual(detail.password.wait().label, "from-the-second-device")
    }

    // MARK: 導入の後半の案内(FR-031)

    /// 承認待ちで導入を終える → 案内が出る(承認者はまだ選べない。自動入力が次の段)→ あとで → 承認された後の解錠で、一覧の上に承認者の入口。
    func testSetupGuideAfterOnboardingAndApproverReminderOnceApproved() {
        app.terminate()
        app = AppLauncher.launch(.loopback, setupGuide: true)
        let panel = LoopbackPanel(app: app)
        var invite = ""
        panel.with {
            $0.family("father", until: "father")
            invite = $0.familyText("invite", prefix: "gkx://invite?")
        }
        let onboarding = OnboardingScreen(app: app)
        onboarding.waitForInviteStep()
        onboarding.useInvite(invite)
        onboarding.submitPassword(password, displayName: "子", deviceName: "子の iPhone")
        let kit = onboarding.readKit()
        onboarding.claimSavedByOtherMeans()
        onboarding.enterKit(secretKey: kit.secretKey, recoveryCode: kit.recoveryCode)
        app.element("onboarding.kit.confirmed").wait(UIWait.slow)
        onboarding.finish()

        // 導入の直後の案内。承認待ちなので承認者は選べず、次の段は自動入力
        let note = app.element("setup.approver.note").wait(UIWait.slow, "導入の直後に案内が出る").label
        XCTAssertTrue(note.contains("承認を待っています"), note)
        XCTAssertFalse(app.buttons["setup.approver.choose"].exists)
        XCTAssertTrue(app.buttons["setup.autofill.open"].exists, "自動入力がオフなら、設定アプリを開く段が出る")
        app.buttons["setup.close"].tap()
        let items = ItemsScreen(app: app)
        items.list.wait()
        XCTAssertFalse(app.buttons["items.approverReminder"].exists, "選べないあいだは入口を出さない")

        // 承認待ちのあいだに家族リカバリーを開くと、失敗ではなく「承認を待っています」と出る
        app.buttons["items.menu"].wait().tap()
        app.buttons["items.menu.familyRecovery"].wait().tap()
        XCTAssertTrue(app.element("recovery.awaitingApproval").wait(UIWait.slow).label.contains("承認を待っています"))
        app.navigationBars.buttons.element(boundBy: 0).tap()
        items.list.wait()

        // 承認された後に解錠し直すと、一覧の上に入口が出て、家族リカバリーの設定へ進める
        panel.with { $0.family("approveMember", until: "approved") }
        let unlock = UnlockScreen(app: app)
        unlock.lockByBackgrounding()
        unlock.unlockWithPassword(secretKey: kit.secretKey, password: password)
        let reminder = app.buttons["items.approverReminder"]
        reminder.wait(UIWait.slow, "承認者を選べるようになったら入口が出る")
        reminder.tap()
        app.element("recovery.current.none").wait(UIWait.slow)
    }

    /// 承認済みで導入を終える(T138): 案内の次の段は「承認者を選ぶ」→ 選んで戻ると承認者は設定済みになり、次の段は自動入力へ進む。
    func testSetupGuideLetsAnApprovedMemberChooseAnApproverThenMovesOnToAutoFill() {
        app.terminate()
        app = AppLauncher.launch(.loopback, setupGuide: true)
        let panel = LoopbackPanel(app: app)
        var invite = ""
        panel.with {
            $0.family("father", until: "father")
            invite = $0.familyText("invite", prefix: "gkx://invite?")
        }
        let onboarding = OnboardingScreen(app: app)
        onboarding.waitForInviteStep()
        onboarding.useInvite(invite)
        onboarding.submitPassword(password, displayName: "子", deviceName: "子の iPhone")
        let kit = onboarding.readKit()
        onboarding.claimSavedByOtherMeans()
        onboarding.enterKit(secretKey: kit.secretKey, recoveryCode: kit.recoveryCode)
        app.element("onboarding.kit.confirmed").wait(UIWait.slow)
        // 導入を終える前に、父が承認しておく
        panel.with { $0.family("approveMember", until: "approved") }
        onboarding.finish()

        // 次の段は「承認者を選ぶ」(目立つボタン)。自動入力の段も並んでいる
        // LabeledContent は、題と値を label か value のどちらかに出す(両方を見る)
        func approverStatus(_ text: String) -> Bool {
            let found = app.descendants(matching: .any).matching(
                NSPredicate(format: "identifier == %@ AND (label CONTAINS %@ OR value CONTAINS %@)", "setup.approver.status", text, text)
            ).firstMatch
            return found.waitForExistence(timeout: UIWait.slow)
        }
        XCTAssertTrue(approverStatus("未設定"), "導入の直後に案内が出る")
        XCTAssertTrue(app.buttons["setup.autofill.open"].exists)
        app.buttons["setup.approver.choose"].wait(UIWait.slow).tap()

        // 父を選ぶ(サーバーの管理者なので注意が出るが、選べる)
        app.element("recovery.current.none").wait(UIWait.slow)
        app.buttons["父(サーバーの管理者)"].tapVisible(in: app)
        app.secureTextFields["recovery.password"].replaceText(password, in: app)
        app.buttons["recovery.submit"].tapVisible(in: app)
        app.element("recovery.current.approver").wait(UIWait.slow)
        // 戻るボタンは、案内のシートの中のナビゲーションバーのもの(後ろの一覧のバーではない)
        app.navigationBars["家族リカバリー"].buttons.element(boundBy: 0).tap()

        // 案内に戻ると、承認者は設定済み。残りは自動入力の段
        XCTAssertTrue(approverStatus("設定済み"), "承認者が設定済みになる")
        XCTAssertFalse(app.buttons["setup.approver.choose"].exists)
        XCTAssertTrue(app.buttons["setup.autofill.open"].wait().exists, "次は自動入力の段")
        XCTAssertFalse(app.element("setup.done").exists)
        app.buttons["setup.close"].tap()
        ItemsScreen(app: app).list.wait()
        XCTAssertFalse(app.buttons["items.approverReminder"].exists, "承認者を決めたら、一覧の入口は出さない")
    }
}
