import GkxApp
import LocalAuthentication
import XCTest
@testable import GilKaxa

// MARK: - 生体の口(Face ID の成功時だけ鍵を返す)

private final class MockAuthenticator: BiometricAuthenticating {
    var enrolled = true
    var domain: Data? = Data([1])
    var result: BiometricAuthResult = .success
    var authCount = 0
    func canEvaluate() -> Bool { enrolled }
    func domainState() -> Data? { enrolled ? domain : nil }
    var lastContext: LAContext?
    func authenticate(reason: String, context: LAContext) async -> BiometricAuthResult {
        authCount += 1
        lastContext = context
        return result
    }
}

/// Keychain の代わり。`readOverride` で OS の応答(無効化・取り消し・不一致)を再現する。
private final class MemoryStore: BiometricSecretStore {
    var items: [String: Data] = [:]
    var writable = true
    var readOverride: BiometricSecretRead?
    var readContexts: [LAContext] = []
    func exists(account: String) -> Bool { items[account] != nil }
    func write(_ data: Data, account: String) -> Bool {
        items[account] = nil
        guard writable else { return false }
        items[account] = data
        return true
    }
    func read(account: String, context: LAContext) -> BiometricSecretRead {
        readContexts.append(context)
        if let readOverride { return readOverride }
        return items[account].map { .data($0) } ?? .invalidated
    }
    func delete(account: String) { items[account] = nil }
    var shared: [(String, Data)] = []
    func shareIfNeeded(_ data: Data, account: String) { shared.append((account, data)) }
}

private func bytes(_ n: Int, _ seed: UInt8 = 1) -> KotlinByteArray {
    KotlinByteArray(data: Data((0..<n).map { UInt8(truncatingIfNeeded: $0) &+ seed }))
}

final class FaceIDBiometricUnlockTests: XCTestCase {
    private var defaults: UserDefaults!
    private let member = "m-1"

    override func setUp() {
        super.setUp()
        defaults = UserDefaults(suiteName: "gkx.test.bio.\(UUID().uuidString)")
    }

    private func make(_ auth: MockAuthenticator, _ store: MemoryStore) -> FaceIDBiometricUnlock {
        FaceIDBiometricUnlock(authenticator: auth, store: store, defaults: defaults)
    }

    func testSuccessReturnsSavedSecrets() async throws {
        let auth = MockAuthenticator(), store = MemoryStore()
        let bio = make(auth, store)
        XCTAssertFalse(bio.isAvailable(memberId: member))
        bio.save(memberId: member, personalSecretKey: bytes(32), adminSignSeed: bytes(32, 9))
        XCTAssertTrue(bio.isAvailable(memberId: member))
        let s = try await bio.load(memberId: member)
        XCTAssertEqual(s?.personalSecretKey.toData(), bytes(32).toData())
        XCTAssertEqual(s?.adminSignSeed?.toData(), bytes(32, 9).toData())
        XCTAssertEqual(auth.authCount, 1)
    }

    /// 読めた秘密は、拡張と共有する置き場へ置き直す機会として置き場に渡す(M1 で預けた項目の移行。ADR-018)。
    /// 読めなかったとき(取り消し・不一致・無効化)は渡さない。
    func testSuccessfulLoadOffersTheSecretForSharing() async throws {
        let auth = MockAuthenticator(), store = MemoryStore()
        let bio = make(auth, store)
        bio.save(memberId: member, personalSecretKey: bytes(32), adminSignSeed: nil)
        XCTAssertTrue(store.shared.isEmpty)
        _ = try await bio.load(memberId: member)
        XCTAssertEqual(store.shared.map(\.0), [member])
        XCTAssertEqual(store.shared.first?.1, store.items[member])
        for failure in [BiometricSecretRead.cancelled, .failed] {
            store.readOverride = failure
            _ = try await bio.load(memberId: member)
        }
        auth.result = .cancelled
        store.readOverride = nil
        _ = try await bio.load(memberId: member)
        XCTAssertEqual(store.shared.count, 1)
    }

    func testMemberWithoutAdminSeed() async throws {
        let auth = MockAuthenticator(), store = MemoryStore()
        let bio = make(auth, store)
        bio.save(memberId: member, personalSecretKey: bytes(32), adminSignSeed: nil)
        let s = try await bio.load(memberId: member)
        XCTAssertNotNil(s)
        XCTAssertNil(s?.adminSignSeed)
    }

