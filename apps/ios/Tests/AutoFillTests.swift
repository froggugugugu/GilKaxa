import GkxApp
import LocalAuthentication
import XCTest
@testable import GilKaxa

private final class StubAutoFillVault: AutoFillVault {
    var list: [AutoFillCandidateModel] = []
    var values: [String: AutoFillValue] = [:]
    var closed = 0
    var lastSyncedAt: Date?
    var askedSites: [[String]] = []
    func candidates(for sites: [String]) -> [AutoFillCandidateModel] { askedSites.append(sites); return list }
    func value(vaultId: String, itemId: String) -> AutoFillValue? { values[vaultId + "/" + itemId] }
    func value(recordId: String) -> AutoFillValue? { values[recordId] }
    var codes: [String: String] = [:]
    func oneTimeCode(vaultId: String, itemId: String) -> String? { codes[vaultId + "/" + itemId] }
    func oneTimeCode(recordId: String) -> String? { codes[recordId] }
    func close() { closed += 1 }
}

private final class StubAutoFillBackend: AutoFillBackend {
    var results: [AutoFillUnlockResult]
    var calls = 0
    init(_ results: AutoFillUnlockResult...) { self.results = results }
    func unlock() async -> AutoFillUnlockResult {
        calls += 1
        return results.count > 1 ? results.removeFirst() : results[0]
    }
}

private final class StubAuthenticator: BiometricAuthenticating {
    var enrolled = true
    var result: BiometricAuthResult = .success
    func canEvaluate() -> Bool { enrolled }
    func domainState() -> Data? { enrolled ? Data([1]) : nil }
    func authenticate(reason: String, context: LAContext) async -> BiometricAuthResult { result }
}

private final class DictionaryStore: BiometricSecretStore {
    var items: [String: Data] = [:]
    var readOverride: BiometricSecretRead?
    func exists(account: String) -> Bool { items[account] != nil }
    func write(_ data: Data, account: String) -> Bool { items[account] = data; return true }
    func read(account: String, context: LAContext) -> BiometricSecretRead { readOverride ?? items[account].map { .data($0) } ?? .invalidated }
    func delete(account: String) { items[account] = nil }
}

/// 自動入力拡張の画面の状態(T111)。生体が通るまで候補も値も出さない。
@MainActor
final class AutoFillViewModelTests: XCTestCase {
    private func candidate(_ item: String, _ name: String, user: String = "hanako", url: String = "https://bank.example", matches: Bool, code: Bool = false) -> AutoFillCandidateModel {
        AutoFillCandidateModel(vaultId: "v", itemId: item, name: name, username: user, url: url, matchesSite: matches, hasOneTimeCode: code)
    }

    func testUnlockShowsCandidatesAndSelectionReturnsTheValue() async {
        let vault = StubAutoFillVault()
        vault.list = [candidate("1", "銀行", matches: true), candidate("2", "通販", user: "taro", url: "https://shop.example", matches: false)]
        vault.values["v/1"] = AutoFillValue(username: "hanako", password: "pw")
        let m = AutoFillViewModel(backend: StubAutoFillBackend(.unlocked(vault)))
        XCTAssertEqual(m.state, .locked)
        XCTAssertNil(m.select(vault.list[0]), "生体が通る前は値を返さない")
        await m.unlock(sites: ["https://bank.example/login"])
        XCTAssertEqual(m.state, .list)
        XCTAssertEqual(vault.askedSites, [["https://bank.example/login"]])
        XCTAssertTrue(m.syncNote.contains("まだ同期していません"))
        XCTAssertEqual(m.matching.map(\.name), ["銀行"])
        XCTAssertEqual(m.others.map(\.name), ["通販"])
        XCTAssertEqual(m.select(vault.list[0]), .password(AutoFillValue(username: "hanako", password: "pw")))
        XCTAssertNil(m.select(vault.list[1]), "開けないアイテムは値なし")
        // 検索(名前・ユーザー名・URL)
        m.query = "taro"
        XCTAssertEqual(m.filtered.map(\.name), ["通販"])
        m.query = "BANK"
        XCTAssertEqual(m.filtered.map(\.name), ["銀行"])
        m.query = "bank taro"
        XCTAssertTrue(m.filtered.isEmpty)
        // 閉じると鍵を捨て、候補も値も出さない
        m.close()
        XCTAssertEqual(vault.closed, 1)
        XCTAssertEqual(m.state, .locked)
        XCTAssertTrue(m.candidates.isEmpty)
        XCTAssertNil(m.select(vault.list[0]))
    }

