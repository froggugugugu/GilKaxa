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
    var passkeyList: [PasskeyCandidateModel] = []
    var assertions: [String: PasskeyAssertionValue] = [:]
    var askedPasskeys: [PasskeyRequest] = []
    func passkeyCandidates(relyingParty: String, allowed: [Data]) -> [PasskeyCandidateModel] {
        askedPasskeys.append(PasskeyRequest(relyingParty: relyingParty, clientDataHash: Data(), allowedCredentialIds: allowed))
        return passkeyList
    }
    func passkeyAssertion(recordId: String, request: PasskeyRequest) -> PasskeyAssertionValue? { assertions[recordId] }
    var registrationResult: PasskeySaveResult = .failed
    var registrations: [PasskeyRegistrationRequest] = []
    func registerPasskey(_ request: PasskeyRegistrationRequest) -> PasskeySaveResult { registrations.append(request); return registrationResult }
    func planSaveLogin(_ request: SaveLoginRequestModel) -> SaveLoginPlanModel { .invalid }
    func saveNewLogin(_ request: SaveLoginRequestModel) -> SaveLoginResult { .failed }
    func saveLoginUpdate(recordId: String, password: String) -> SaveLoginResult { .failed }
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
    /// 生体の確認が出ているあいだに起きること(テストが取り下げを差し込む)。
    var whileAsking: (() -> Void)?
    var asked = 0
    func authenticate(reason: String, context: LAContext) async -> BiometricAuthResult {
        asked += 1
        whileAsking?()
        return result
    }
}

private final class DictionaryStore: BiometricSecretStore {
    var items: [String: Data] = [:]
    var readOverride: BiometricSecretRead?
    var reads = 0
    func exists(account: String) -> Bool { items[account] != nil }
    func write(_ data: Data, account: String) -> Bool { items[account] = data; return true }
    func read(account: String, context: LAContext) -> BiometricSecretRead {
        reads += 1
        return readOverride ?? items[account].map { .data($0) } ?? .invalidated
    }
    func delete(account: String) { items[account] = nil }
}

/// 取り下げの印(`AutoFillUnlockCancellation`)。
final class AutoFillUnlockCancellationTests: XCTestCase {
    func testCancelRunsThePendingWorkOnceAndRefusesLaterUnlocks() {
        let c = AutoFillUnlockCancellation()
        var closed = 0
        XCTAssertTrue(c.begin { closed += 1 })
        XCTAssertFalse(c.isCancelled)
        c.cancel()
        c.cancel()
        XCTAssertEqual(closed, 1, "生体の確認を閉じるのは 1 回")
        XCTAssertTrue(c.isCancelled)
        XCTAssertFalse(c.begin { closed += 1 }, "取り下げた後は始めない")
        XCTAssertEqual(closed, 1)
    }

    func testAfterTheUnlockEndedCancelDoesNotTouchTheOldPrompt() {
        let c = AutoFillUnlockCancellation()
        var closed = 0
        XCTAssertTrue(c.begin { closed += 1 })
        c.end()
        c.cancel()
        XCTAssertEqual(closed, 0)
        XCTAssertTrue(c.isCancelled)
    }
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

/// 拡張のパスキーの利用(T119。FR-017)。生体が通るまで候補も署名も出さない。
@MainActor
final class AutoFillPasskeyViewModelTests: XCTestCase {
    private let request = PasskeyRequest(relyingParty: "example.com", clientDataHash: Data(repeating: 9, count: 32), allowedCredentialIds: [Data([1])])
    private let p1 = PasskeyCandidateModel(recordId: "v/1", name: "example.com", username: "hanako", relyingParty: "example.com")
    private let p2 = PasskeyCandidateModel(recordId: "v/2", name: "仕事用", username: "taro", relyingParty: "example.com")
    private func assertion(_ id: UInt8) -> PasskeyAssertionValue {
        PasskeyAssertionValue(userHandle: Data([id]), relyingParty: "example.com", signature: Data([0x30, id]), clientDataHash: Data(repeating: 9, count: 32), authenticatorData: Data([id]), credentialId: Data([id]))
    }