    func testFailureCancelAndUnavailableReturnNil() async throws {
        for r: BiometricAuthResult in [.failed, .cancelled, .unavailable] {
            let auth = MockAuthenticator(), store = MemoryStore()
            let bio = make(auth, store)
            bio.save(memberId: member, personalSecretKey: bytes(32), adminSignSeed: nil)
            auth.result = r
            let s = try await bio.load(memberId: member)
            XCTAssertNil(s, "\(r) では鍵を返さない")
            XCTAssertTrue(store.exists(account: member), "失敗・取り消しでは鍵を消さない(再試行できる)")
        }
    }

    func testNotSavedWhenBiometryUnavailable() {
        let auth = MockAuthenticator(), store = MemoryStore()
        auth.enrolled = false
        let bio = make(auth, store)
        bio.save(memberId: member, personalSecretKey: bytes(32), adminSignSeed: nil)
        XCTAssertFalse(store.exists(account: member))
    }

    func testEnrollmentChangeDiscardsKeyAndFlagsReenroll() async throws {
        let auth = MockAuthenticator(), store = MemoryStore()
        let bio = make(auth, store)
        bio.save(memberId: member, personalSecretKey: bytes(32), adminSignSeed: nil)
        auth.domain = Data([2]) // 生体の登録が変わった
        XCTAssertFalse(bio.isAvailable(memberId: member))
        XCTAssertFalse(store.exists(account: member))
        XCTAssertTrue(BiometricInvalidation.isInvalidated(memberId: member, defaults: defaults))
        let s = try await bio.load(memberId: member)
        XCTAssertNil(s)
        XCTAssertEqual(auth.authCount, 0, "無効になった鍵では認証も出さない")
        // マスターパスワードでの再設定(save)で案内が消える
        bio.save(memberId: member, personalSecretKey: bytes(32), adminSignSeed: nil)
        XCTAssertFalse(BiometricInvalidation.isInvalidated(memberId: member, defaults: defaults))
        XCTAssertTrue(bio.isAvailable(memberId: member))
    }

    /// アプリ側の評価に使った LAContext を、そのまま Keychain の読み出しに渡す(OS の Face ID の画面を二重に出さない)。
    func testEvaluatedContextIsPassedToKeychainRead() async throws {
        let auth = MockAuthenticator(), store = MemoryStore()
        let bio = make(auth, store)
        bio.save(memberId: member, personalSecretKey: bytes(32), adminSignSeed: nil)
        _ = try await bio.load(memberId: member)
        XCTAssertEqual(store.readContexts.count, 1)
        XCTAssertTrue(store.readContexts.first === auth.lastContext)
    }

    /// アプリ側の評価が失敗・取り消しなら、Keychain を読みにいかない。
    func testKeychainIsNotReadWhenEvaluationFails() async throws {
        let auth = MockAuthenticator(), store = MemoryStore()
        let bio = make(auth, store)
        bio.save(memberId: member, personalSecretKey: bytes(32), adminSignSeed: nil)
        auth.result = .cancelled
        _ = try await bio.load(memberId: member)
        XCTAssertTrue(store.readContexts.isEmpty)
    }

    /// アプリ側の評価が成功しても、OS(Keychain のアクセス制御)が拒めば鍵を返さない(evaluatePolicy をフックされた場合に相当)。
    func testKeychainRefusalWinsOverAppSideSuccess() async throws {
        for (r, keeps) in [(BiometricSecretRead.failed, true), (.cancelled, true)] {
            let auth = MockAuthenticator(), store = MemoryStore()
            let bio = make(auth, store)
            bio.save(memberId: member, personalSecretKey: bytes(32), adminSignSeed: nil)
            store.readOverride = r
            let s = try await bio.load(memberId: member)
            XCTAssertNil(s, "\(r) では鍵を返さない")
            XCTAssertEqual(store.exists(account: member), keeps, "\(r) では項目を残す(もう一度試せる)")
            XCTAssertFalse(BiometricInvalidation.isInvalidated(memberId: member, defaults: defaults))
        }
    }