    func testFailedOrCancelledBiometricsNeverReturnValues() async {
        for result in [AutoFillUnlockResult.cancelled, .failed] {
            let m = AutoFillViewModel(backend: StubAutoFillBackend(result))
            await m.unlock(sites: [])
            XCTAssertEqual(m.state, .retry)
            XCTAssertTrue(m.candidates.isEmpty)
            let v = await m.provide(recordId: "v/1", sites: [])
            XCTAssertNil(v)
        }
        let needsApp = AutoFillViewModel(backend: StubAutoFillBackend(.needsApp))
        let v = await needsApp.provide(recordId: "v/1", sites: [])
        XCTAssertNil(v)
        XCTAssertEqual(needsApp.state, .needsApp)
    }

    func testRetryAfterFailureCanUnlock() async {
        let vault = StubAutoFillVault()
        let backend = StubAutoFillBackend(.failed, .unlocked(vault))
        let m = AutoFillViewModel(backend: backend)
        await m.unlock(sites: [])
        XCTAssertEqual(m.state, .retry)
        await m.unlock(sites: [])
        XCTAssertEqual(m.state, .list)
        await m.unlock(sites: [])
        XCTAssertEqual(backend.calls, 2, "開いた後は生体を求め直さない")
    }

    /// コードの欄(FR-016): コードの設定があるログインだけを出し、返すのはコードだけ(パスワードは取り出さない)。
    func testOneTimeCodeListShowsOnlyLoginsWithCodeAndReturnsOnlyTheCode() async {
        let vault = StubAutoFillVault()
        vault.list = [candidate("1", "銀行", matches: true, code: true), candidate("2", "通販", matches: false)]
        vault.values["v/1"] = AutoFillValue(username: "hanako", password: "pw")
        vault.codes["v/1"] = "123456"
        let m = AutoFillViewModel(backend: StubAutoFillBackend(.unlocked(vault)))
        await m.unlock(sites: ["https://bank.example"], kind: .oneTimeCode)
        XCTAssertEqual(m.kind, .oneTimeCode)
        XCTAssertEqual(m.candidates.map(\.name), ["銀行"])
        XCTAssertEqual(m.select(vault.list[0]), .oneTimeCode("123456"))
        XCTAssertNil(m.select(vault.list[1]), "コードの設定が無いログインは何も返さない")
        m.close()
        XCTAssertNil(m.select(vault.list[0]))
    }

    func testProvideOneTimeCodeNeedsBiometricsAndReturnsOnlyTheRequestedCode() async {
        let vault = StubAutoFillVault()
        vault.list = [candidate("1", "銀行", matches: true, code: true)]
        vault.codes["v/1"] = "654321"
        let m = AutoFillViewModel(backend: StubAutoFillBackend(.unlocked(vault)))
        let found = await m.provide(recordId: "v/1", sites: ["https://bank.example"], kind: .oneTimeCode)
        XCTAssertEqual(found, .oneTimeCode("654321"))
        let missing = await m.provide(recordId: "v/9", sites: ["https://bank.example"], kind: .oneTimeCode)
        XCTAssertNil(missing)
        XCTAssertEqual(m.state, .list)
        for result in [AutoFillUnlockResult.cancelled, .failed, .needsApp] {
            let locked = AutoFillViewModel(backend: StubAutoFillBackend(result))
            let v = await locked.provide(recordId: "v/1", sites: [], kind: .oneTimeCode)
            XCTAssertNil(v)
        }
    }

    func testProvideReturnsOnlyTheRequestedRecord() async {
        let vault = StubAutoFillVault()
        vault.list = [candidate("1", "銀行", matches: true)]
        vault.values["v/1"] = AutoFillValue(username: "hanako", password: "pw")
        let m = AutoFillViewModel(backend: StubAutoFillBackend(.unlocked(vault)))
        let found = await m.provide(recordId: "v/1", sites: ["https://bank.example"])
        XCTAssertEqual(found, .password(AutoFillValue(username: "hanako", password: "pw")))
        // 見つからない識別子(削除された候補など): 値は返さず、一覧を見せる
        let missing = await m.provide(recordId: "v/9", sites: ["https://bank.example"])
        XCTAssertNil(missing)
        XCTAssertEqual(m.state, .list)
        XCTAssertEqual(m.candidates.count, 1)
    }
}

/// 拡張の本番の口を、本物の保管庫(Loopback で導入した置き場)と差し替えた生体の口で通す。
@MainActor
final class KotlinAutoFillBackendTests: XCTestCase {
    private var dir: URL!
    private let password = "correct horse battery staple"