    func testListShowsPasskeysOfTheSiteNextToLoginsAndSelectionReturnsTheAssertion() async {
        let vault = StubAutoFillVault()
        vault.list = [AutoFillCandidateModel(vaultId: "v", itemId: "9", name: "銀行", username: "hanako", url: "https://example.com", matchesSite: true)]
        vault.passkeyList = [p1, p2]
        vault.assertions["v/1"] = assertion(1)
        let m = AutoFillViewModel(backend: StubAutoFillBackend(.unlocked(vault)))
        XCTAssertNil(m.select(passkey: p1), "生体が通る前は署名しない")
        await m.unlock(sites: ["https://example.com"], passkey: request)
        XCTAssertEqual(m.state, .list)
        XCTAssertEqual(vault.askedPasskeys.map(\.relyingParty), ["example.com"], "サイトは OS が渡した RP ID のまま")
        XCTAssertEqual(vault.askedPasskeys.first?.allowedCredentialIds, [Data([1])])
        XCTAssertEqual(m.passkeys, [p1, p2])
        XCTAssertEqual(m.matching.map(\.name), ["銀行"], "ログインも並ぶ")
        XCTAssertEqual(m.select(passkey: p1), .passkeyAssertion(assertion(1)))
        XCTAssertNil(m.select(passkey: p2), "署名できないパスキーは何も返さない")
        m.query = "仕事"
        XCTAssertEqual(m.filteredPasskeys, [p2])
        m.query = "EXAMPLE hanako"
        XCTAssertEqual(m.filteredPasskeys, [p1])
        m.close()
        XCTAssertTrue(m.passkeys.isEmpty)
        XCTAssertNil(m.select(passkey: p1), "閉じた後は署名しない")
    }

    func testWithoutAPasskeyRequestNoPasskeysAreListed() async {
        let vault = StubAutoFillVault()
        vault.passkeyList = [p1]
        vault.assertions["v/1"] = assertion(1)
        let m = AutoFillViewModel(backend: StubAutoFillBackend(.unlocked(vault)))
        await m.unlock(sites: ["https://example.com"])
        XCTAssertTrue(m.passkeys.isEmpty)
        XCTAssertTrue(vault.askedPasskeys.isEmpty)
        XCTAssertNil(m.select(passkey: p1))
    }

    func testProvidePasskeyNeedsBiometricsAndReturnsOnlyTheRequestedAssertion() async {
        let vault = StubAutoFillVault()
        vault.list = [AutoFillCandidateModel(vaultId: "v", itemId: "9", name: "銀行", username: "hanako", url: "https://example.com", matchesSite: true)]
        vault.passkeyList = [p1]
        vault.assertions["v/1"] = assertion(1)
        let m = AutoFillViewModel(backend: StubAutoFillBackend(.unlocked(vault)))
        let out = await m.providePasskey(recordId: "v/1", request: request)
        XCTAssertEqual(out, .passkeyAssertion(assertion(1)))
        XCTAssertTrue(m.candidates.isEmpty, "パスキーの依頼にログインは並べない")
        XCTAssertNil(m.select(vault.list[0]))

        // 見つからない(削除された候補など)・識別子が無い: 何も返さず、そのサイトのパスキーの一覧へ
        for missing in ["v/404", nil] as [String?] {
            let m2 = AutoFillViewModel(backend: StubAutoFillBackend(.unlocked(vault)))
            let none = await m2.providePasskey(recordId: missing, request: request)
            XCTAssertNil(none)
            XCTAssertEqual(m2.state, .list)
            XCTAssertEqual(m2.passkeys, [p1])
            XCTAssertEqual(m2.select(passkey: p1), .passkeyAssertion(assertion(1)))
        }

        // 生体が通らない・開けない: 署名に届かない
        for (result, state) in [(AutoFillUnlockResult.failed, AutoFillViewModel.State.retry), (.cancelled, .retry), (.needsApp, .needsApp)] {
            let m3 = AutoFillViewModel(backend: StubAutoFillBackend(result))
            let none = await m3.providePasskey(recordId: "v/1", request: request)
            XCTAssertNil(none)
            XCTAssertEqual(m3.state, state)
            XCTAssertTrue(m3.passkeys.isEmpty)
        }
    }
}

/// 拡張のパスキーの登録(T119。FR-017)。生体が通り、利用者が承認するまで作らない。
@MainActor
final class AutoFillPasskeyRegistrationViewModelTests: XCTestCase {
    private func request(es256: Bool = true, excluded: [Data] = []) -> PasskeyRegistrationRequest {
        PasskeyRegistrationRequest(relyingParty: "example.com", userName: "hanako", userHandle: Data([7]), clientDataHash: Data(repeating: 9, count: 32), supportsES256: es256, excludedCredentialIds: excluded)
    }
    private let value = PasskeyRegistrationValue(recordId: "v/1", relyingParty: "example.com", userName: "hanako", userHandle: Data([7]), clientDataHash: Data(repeating: 9, count: 32), credentialId: Data([1]), attestationObject: Data([2]))