    /// 生体の登録の変更で OS が項目を無効にした(errSecItemNotFound)ら、再設定が必要として記録する。
    /// domainState の比較で気付けなかった場合(認証の最中に変わった等)も、OS の判定で止まる。
    func testOSInvalidationFlagsReenrollAndPasswordResetupRestores() async throws {
        let auth = MockAuthenticator(), store = MemoryStore()
        let bio = make(auth, store)
        bio.save(memberId: member, personalSecretKey: bytes(32), adminSignSeed: nil)
        store.readOverride = .invalidated
        let s = try await bio.load(memberId: member)
        XCTAssertNil(s)
        XCTAssertFalse(store.exists(account: member))
        XCTAssertTrue(BiometricInvalidation.isInvalidated(memberId: member, defaults: defaults))
        XCTAssertFalse(bio.isAvailable(memberId: member))
        // パスワード + SK で解錠したあとの再設定(save)で戻る
        store.readOverride = nil
        bio.save(memberId: member, personalSecretKey: bytes(32), adminSignSeed: nil)
        XCTAssertFalse(BiometricInvalidation.isInvalidated(memberId: member, defaults: defaults))
        XCTAssertTrue(bio.isAvailable(memberId: member))
        let again = try await bio.load(memberId: member)
        XCTAssertEqual(again?.personalSecretKey.toData(), bytes(32).toData())
    }

    /// パスコードが無いなどで Keychain に守って置けなければ、生体の解錠は有効にならない。
    func testSaveFailureLeavesBiometricsDisabled() {
        let auth = MockAuthenticator(), store = MemoryStore()
        store.writable = false
        let bio = make(auth, store)
        bio.save(memberId: member, personalSecretKey: bytes(32), adminSignSeed: nil)
        XCTAssertFalse(store.exists(account: member))
        XCTAssertFalse(bio.isAvailable(memberId: member))
    }

    func testPayloadRoundTripAndRejectsGarbage() {
        let d = SecretPayload.encode(personal: Data([1, 2, 3]), admin: Data([4, 5]))
        let p = SecretPayload.decode(d)
        XCTAssertEqual(p?.personal, Data([1, 2, 3]))
        XCTAssertEqual(p?.admin, Data([4, 5]))
        XCTAssertNil(SecretPayload.decode(Data([9, 1, 1, 0])))
        XCTAssertNil(SecretPayload.decode(Data([1, 5, 1])))
    }

    /// 実物の Keychain(アプリをホストにした環境)。項目に生体のアクセス制御(`WhenPasscodeSetThisDeviceOnly` + `.biometryCurrentSet`)が付く。
    /// シミュレータの Keychain はアクセス制御を強制しない(Face ID なしでも読める)ので、強制されることは実機だけで確かめる(T52 #13)。
    func testKeychainSecretStoreAttachesBiometryAccessControl() throws {
        try TestKeychain.requireUsable()
        let store = KeychainSecretStore(service: "app.gilkaxa.test.\(UUID().uuidString)")
        defer { store.delete(account: "a") }
        XCTAssertFalse(store.exists(account: "a"))
        guard store.write(Data([1, 2]), account: "a") else {
            // パスコード・生体の登録が無い端末。アクセス制御なしで置かれていないこと(平文の項目が残らないこと)を確かめて終わる
            XCTAssertFalse(store.exists(account: "a"), "保存できなければ項目を残さない")
            return
        }
        XCTAssertTrue(store.exists(account: "a"), "属性の問い合わせは Face ID なしで通る")

        // 属性: 保護クラスとアクセス制御が付いている
        let silent = LAContext()
        silent.interactionNotAllowed = true
        var q: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: store.service,
            kSecAttrAccount as String: "a", kSecReturnAttributes as String: true,
            kSecUseDataProtectionKeychain as String: true,
        ]
        q[kSecUseAuthenticationContext as String] = silent
        var out: CFTypeRef?
        XCTAssertEqual(SecItemCopyMatching(q as CFDictionary, &out), errSecSuccess)
        let attrs = out as? [String: Any]
        XCTAssertEqual(attrs?[kSecAttrAccessible as String] as? String, kSecAttrAccessibleWhenPasscodeSetThisDeviceOnly as String)
        XCTAssertNotNil(attrs?[kSecAttrAccessControl as String], "アクセス制御が付いている")