    override func setUp() {
        super.setUp()
        dir = FileManager.default.temporaryDirectory.appendingPathComponent("gkx-autofill-\(UUID().uuidString)", isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    }

    override func tearDown() {
        try? FileManager.default.removeItem(at: dir)
        super.tearDown()
    }

    func testOpensTheSharedDataWithBiometricsOnlyAndNeverNeedsThePassword() async throws {
        let auth = StubAuthenticator(), store = DictionaryStore()
        let defaults = try XCTUnwrap(UserDefaults(suiteName: "gkx.test.autofill.\(UUID().uuidString)"))
        let bio = FaceIDBiometricUnlock(authenticator: auth, store: store, defaults: defaults)
        let server = LoopbackServer(serverId: LoopbackServer.companion.DEFAULT_SERVER_ID)

        // 未導入: 本体を開く案内
        let empty = KotlinAutoFillBackend(directory: { self.dir }, authenticator: auth, store: store)
        guard case .needsApp = await empty.unlock() else { return XCTFail("未導入は needsApp") }

        // 本体で導入し、パスワードの解錠で生体の口に預ける
        let runtime = try AppFactory(dataDirectory: dir.path, loopback: server, biometrics: bio).launch()
        let setup = try XCTUnwrap((runtime.currentState as? AppStateNotEnrolled)?.setup)
        let onboarding = LiveOnboardingBackend(setup: setup)
        let scan = await onboarding.scanInvite(server.issueInvite(role: "admin"))
        XCTAssertNil(scan)
        let submit = await onboarding.submitPassword(displayName: "母", deviceName: "iPhone", masterPassword: password)
        XCTAssertNil(submit)
        guard case .savingKit(let progress) = onboarding.step else { throw XCTSkip("キットの保存の段に進んでいない") }
        onboarding.markKitSaved(.printed)
        onboarding.confirmKit(secretKey: progress.kit.secretKey, recoveryCode: progress.kit.recoveryCode)
        _ = await onboarding.finish()
        let first = try XCTUnwrap((runtime.currentState as? AppStateUnlocked)?.vault)
        _ = try await first.syncNow()
        first.lock()
        let gate = try XCTUnwrap((runtime.currentState as? AppStateLocked)?.gate)
        let unlocked = try await gate.unlockWithPassword(secretKey: progress.kit.secretKey, masterPassword: password, enableBiometrics: true)
        let vault = try XCTUnwrap((unlocked as? AppResultOk<AnyObject>)?.value as? UnlockedVault)
        let items = KotlinItemsGateway(vault: vault)
        let bankId = try items.create(.login(name: "銀行", username: "hanako", password: "bank-pw", url: "https://bank.example/login"))
        _ = try items.create(.login(name: "通販", username: "hanako", password: "shop-pw", url: "https://shop.example"))
        XCTAssertEqual(vault.credentialIdentities.map(\.site).sorted(), ["https://bank.example/login", "https://shop.example"])
        let record = try XCTUnwrap(vault.credentialIdentities.first { $0.site.contains("bank") }?.recordId)
        XCTAssertTrue(record.hasSuffix("/" + bankId))
        runtime.close()
        XCTAssertEqual(store.items.count, 1, "生体の口に預かっている")

        // 拡張: 同じ置き場を、生体の口だけで開く
        let backend = KotlinAutoFillBackend(directory: { self.dir }, authenticator: auth, store: store)
        guard case .unlocked(let opened) = await backend.unlock() else { return XCTFail("生体が通れば開く") }
        let list = opened.candidates(for: ["https://www.bank.example"])
        XCTAssertEqual(list.map(\.name), ["銀行", "通販"])
        XCTAssertEqual(list.map(\.matchesSite), [true, false])
        XCTAssertNotNil(opened.lastSyncedAt, "本体が最後に同期した時刻")
        XCTAssertEqual(opened.value(recordId: record), AutoFillValue(username: "hanako", password: "bank-pw"))
        XCTAssertEqual(opened.value(vaultId: list[1].vaultId, itemId: list[1].itemId)?.password, "shop-pw")
        XCTAssertNil(opened.value(recordId: "x"))
        opened.close()
        XCTAssertNil(opened.value(recordId: record), "閉じた後は値を返さない")

        // 生体の失敗・取り消し・未登録・無効化: 値に届かない
        auth.result = .failed
        guard case .failed = await backend.unlock() else { return XCTFail("Face ID の失敗") }
        auth.result = .cancelled
        guard case .cancelled = await backend.unlock() else { return XCTFail("取り消し") }
        auth.result = .success
        store.readOverride = .failed // OS の項目のアクセス制御が通さない
        guard case .failed = await backend.unlock() else { return XCTFail("Keychain が通さない") }
        store.readOverride = .invalidated // 生体の登録が変わった
        guard case .needsApp = await backend.unlock() else { return XCTFail("無効化は本体へ") }
        store.readOverride = nil
        auth.enrolled = false
        guard case .needsApp = await backend.unlock() else { return XCTFail("生体が使えなければ本体へ") }
        auth.enrolled = true
        // 別の鍵が入っていた(置き場と合わない): 開かない
        store.items = store.items.mapValues { _ in SecretPayload.encode(personal: Data(repeating: 7, count: 32), admin: nil) }
        guard case .needsApp = await backend.unlock() else { return XCTFail("合わない鍵では開かない") }
        // 生体の口が空(本体でまだ預けていない)
        store.items = [:]
        guard case .needsApp = await backend.unlock() else { return XCTFail("預けていなければ本体へ") }
    }
}