    func testNothingIsCreatedUntilBiometricsPassAndTheUserApproves() async {
        let vault = StubAutoFillVault()
        vault.registrationResult = .registered(value)
        let m = AutoFillViewModel(backend: StubAutoFillBackend(.unlocked(vault)))
        XCTAssertNil(m.confirmRegistration(), "生体が通る前は作らない")
        await m.prepareRegistration(request())
        XCTAssertEqual(m.state, .confirmRegistration)
        XCTAssertEqual(m.registration?.relyingParty, "example.com")
        XCTAssertTrue(vault.registrations.isEmpty, "確認を出しただけでは作らない")
        XCTAssertTrue(vault.askedPasskeys.isEmpty, "除外の指定が無ければ調べない")
        XCTAssertEqual(m.confirmRegistration(), .passkeyRegistration(value))
        XCTAssertEqual(vault.registrations, [request()], "OS が渡した値のまま渡す")
        m.close()
        XCTAssertEqual(m.state, .locked)
        XCTAssertNil(m.confirmRegistration(), "閉じた後は作らない")
        XCTAssertEqual(vault.registrations.count, 1)
    }

    func testFailedBiometricsOrUnavailableDataNeverCreate() async {
        for (result, state) in [(AutoFillUnlockResult.failed, AutoFillViewModel.State.retry), (.cancelled, .retry), (.needsApp, .needsApp)] {
            let m = AutoFillViewModel(backend: StubAutoFillBackend(result))
            await m.prepareRegistration(request())
            XCTAssertEqual(m.state, state)
            XCTAssertNil(m.confirmRegistration())
        }
        // 失敗の後にもう一度試せる
        let vault = StubAutoFillVault()
        let m = AutoFillViewModel(backend: StubAutoFillBackend(.failed, .unlocked(vault)))
        await m.prepareRegistration(request())
        XCTAssertEqual(m.state, .retry)
        await m.prepareRegistration(request())
        XCTAssertEqual(m.state, .confirmRegistration)
    }

    func testUnsupportedAlgorithmIsRefusedBeforeBiometrics() async {
        let backend = StubAutoFillBackend(.unlocked(StubAutoFillVault()))
        let m = AutoFillViewModel(backend: backend)
        await m.prepareRegistration(request(es256: false))
        XCTAssertEqual(m.state, .refused(.unsupportedAlgorithm))
        XCTAssertEqual(backend.calls, 0, "作れない方式なら生体を求めない")
        XCTAssertNil(m.confirmRegistration())
    }

