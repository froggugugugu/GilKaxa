import XCTest

/// XCUITest の共通部品(T55)。固定の sleep は使わず、要素の出現・ラベルの変化を `waitForExistence` / 述語の期待で待つ。
enum UIWait {
    /// 画面の切り替え・ボタンの出現の既定の待ち時間。
    static let normal: TimeInterval = 15
    /// 導入(鍵の生成・KDF・通信)や実サーバーの往復を含む操作。
    static let slow: TimeInterval = 60
}

/// 起動の形。Loopback(通信なし)か、実サーバー(データだけ新しくする)か。
enum LaunchMode {
    case loopback
    case realServer
}

enum AppLauncher {
    /// 毎回新しいデータディレクトリで起動する(前のテストのデータを持ち込まない)。
    /// `-gkxAutoLockSeconds 0`: 背面に移ったらすぐロックする(解錠のシナリオでロックを再現する。DEBUG の口が設定に書く)。
    /// [extra] は、そのシナリオだけの DEBUG の起動引数(例: `-gkxSelfCheck bad`)。
    /// [setupGuide] が false(既定)なら、導入の直後の案内を出さない(`-gkxSkipSetupGuide 1`。案内のシナリオだけ true にする)。
    static func launch(_ mode: LaunchMode, extra: [String] = [], setupGuide: Bool = false) -> XCUIApplication {
        let app = XCUIApplication()
        var args = ["-AppleLanguages", "(ja)", "-AppleLocale", "ja_JP", "-gkxAutoLockSeconds", "0"]
        switch mode {
        case .loopback: args += ["-gkxLoopback", "1"]
        case .realServer: args += ["-gkxFreshData", "1"]
        }
        if !setupGuide { args += ["-gkxSkipSetupGuide", "1"] }
        app.launchArguments = args + extra
        app.launch()
        return app
    }
}

extension XCUIApplication {
    /// 種類を問わず、accessibilityIdentifier で要素を探す。
    func element(_ id: String) -> XCUIElement { descendants(matching: .any).matching(identifier: id).firstMatch }

    /// ラベルに [text] を含む要素(種類を問わない)。
    func element(containing text: String) -> XCUIElement {
        descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS %@", text)).firstMatch
    }

    /// identifier が [prefix] で始まり、ラベルに [text] を含むボタン。
    func button(prefix: String, containing text: String) -> XCUIElement {
        buttons.matching(NSPredicate(format: "identifier BEGINSWITH %@ AND label CONTAINS %@", prefix, text)).firstMatch
    }

    /// 確認ダイアログのボタンを押す。iOS の版によってボタンの写しが複数(見えないものを含む)出るので、押せるものを選ぶ。
    func tapHittable(id: String, orLabel label: String, file: StaticString = #filePath, line: UInt = #line) {
        let byId = buttons.matching(identifier: id)
        let byLabel = buttons.matching(NSPredicate(format: "label == %@", label))
        byId.firstMatch.wait(UIWait.normal, "確認のボタン", file: file, line: line)
        let candidates = byId.allElementsBoundByIndex + byLabel.allElementsBoundByIndex.reversed()
        guard let target = candidates.first(where: { $0.exists && $0.isHittable }) else {
            return XCTFail("押せる「\(label)」が無い", file: file, line: line)
        }
        target.tap()
    }

    func count(prefix: String) -> Int {
        descendants(matching: .any).matching(NSPredicate(format: "identifier BEGINSWITH %@", prefix)).count
    }
}

extension XCUIElement {
    /// 出現を待って返す。出なければその場で失敗させる。
    @discardableResult
    func wait(_ timeout: TimeInterval = UIWait.normal, _ message: String = "", file: StaticString = #filePath, line: UInt = #line) -> XCUIElement {
        XCTAssertTrue(waitForExistence(timeout: timeout), "出現しない: \(self) \(message)", file: file, line: line)
        return self
    }

    /// 消えるのを待つ。
    func waitForDisappearance(_ timeout: TimeInterval = UIWait.normal, file: StaticString = #filePath, line: UInt = #line) {
        let exp = XCTNSPredicateExpectation(predicate: NSPredicate(format: "exists == false"), object: self)
        XCTAssertEqual(XCTWaiter().wait(for: [exp], timeout: timeout), .completed, "消えない: \(self)", file: file, line: line)
    }

    /// ラベルが条件を満たすまで待つ。
    func waitForLabel(_ format: String, _ arg: String, timeout: TimeInterval = UIWait.normal, file: StaticString = #filePath, line: UInt = #line) {
        let exp = XCTNSPredicateExpectation(predicate: NSPredicate(format: "label \(format) %@", arg), object: self)
        let r = XCTWaiter().wait(for: [exp], timeout: timeout)
        XCTAssertEqual(r, .completed, "ラベルが「\(format) \(arg)」にならない(今: \(exists ? label : "<なし>"))", file: file, line: line)
    }

    /// 有効になるのを待つ。
    func waitForEnabled(_ timeout: TimeInterval = UIWait.normal, file: StaticString = #filePath, line: UInt = #line) {
        let exp = XCTNSPredicateExpectation(predicate: NSPredicate(format: "enabled == true"), object: self)
        XCTAssertEqual(XCTWaiter().wait(for: [exp], timeout: timeout), .completed, "有効にならない: \(self)", file: file, line: line)
    }

    /// キーボードなどに隠れていたら画面を上へ送ってから押す。
    func tapVisible(in app: XCUIApplication, file: StaticString = #filePath, line: UInt = #line) {
        // Form / List は画面の外の行を作らないので、要素ができるまで下へスクロールする
        var scrolls = 0
        while !waitForExistence(timeout: scrolls == 0 ? 2 : 1) && scrolls < 6 {
            app.swipeUp(velocity: .slow)
            scrolls += 1
        }
        wait(UIWait.normal, file: file, line: line)
        var tries = 0
        while !isHittable && tries < 5 {
            app.swipeUp(velocity: .slow)
            tries += 1
        }
        tap()
    }

    /// 欄を押して、キーボードの入力先になるまで待つ(ならなければ押し直す)。
    /// 起動した直後のシミュレータでは、押しても入力先にならないことがあり、そのまま打つと
    /// 「Neither element nor any descendant has keyboard focus」で落ちる(CI の最初のテストで起きた)。
    func focus(in app: XCUIApplication) {
        tapVisible(in: app)
        var tries = 0
        while !waitForKeyboardFocus(timeout: 2) && tries < 4 {
            tap()
            tries += 1
        }
    }

    private func waitForKeyboardFocus(timeout: TimeInterval) -> Bool {
        let deadline = Date().addingTimeInterval(timeout)
        repeat {
            if (value(forKey: "hasKeyboardFocus") as? Bool) == true { return true }
            RunLoop.current.run(until: Date().addingTimeInterval(0.2))
        } while Date() < deadline
        return false
    }

    /// 欄を選んで入力する(既存の文字は消す)。
    func replaceText(_ text: String, in app: XCUIApplication) {
        focus(in: app)
        // 押した位置にカーソルが入るので、右端を押して末尾から消す(欄の幅に収まる短い文字列が前提。
        // 長い文字列を入れ直す箇所は、画面の「やり直す」で欄を空にしてから入れる)
        for _ in 0..<3 {
            guard let current = value as? String, !current.isEmpty, current != placeholderValue else { break }
            coordinate(withNormalizedOffset: CGVector(dx: 0.99, dy: 0.5)).tap()
            typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: current.count))
        }
        typeText(text)
    }
}
