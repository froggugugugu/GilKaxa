import XCTest
@testable import GilKaxa

/// Chrome へのホストの登録(T214。ADR-025 (b))。書くのは一時ディレクトリだけ(利用者の Chrome のフォルダには触れない)。
@MainActor
final class ChromeSetupTests: XCTestCase {
    private let extensionId = "abcdefghijklmnopabcdefghijklmnop"
    private var root: URL!
    private var chrome: URL { root.appendingPathComponent("Google/Chrome", isDirectory: true) }
    private var hosts: URL { chrome.appendingPathComponent("NativeMessagingHosts", isDirectory: true) }
    private var file: URL { hosts.appendingPathComponent("app.gilkaxa.host.json") }
    private let helper = URL(fileURLWithPath: "/Applications/GilKaxa.app/Contents/Helpers/GilKaxaNativeHost.app/Contents/MacOS/GilKaxaNativeHost")

    override func setUp() async throws {
        root = URL(fileURLWithPath: NSTemporaryDirectory()).appendingPathComponent("gkx-chrome-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: chrome, withIntermediateDirectories: true)
    }

    override func tearDown() async throws {
        try? FileManager.default.removeItem(at: root)
    }

    private var registration: ChromeHostRegistration { ChromeHostRegistration(extensionId: extensionId, helperExecutable: helper) }

    private func written() throws -> NSDictionary {
        try XCTUnwrap(JSONSerialization.jsonObject(with: Data(contentsOf: file)) as? NSDictionary)
    }

    func testRegisterWritesTheManifestAndUnregisterRemovesIt() throws {
        XCTAssertEqual(registration.status(inChosenFolder: chrome), .notRegistered)
        try registration.register(inChosenFolder: chrome)
        XCTAssertEqual(try written(), [
            "name": "app.gilkaxa.host", "description": "GilKaxa", "type": "stdio",
            "path": helper.path,
            "allowed_origins": ["chrome-extension://\(extensionId)/"],
        ])
        XCTAssertTrue(helper.path.hasPrefix("/"), "絶対パス")
        XCTAssertEqual(registration.status(inChosenFolder: chrome), .registered)
        XCTAssertEqual(try FileManager.default.contentsOfDirectory(atPath: hosts.path), ["app.gilkaxa.host.json"], "書くのは 1 つだけ")

        try registration.unregister(inChosenFolder: chrome)
        XCTAssertFalse(FileManager.default.fileExists(atPath: file.path))
        XCTAssertTrue(FileManager.default.fileExists(atPath: hosts.path), "フォルダは残す")
        try registration.unregister(inChosenFolder: chrome) // 無ければ何もしない
    }

    /// ダウンロードしたまま開いたアプリ(App Translocation の一時的な場所)では、その場所をマニフェストに書かない。
    func testRegisterIsRefusedWhileTheAppRunsFromAppTranslocation() async throws {
        let moved = URL(fileURLWithPath: "/private/var/folders/ab/cd/T/AppTranslocation/8F1E2D3C-0000-4000-8000-000000000001/d/GilKaxa.app/Contents/Helpers/GilKaxaNativeHost.app/Contents/MacOS/GilKaxaNativeHost")
        let translocated = ChromeHostRegistration(extensionId: extensionId, helperExecutable: moved)
        XCTAssertTrue(translocated.isTranslocated)
        XCTAssertFalse(registration.isTranslocated)
        XCTAssertThrowsError(try translocated.register(inChosenFolder: chrome)) { XCTAssertEqual($0 as? ChromeHostError, .translocated) }
        XCTAssertFalse(FileManager.default.fileExists(atPath: file.path), "何も書かない")

        let chosen = chrome
        let model = ChromeSetupModel(registration: translocated, enabled: true) { chosen }
        await model.register()
        XCTAssertEqual(model.notice, .failed(.translocated))
        XCTAssertFalse(FileManager.default.fileExists(atPath: file.path))
    }

    func testChoosingTheHostsFolderItselfWorksToo() throws {
        try FileManager.default.createDirectory(at: hosts, withIntermediateDirectories: true)
        try registration.register(inChosenFolder: hosts)
        XCTAssertEqual(registration.status(inChosenFolder: chrome), .registered)
        XCTAssertFalse(FileManager.default.fileExists(atPath: hosts.appendingPathComponent("NativeMessagingHosts").path))
    }

    func testOnlyAChromeFolderIsAccepted() throws {
        for name in ["Google", "Google/Chrome Beta", "BraveSoftware/Brave-Browser", "Chromium", "Chrome"] {
            let other = root.appendingPathComponent(name, isDirectory: true)
            try FileManager.default.createDirectory(at: other, withIntermediateDirectories: true)
            XCTAssertThrowsError(try registration.register(inChosenFolder: other), name) { XCTAssertEqual($0 as? ChromeHostError, .notChromeFolder) }
            XCTAssertThrowsError(try registration.unregister(inChosenFolder: other), name) { XCTAssertEqual($0 as? ChromeHostError, .notChromeFolder) }
        }
        let all = FileManager.default.enumerator(at: root, includingPropertiesForKeys: nil)?.compactMap { ($0 as? URL)?.lastPathComponent } ?? []
        XCTAssertFalse(all.contains("app.gilkaxa.host.json"), "どこにも書いていない")
    }

    func testAFileThatIsNotOursIsNeitherOverwrittenNorDeleted() throws {
        try FileManager.default.createDirectory(at: hosts, withIntermediateDirectories: true)
        for foreign in [Data(#"{"name":"com.example.other","path":"/x"}"#.utf8), Data("not json".utf8)] {
            try foreign.write(to: file)
            XCTAssertEqual(registration.status(inChosenFolder: chrome), .foreign)
            XCTAssertThrowsError(try registration.register(inChosenFolder: chrome)) { XCTAssertEqual($0 as? ChromeHostError, .foreignFile) }
            XCTAssertThrowsError(try registration.unregister(inChosenFolder: chrome)) { XCTAssertEqual($0 as? ChromeHostError, .foreignFile) }
            XCTAssertEqual(try Data(contentsOf: file), foreign)
        }
    }

    func testAnOlderManifestOfOursIsReplaced() throws {
        let old = ChromeHostRegistration(extensionId: extensionId, helperExecutable: URL(fileURLWithPath: "/Users/x/Downloads/GilKaxa.app/Contents/Helpers/GilKaxaNativeHost.app/Contents/MacOS/GilKaxaNativeHost"))
        try old.register(inChosenFolder: chrome)
        XCTAssertEqual(registration.status(inChosenFolder: chrome), .outdated, "アプリの置き場が変わった")
        try registration.register(inChosenFolder: chrome)
        XCTAssertEqual(try written()["path"] as? String, helper.path)
        XCTAssertEqual(registration.status(inChosenFolder: chrome), .registered)
    }

    func testWithoutAnExtensionIdOrHelperNothingIsRegistered() throws {
        for broken in [
            ChromeHostRegistration(extensionId: nil, helperExecutable: helper),
            ChromeHostRegistration(extensionId: "", helperExecutable: helper),
            ChromeHostRegistration(extensionId: "ABCDEFGHIJKLMNOPABCDEFGHIJKLMNOP", helperExecutable: helper),
            ChromeHostRegistration(extensionId: extensionId, helperExecutable: nil),
        ] {
            XCTAssertFalse(broken.isAvailable)
            XCTAssertThrowsError(try broken.register(inChosenFolder: chrome)) { XCTAssertEqual($0 as? ChromeHostError, .unavailable) }
        }
        XCTAssertFalse(FileManager.default.fileExists(atPath: file.path))
    }

    func testTheBundledRegistrationUsesTheHelpersExtensionIdWhichIsNotSetYet() {
        // 拡張 ID は `GKX_CHROME_EXTENSION_ID` の 1 か所(ヘルパーの Info.plist)。いまは空なので、登録できない
        let bundled = ChromeHostRegistration.bundled()
        XCTAssertNil(bundled.extensionId)
        XCTAssertFalse(bundled.isAvailable)
        XCTAssertEqual(bundled.helperExecutable?.path, Bundle.main.bundleURL.appendingPathComponent("Contents/Helpers/GilKaxaNativeHost.app/Contents/MacOS/GilKaxaNativeHost").path)
    }

    // MARK: 画面の状態

    func testModelRegistersAndUnregistersInTheFolderTheUserChose() async throws {
        var asked = 0
        let model = ChromeSetupModel(registration: registration, enabled: true) { asked += 1; return self.chrome }
        XCTAssertTrue(model.isAvailable)
        await model.register()
        XCTAssertEqual(model.notice, .registered)
        XCTAssertTrue(FileManager.default.fileExists(atPath: file.path))
        await model.unregister()
        XCTAssertEqual(model.notice, .unregistered)
        XCTAssertFalse(FileManager.default.fileExists(atPath: file.path))
        await model.unregister()
        XCTAssertEqual(model.notice, .nothingToUnregister)
        XCTAssertEqual(asked, 3, "毎回、利用者がフォルダを選ぶ")
    }

    func testModelWritesNothingWhenTheUserClosesThePickerOrPicksAnotherFolder() async throws {
        let closed = ChromeSetupModel(registration: registration, enabled: true) { nil }
        await closed.register()
        XCTAssertNil(closed.notice)
        let wrong = ChromeSetupModel(registration: registration, enabled: true) { self.root }
        await wrong.register()
        XCTAssertEqual(wrong.notice, .failed(.notChromeFolder))
        XCTAssertFalse(FileManager.default.fileExists(atPath: hosts.path))
    }

    func testDisabledModelNeverAsksForAFolder() async {
        // 署名なしのビルド・テストのホスト・拡張 ID が未定
        var asked = 0
        for model in [
            ChromeSetupModel(registration: registration, enabled: false) { asked += 1; return self.chrome },
            ChromeSetupModel(registration: ChromeHostRegistration(extensionId: nil, helperExecutable: helper), enabled: true) { asked += 1; return self.chrome },
        ] {
            XCTAssertFalse(model.isAvailable)
            await model.register()
            await model.unregister()
            XCTAssertEqual(model.notice, .failed(.unavailable))
        }
        XCTAssertEqual(asked, 0)
        XCTAssertFalse(FileManager.default.fileExists(atPath: file.path))
    }
}