    func testExcludedCredentialIsRefusedWithoutCreating() async {
        // 開いた時点で分かる場合
        let vault = StubAutoFillVault()
        vault.passkeyList = [PasskeyCandidateModel(recordId: "v/1", name: "example.com", username: "hanako", relyingParty: "example.com")]
        let m = AutoFillViewModel(backend: StubAutoFillBackend(.unlocked(vault)))
        await m.prepareRegistration(request(excluded: [Data([1])]))
        XCTAssertEqual(m.state, .refused(.alreadyRegistered))
        XCTAssertEqual(vault.askedPasskeys.first?.allowedCredentialIds, [Data([1])])
        XCTAssertEqual(vault.closed, 1, "断ったら鍵を閉じる")
        XCTAssertNil(m.confirmRegistration())
        XCTAssertTrue(vault.registrations.isEmpty)

        // 作るときに Kotlin が断った場合
        let vault2 = StubAutoFillVault()
        vault2.registrationResult = .excluded
        let m2 = AutoFillViewModel(backend: StubAutoFillBackend(.unlocked(vault2)))
        await m2.prepareRegistration(request(excluded: [Data([1])]))
        XCTAssertEqual(m2.state, .confirmRegistration)
        XCTAssertNil(m2.confirmRegistration())
        XCTAssertEqual(m2.state, .refused(.alreadyRegistered))
    }

