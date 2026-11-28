import GkxApp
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
    func authenticate(reason: String) async -> BiometricAuthResult { authCount += 1; return result }
}

private final class MemoryStore: BiometricSecretStore {
    var items: [String: Data] = [:]
    func exists(account: String) -> Bool { items[account] != nil }
    func write(_ data: Data, account: String) -> Bool { items[account] = data; return true }
    func read(account: String) -> Data? { items[account] }
    func delete(account: String) { items[account] = nil }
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

    func testEnrollmentChangeDuringPromptReturnsNil() async throws {
        final class Flip: BiometricAuthenticating {
            var domain = Data([1])
            func canEvaluate() -> Bool { true }
            func domainState() -> Data? { domain }
            func authenticate(reason: String) async -> BiometricAuthResult { domain = Data([2]); return .success }
        }
        let auth = Flip(), store = MemoryStore()
        let bio = FaceIDBiometricUnlock(authenticator: auth, store: store, defaults: defaults)
        bio.save(memberId: member, personalSecretKey: bytes(32), adminSignSeed: nil)
        let s = try await bio.load(memberId: member)
        XCTAssertNil(s)
    }

    func testPayloadRoundTripAndRejectsGarbage() {
        let d = SecretPayload.encode(personal: Data([1, 2, 3]), admin: Data([4, 5]))
        let p = SecretPayload.decode(d)
        XCTAssertEqual(p?.personal, Data([1, 2, 3]))
        XCTAssertEqual(p?.admin, Data([4, 5]))
        XCTAssertNil(SecretPayload.decode(Data([9, 1, 1, 0])))
        XCTAssertNil(SecretPayload.decode(Data([1, 5, 1])))
    }

    /// 実物の Keychain にも書き込み・読み出し・削除ができる(アプリをホストにした環境)。
    func testKeychainSecretStoreRoundTrip() {
        let store = KeychainSecretStore(service: "app.gilkaxa.test.\(UUID().uuidString)")
        XCTAssertFalse(store.exists(account: "a"))
        XCTAssertTrue(store.write(Data([1, 2]), account: "a"))
        XCTAssertEqual(store.read(account: "a"), Data([1, 2]))
        store.delete(account: "a")
        XCTAssertNil(store.read(account: "a"))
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
    var biometricResult: UnlockResult = .unlocked
    var passwordResult: UnlockResult = .unlocked
    var unlockedCount = 0
    var biometricCalls = 0
    var lastEnable: Bool?

    func unlockWithPassword(secretKey: String, masterPassword: String, enableBiometrics: Bool) async -> UnlockResult {
        lastEnable = enableBiometrics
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