        // 上書きしても(消してから足す)アクセス制御は付いたまま、中身は新しい値
        XCTAssertTrue(store.write(Data([3]), account: "a"))
        #if targetEnvironment(simulator)
        XCTAssertEqual(store.read(account: "a", context: LAContext()), .data(Data([3])))
        #elseif os(macOS)
        // 署名した Mac: 読むと Touch ID の画面が出るので、ここでは読まない(効き目は S-8 で確かめる)
        #else
        // 実機: Face ID を評価していない context で画面も出させずに読む = SecItemCopyMatching を直接呼ぶのと同じ。中身は出ない
        XCTAssertNotEqual(store.read(account: "a", context: silent), .data(Data([3])), "Face ID なしでは中身が出ない")
        #endif
        store.delete(account: "a")
        XCTAssertFalse(store.exists(account: "a"))
    }
}

// MARK: - 実際の UnlockGate(Kotlin)に模擬の BiometricUnlock を渡す

@MainActor
final class UnlockGateBiometricTests: XCTestCase {
    private var dirs: [URL] = []
    private var deviceIds: [String] = []
    private let member = "11111111-1111-4111-8111-111111111111"

    override func tearDown() {
        for d in dirs { try? FileManager.default.removeItem(at: d) }
        let vault = KeychainDeviceKeyVault()
        for id in deviceIds { vault.remove(deviceId: id) }
        dirs = []; deviceIds = []
        super.tearDown()
    }

    /// 導入済み(接続情報あり・端末鍵あり)のディレクトリを作る。個人公開鍵は 32 バイトの適当な値(= 預けた鍵と一致しない)。
    private func enrolledDirectory(vault: KeychainDeviceKeyVault) -> String {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("gkx-\(UUID().uuidString)", isDirectory: true)
        try? FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
        dirs.append(url)
        let deviceId = UUID().uuidString.lowercased()
        deviceIds.append(deviceId)
        _ = vault.createKey(deviceId: deviceId)
        let b64 = Data((0..<32).map { UInt8($0) }).base64EncodedString()
        let json = """
        {"v":1,"member_id":"\(member)","device_id":"\(deviceId)","role":"member","server_url":"https://example.invalid",\
        "fingerprint":"\(String(repeating: "ab", count: 32))","server_id":"\(UUID().uuidString.lowercased())",\
        "admin_sign_pk":"\(b64)","personal_pk":"\(b64)","enrolled_at":1}
        """
        try? json.write(to: url.appendingPathComponent("account.json"), atomically: true, encoding: .utf8)
        return url.path
    }

    private func lockedRuntime(auth: MockAuthenticator) throws -> (AppRuntime, UnlockGate, UserDefaults) {
        try TestKeychain.requireUsable()
        let defaults = UserDefaults(suiteName: "gkx.test.gate.\(UUID().uuidString)")!
        let store = MemoryStore()
        let bio = FaceIDBiometricUnlock(authenticator: auth, store: store, defaults: defaults)
        bio.save(memberId: member, personalSecretKey: bytes(32, 50), adminSignSeed: nil)
        let vault = KeychainDeviceKeyVault()
        let factory = AppFactory(dataDirectory: enrolledDirectory(vault: vault), deviceKeys: vault, biometrics: bio)
        let runtime = try factory.launch()
        guard let locked = runtime.currentState as? AppStateLocked else { throw XCTSkip("Locked にならない: \(runtime.currentState)") }
        return (runtime, locked.gate, defaults)
    }

    func testCancelledFaceIDDoesNotUnlock() async throws {
        let auth = MockAuthenticator()
        let (runtime, gate, _) = try lockedRuntime(auth: auth)
        defer { runtime.close() }
        XCTAssertTrue(gate.isBiometricAvailable)
        auth.result = .cancelled
        let r = try await gate.unlockWithBiometrics()
        XCTAssertTrue((r as? AppResultErr)?.error is AppErrorBiometricCancelled)
        XCTAssertTrue(runtime.currentState is AppStateLocked)
    }

    func testFailedFaceIDDoesNotUnlock() async throws {
        let auth = MockAuthenticator()
        let (runtime, gate, _) = try lockedRuntime(auth: auth)
        defer { runtime.close() }
        auth.result = .failed
        let r = try await gate.unlockWithBiometrics()
        XCTAssertTrue((r as? AppResultErr)?.error is AppErrorBiometricCancelled)
        XCTAssertTrue(runtime.currentState is AppStateLocked)
    }