    func testUnavailableAndFailedOutcomesReturnNothing() async {
        for (result, state) in [(PasskeySaveResult.unavailable, AutoFillViewModel.State.needsApp), (.failed, .refused(.failed))] {
            let vault = StubAutoFillVault()
            vault.registrationResult = result
            let m = AutoFillViewModel(backend: StubAutoFillBackend(.unlocked(vault)))
            await m.prepareRegistration(request())
            XCTAssertNil(m.confirmRegistration(), "サイトへは何も返さない")
            XCTAssertEqual(m.state, state)
            XCTAssertEqual(vault.closed, 1)
        }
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
        // パスキー(T119): 拡張が登録したのと同じ状態(受け渡し領域に 1 件。保管庫にはまだ無い)を作っておく
        let staged = server.stageSamplePasskey(vault: vault, rpId: "example.com", userName: "hanako")
        XCTAssertTrue(vault.passkeyCredentialIdentities.isEmpty, "取り込むまでは保管庫に無い")
        XCTAssertNil(items.passkeyImportNotice(), "解錠のときの取り込みで残ったものは無い(本物の Kotlin の状態を読む)")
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

        // パスキー(T119): 受け渡し領域に置いたばかりのもの(本体がまだ取り込んでいない)を、拡張が候補に出して署名できる
        let hash = Data(repeating: 9, count: 32)
        guard case .unlocked(let forPasskey) = await backend.unlock() else { return XCTFail("生体が通れば開く") }
        let passkeys = forPasskey.passkeyCandidates(relyingParty: "example.com", allowed: [])
        XCTAssertEqual(passkeys, [PasskeyCandidateModel(recordId: staged, name: "example.com", username: "hanako", relyingParty: "example.com")])
        XCTAssertTrue(forPasskey.passkeyCandidates(relyingParty: "login.example.com", allowed: []).isEmpty, "サイトは完全一致だけ")
        XCTAssertTrue(forPasskey.passkeyCandidates(relyingParty: "example.com", allowed: [Data([1, 2, 3])]).isEmpty, "許可の一覧に無い")
        let request = PasskeyRequest(relyingParty: "example.com", clientDataHash: hash)
        let assertion = try XCTUnwrap(forPasskey.passkeyAssertion(recordId: staged, request: request))
        XCTAssertEqual(assertion.authenticatorData.count, 37)
        XCTAssertEqual(assertion.authenticatorData[32], 0x1D, "本人確認済み・同期できるパスキー")
        XCTAssertEqual(assertion.signature.first, 0x30, "DER の署名")
        XCTAssertEqual(assertion.userHandle, Data("hanako".utf8))
        XCTAssertEqual(assertion.credentialId.count, 32)
        XCTAssertEqual(assertion.clientDataHash, hash)
        XCTAssertEqual(assertion.relyingParty, "example.com")
        XCTAssertEqual(forPasskey.passkeyCandidates(relyingParty: "example.com", allowed: [assertion.credentialId]).count, 1)
        XCTAssertNil(forPasskey.passkeyAssertion(recordId: staged, request: PasskeyRequest(relyingParty: "evil.example", clientDataHash: hash)), "別のサイトには署名しない")
        XCTAssertNil(forPasskey.passkeyAssertion(recordId: record, request: request), "ログインはパスキーではない")
        // 登録(本物の Kotlin): 受け渡し領域に置かれ、すぐ利用でき、同じものを除外に指定されたら作らない
        let newRequest = PasskeyRegistrationRequest(relyingParty: "new.example", userName: "taro", userHandle: Data([5, 6]), clientDataHash: hash, supportsES256: true)
        guard case .registered(let made) = forPasskey.registerPasskey(newRequest) else { return XCTFail("登録できる") }
        XCTAssertEqual(made.relyingParty, "new.example")
        XCTAssertEqual(made.credentialId.count, 32)
        XCTAssertEqual(made.attestationObject.first, 0xA3, "attestationObject(CBOR の 3 要素の map)")
        XCTAssertEqual(forPasskey.passkeyCandidates(relyingParty: "new.example", allowed: []).map(\.recordId), [made.recordId])
        XCTAssertNotNil(forPasskey.passkeyAssertion(recordId: made.recordId, request: PasskeyRequest(relyingParty: "new.example", clientDataHash: hash)))
        var again = newRequest
        again.excludedCredentialIds = [made.credentialId]
        XCTAssertEqual(forPasskey.registerPasskey(again), .excluded)
        let inbox = try FileManager.default.contentsOfDirectory(atPath: dir.appendingPathComponent("passkey-inbox").path)
        XCTAssertEqual(inbox.count, 2, "受け渡し領域に 1 件 1 ファイル(合成の 1 件 + いまの 1 件)")
        forPasskey.close()
        XCTAssertEqual(forPasskey.registerPasskey(newRequest), .unavailable, "閉じた後は作らない")
        XCTAssertNil(forPasskey.passkeyAssertion(recordId: staged, request: request), "閉じた後は署名しない")

        // 取り下げ(依頼が無くなった): 生体が通っていても鍵を読まない。取り下げた後は、生体の確認も出さない
        let withdrawn = KotlinAutoFillBackend(directory: { self.dir }, authenticator: auth, store: store)
        let readsBefore = store.reads, askedBefore = auth.asked
        auth.whileAsking = { withdrawn.cancel() } // 確認が出ているあいだに取り下げ、そのあと生体は「成功」を返す
        guard case .cancelled = await withdrawn.unlock() else { return XCTFail("取り下げたら開かない") }
        XCTAssertEqual(auth.asked, askedBefore + 1)
        XCTAssertEqual(store.reads, readsBefore, "鍵を読まない")
        auth.whileAsking = nil
        guard case .cancelled = await withdrawn.unlock() else { return XCTFail("取り下げた後も開かない") }
        XCTAssertEqual(auth.asked, askedBefore + 1, "生体の確認を出さない")
        XCTAssertEqual(store.reads, readsBefore)
        guard case .unlocked(let stillWorks) = await backend.unlock() else { return XCTFail("ほかの backend には影響しない") }
        stillWorks.close()

        // 無効化の印(ADR-018 (g)): 本体が残した印がある置き場は、生体を求めずに「本体を開く」に倒す
        let account = try JSONSerialization.jsonObject(with: Data(contentsOf: dir.appendingPathComponent("account.json"))) as? [String: Any]
        let deviceId = try XCTUnwrap(account?["device_id"] as? String)
        let mark = dir.appendingPathComponent("device-revoked")
        try Data(deviceId.utf8).write(to: mark)
        let askedBeforeRevoked = auth.asked
        guard case .needsApp = await backend.unlock() else { return XCTFail("無効化された端末では開かない") }
        XCTAssertEqual(auth.asked, askedBeforeRevoked, "生体の確認を出さない")
        try FileManager.default.removeItem(at: mark)
        guard case .unlocked(let reopened) = await backend.unlock() else { return XCTFail("印が無ければ開く") }
        reopened.close()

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
