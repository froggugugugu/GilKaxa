import XCTest
@testable import GilKaxa

/// キットの入口(新しい端末の登録・パスワードを忘れたときの復旧)の画面の状態。通信は `FakeKitBackend` で差し替える。
/// Kotlin の `AppSetup.enrollWithKit` / `recoverWithKit` の本体は `shared/app` の `AppFactoryTest` と実サーバーの XCUITest で確かめる。
@MainActor
final class KitAccessViewModelTests: XCTestCase {
    private let qr = "gkx://connect?ok"

    private func makeModel(_ mode: KitAccessMode) -> (KitAccessViewModel, FakeKitBackend) {
        let backend = FakeKitBackend()
        return (KitAccessViewModel(mode: mode, backend: backend, deviceName: "新しい iPhone"), backend)
    }

    private func fill(_ m: KitAccessViewModel, recover: Bool) {
        m.secretKey = "A3-ABCDEF"
        m.password = "a brand new passphrase"
        if recover {
            m.recoveryCode = "RC-1234"
            m.passwordConfirm = "a brand new passphrase"
        }
    }

    func testNotAConnectQrIsRejectedAndNotReprocessed() {
        let (m, backend) = makeModel(.newDevice)
        m.handleScannedCode("gkx://invite?token=x")
        XCTAssertEqual(m.failure, .invalidConnectQr)
        XCTAssertNil(m.connectQr)
        // カメラが同じコードを返し続けても、エラーを閉じるまでは処理しない
        m.handleScannedCode("gkx://invite?token=x")
        XCTAssertEqual(backend.parsed, 1)
        m.dismissFailure()
        m.handleScannedCode(qr)
        XCTAssertEqual(m.connectQr, qr)
        XCTAssertEqual(m.serverHost, "gkx.example")
        XCTAssertNil(m.failure)
    }

    func testNewDeviceNeedsSecretKeyPasswordAndDeviceNameOnly() async {
        let (m, backend) = makeModel(.newDevice)
        XCTAssertFalse(m.canSubmit, "QR の前は送れない")
        m.handleScannedCode(qr)
        XCTAssertFalse(m.canSubmit)
        fill(m, recover: false)
        XCTAssertTrue(m.canSubmit, "新しい端末の登録は確認の入力も復旧コードも要らない")
        m.deviceName = "  "
        XCTAssertFalse(m.canSubmit)
        m.deviceName = "新しい iPhone"
        await m.submit()
        XCTAssertEqual(backend.enrolled?.secretKey, "A3-ABCDEF")
        XCTAssertEqual(backend.enrolled?.deviceName, "新しい iPhone")
        XCTAssertTrue(m.succeeded)
        XCTAssertEqual(m.password, "", "成功したら秘密の入力を消す")
        XCTAssertEqual(m.secretKey, "")
        XCTAssertFalse(m.canSubmit, "成功後は二重に送れない")
    }

    func testRecoverNeedsRecoveryCodeAndMatchingConfirmation() async {
        let (m, backend) = makeModel(.recover)
        m.handleScannedCode(qr)
        m.secretKey = "A3-ABCDEF"
        m.password = "a brand new passphrase"
        XCTAssertFalse(m.canSubmit, "復旧コードが要る")
        m.recoveryCode = "RC-1234"
        XCTAssertFalse(m.canSubmit, "確認の入力が要る")
        m.passwordConfirm = "different"
        XCTAssertFalse(m.canSubmit)
        m.passwordConfirm = "a brand new passphrase"
        XCTAssertTrue(m.canSubmit)
        await m.submit()
        XCTAssertEqual(backend.recovered?.recoveryCode, "RC-1234")
        XCTAssertEqual(backend.recovered?.newPassword, "a brand new passphrase")
        XCTAssertTrue(m.succeeded)
    }

    func testFailureKeepsKitValuesButClearsPasswords() async {
        let (m, backend) = makeModel(.recover)
        backend.result = .recoveryFailed
        m.handleScannedCode(qr)
        fill(m, recover: true)
        await m.submit()
        XCTAssertEqual(m.failure, .recoveryFailed)
        XCTAssertFalse(m.succeeded)
        XCTAssertEqual(m.secretKey, "A3-ABCDEF", "打ち間違いを直せるよう SK は残す")
        XCTAssertEqual(m.recoveryCode, "RC-1234")
        XCTAssertEqual(m.password, "")
        XCTAssertEqual(m.passwordConfirm, "")
    }

    func testRescanClearsEnteredSecrets() {
        let (m, _) = makeModel(.recover)
        m.handleScannedCode(qr)
        fill(m, recover: true)
        m.rescan()
        XCTAssertNil(m.connectQr)
        XCTAssertEqual(m.secretKey, "")
        XCTAssertEqual(m.recoveryCode, "")
        XCTAssertEqual(m.password, "")
    }

    func testScansAfterConfirmationAreIgnoredAndRetryAfterFailureIsPossible() async {
        let (m, backend) = makeModel(.newDevice)
        m.handleScannedCode(qr)
        m.handleScannedCode("gkx://connect?other")
        XCTAssertEqual(m.connectQr, qr, "確定した QR はカメラが別のコードを返しても変えない")
        backend.result = .wrongCredentials
        fill(m, recover: false)
        await m.submit()
        XCTAssertEqual(m.failure, .wrongCredentials)
        backend.result = nil
        m.password = "the right password"
        XCTAssertTrue(m.canSubmit, "失敗の後はパスワードを入れ直して送り直せる")
        await m.submit()
        XCTAssertTrue(m.succeeded)
        XCTAssertEqual(backend.enrolled?.masterPassword, "the right password")
    }

    func testKitScreenDoesNotShowInviteWording() {
        for f in [OnboardingFailure.tlsPinMismatch, .serverIdMismatch, .conflict, .registrationUnconfirmed] {
            XCTAssertFalse(f.kitMessage.contains("招待"), "\(f): \(f.kitMessage)")
        }
        XCTAssertEqual(OnboardingFailure.network.kitMessage, OnboardingFailure.network.message)
        // 別のキットの SK は復旧の段階で断られる(ADR-016)。失敗の文言は SK も候補に挙げる
        XCTAssertTrue(OnboardingFailure.recoveryFailed.message.contains("シークレットキー"), OnboardingFailure.recoveryFailed.message)
    }

    func testFailureMessagesForKitErrors() {
        for f in [OnboardingFailure.invalidConnectQr, .invalidSecretKey, .invalidRecoveryCode, .wrongCredentials, .recoveryFailed, .memberDisabled] {
            XCTAssertFalse(f.message.isEmpty, "\(f)")
            XCTAssertNotEqual(f.message, OnboardingFailure.other.message, "\(f) は専用の文言")
        }
    }
}

@MainActor
private final class FakeKitBackend: KitAccessBackend {
    var parsed = 0
    var result: OnboardingFailure?
    var enrolled: (secretKey: String, masterPassword: String, deviceName: String)?
    var recovered: (secretKey: String, recoveryCode: String, newPassword: String, deviceName: String)?

    func serverUrl(ofConnectQr text: String) -> String? {
        parsed += 1
        return text.hasPrefix("gkx://connect?") ? "https://gkx.example:443" : nil
    }

    func enroll(connectQr: String, secretKey: String, masterPassword: String, deviceName: String) async -> OnboardingFailure? {
        enrolled = (secretKey, masterPassword, deviceName)
        return result
    }

    func recover(connectQr: String, secretKey: String, recoveryCode: String, newPassword: String, deviceName: String) async -> OnboardingFailure? {
        recovered = (secretKey, recoveryCode, newPassword, deviceName)
        return result
    }
}