    /// Face ID が成功しても、預けた鍵がこの端末の個人公開鍵と一致しなければ解錠しない。
    func testSuccessfulFaceIDWithWrongKeyDoesNotUnlock() async throws {
        let auth = MockAuthenticator()
        let (runtime, gate, _) = try lockedRuntime(auth: auth)
        defer { runtime.close() }
        let r = try await gate.unlockWithBiometrics()
        XCTAssertTrue((r as? AppResultErr)?.error is AppErrorBiometricKeyMismatch)
        XCTAssertTrue(runtime.currentState is AppStateLocked)
    }

    func testEnrollmentChangeMakesBiometricsUnavailableAndGuidesToPassword() async throws {
        let auth = MockAuthenticator()
        let (runtime, gate, defaults) = try lockedRuntime(auth: auth)
        defer { runtime.close() }
        auth.domain = Data([7])
        XCTAssertFalse(gate.isBiometricAvailable)
        // UnlockModel: Face ID を出さず、パスワードの入力を前面にして再設定の案内を出す
        let model = UnlockModel(actions: GateUnlockActions(
            gate: gate, canOffer: { true },
            invalidation: { BiometricInvalidation.isInvalidated(memberId: $0, defaults: defaults) }
        ))
        XCTAssertTrue(model.showsPasswordForm)
        XCTAssertFalse(model.canUseBiometrics)
        XCTAssertTrue(model.needsBiometricReenroll)
    }

    func testResultMappingFromKotlinErrors() {
        XCTAssertEqual(GateUnlockActions.map(AppResultErr(error: AppErrorBiometricCancelled.shared)), .failure(.biometricCancelled))
        XCTAssertEqual(GateUnlockActions.map(AppResultErr(error: AppErrorBiometricUnavailable.shared)), .failure(.biometricUnavailable))
        XCTAssertEqual(
            GateUnlockActions.map(AppResultErr(error: AppErrorOnboarding(error: OnboardingErrorWrongCredentials.shared))),
            .failure(.wrongCredentials)
        )
    }
}

// MARK: - UnlockModel(画面の状態)

@MainActor
private final class MockActions: UnlockActions {
    var isBiometricAvailable = true
    var biometryInvalidated = false
    var canOfferBiometrics = true
    var hasSavedSecretKey = false
    var biometricResult: UnlockResult = .unlocked
    var passwordResult: UnlockResult = .unlocked
    var unlockedCount = 0
    var biometricCalls = 0
    var lastEnable: Bool?
    var lastSecretKey: String?

    func unlockWithPassword(secretKey: String, masterPassword: String, enableBiometrics: Bool) async -> UnlockResult {
        lastEnable = enableBiometrics
        lastSecretKey = secretKey
        if passwordResult == .unlocked { unlockedCount += 1 }
        return passwordResult
    }
    func unlockWithBiometrics() async -> UnlockResult {
        biometricCalls += 1
        if biometricResult == .unlocked { unlockedCount += 1 }
        return biometricResult
    }
}

@MainActor
final class UnlockModelTests: XCTestCase {
    func testSavedSecretKeyMeansOnlyTheMasterPasswordIsAsked() async {
        let a = MockActions()
        a.isBiometricAvailable = false
        a.hasSavedSecretKey = true
        let m = UnlockModel(actions: a)
        XCTAssertTrue(m.usesSavedSecretKey)
        XCTAssertFalse(m.canSubmitPassword)
        m.masterPassword = "pw"
        XCTAssertTrue(m.canSubmitPassword, "SK は端末にあるので、マスターパスワードだけで送れる")
        m.secretKey = "ignored"
        await m.unlockWithPassword()
        XCTAssertEqual(a.lastSecretKey, "", "空の SK を渡すと Kotlin 側が端末の SK を使う")

        a.passwordResult = .failure(.wrongCredentials)
        m.masterPassword = "wrong"
        await m.unlockWithPassword()
        XCTAssertEqual(m.failure, .wrongPassword, "SK を入力していないので、違うのはパスワード")
    }

    func testWithoutSavedSecretKeyBothAreRequired() async {
        let a = MockActions()
        a.isBiometricAvailable = false
        let m = UnlockModel(actions: a)
        XCTAssertFalse(m.usesSavedSecretKey)
        m.masterPassword = "pw"
        XCTAssertFalse(m.canSubmitPassword)
        m.secretKey = " ABCDE "
        XCTAssertTrue(m.canSubmitPassword)
        a.passwordResult = .failure(.wrongCredentials)
        await m.unlockWithPassword()
        XCTAssertEqual(a.lastSecretKey, "ABCDE")
        XCTAssertEqual(m.failure, .wrongCredentials)
    }

    func testBiometricSuccessUnlocks() async {
        let a = MockActions()
        let m = UnlockModel(actions: a)
        XCTAssertFalse(m.showsPasswordForm)
        await m.unlockWithBiometrics()
        XCTAssertEqual(a.unlockedCount, 1)
        XCTAssertNil(m.failure)
    }

    func testBiometricCancelAndFailureDoNotUnlockAndShowPasswordForm() async {
        for f in [UnlockFailure.biometricCancelled, .biometricUnavailable, .biometricKeyMismatch] {
            let a = MockActions()
            a.biometricResult = .failure(f)
            let m = UnlockModel(actions: a)
            await m.unlockWithBiometrics()
            XCTAssertEqual(a.unlockedCount, 0)
            XCTAssertEqual(m.failure, f)
            XCTAssertTrue(m.showsPasswordForm)
        }
    }

    func testAutoPromptRunsOnce() async {
        let a = MockActions()
        a.biometricResult = .failure(.biometricCancelled)
        let m = UnlockModel(actions: a)
        await m.promptBiometricsOnAppear()
        await m.promptBiometricsOnAppear()
        XCTAssertEqual(a.biometricCalls, 1)
    }

    func testNoAutoPromptWithoutBiometrics() async {
        let a = MockActions()
        a.isBiometricAvailable = false
        let m = UnlockModel(actions: a)
        XCTAssertTrue(m.showsPasswordForm)
        await m.promptBiometricsOnAppear()
        XCTAssertEqual(a.biometricCalls, 0)
    }

    func testReenrollNoticeWhenInvalidated() {
        let a = MockActions()
        a.isBiometricAvailable = false
        a.biometryInvalidated = true
        let m = UnlockModel(actions: a)
        XCTAssertTrue(m.needsBiometricReenroll)
        XCTAssertTrue(m.showsPasswordForm)
    }

    func testPasswordSubmitRequiresBothFields() async {
        let a = MockActions()
        a.isBiometricAvailable = false
        let m = UnlockModel(actions: a)
        XCTAssertFalse(m.canSubmitPassword)
        m.secretKey = "A3-XXXXXX"
        XCTAssertFalse(m.canSubmitPassword)
        m.masterPassword = "pw"
        XCTAssertTrue(m.canSubmitPassword)
    }

    func testWrongPasswordClearsPasswordKeepsFailure() async {
        let a = MockActions()
        a.isBiometricAvailable = false
        a.passwordResult = .failure(.wrongCredentials)
        let m = UnlockModel(actions: a)
        m.secretKey = "A3-XXXXXX"; m.masterPassword = "bad"
        await m.unlockWithPassword()
        XCTAssertEqual(m.failure, .wrongCredentials)
        XCTAssertEqual(m.masterPassword, "")
        XCTAssertEqual(a.unlockedCount, 0)
    }

    func testPasswordSuccessClearsSecretsAndPassesEnableFlag() async {
        let a = MockActions()
        a.isBiometricAvailable = false
        let m = UnlockModel(actions: a)
        m.secretKey = "A3-XXXXXX"; m.masterPassword = "pw"
        await m.unlockWithPassword()
        XCTAssertEqual(a.unlockedCount, 1)
        XCTAssertEqual(a.lastEnable, true)
        XCTAssertEqual(m.secretKey, "")
        XCTAssertEqual(m.masterPassword, "")
    }

    func testBiometricEnrollmentNotRequestedWhenDeviceHasNone() async {
        let a = MockActions()
        a.isBiometricAvailable = false
        a.canOfferBiometrics = false
        let m = UnlockModel(actions: a)
        m.secretKey = "A3-XXXXXX"; m.masterPassword = "pw"
        await m.unlockWithPassword()
        XCTAssertEqual(a.lastEnable, false)
    }
}
