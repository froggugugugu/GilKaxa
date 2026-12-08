import GkxApp
import XCTest
@testable import GilKaxa

/// T51: 導入画面の状態(ViewModel)の遷移。Kotlin の `KitSaveFlow` と型の変換(`OnboardingMapper`)は本物を使い、
/// サーバーとの通信(招待の接続・登録)だけをこのファイルの `FakeBackend` で差し替える。
@MainActor
final class OnboardingViewModelTests: XCTestCase {
    private func makeModel() -> (OnboardingViewModel, FakeBackend) {
        let backend = FakeBackend()
        return (OnboardingViewModel(backend: backend, deviceName: "テスト端末"), backend)
    }

    private func toKit(_ m: OnboardingViewModel) async {
        await m.handleScannedCode("gkx://invite?ok")
        m.displayName = "はな"; m.password = "correct horse battery"; m.passwordConfirm = "correct horse battery"
        await m.submitPassword()
    }

    // MARK: 招待

    func testValidInviteMovesToPassword() async {
        let (m, _) = makeModel()
        await m.handleScannedCode("gkx://invite?ok")
        guard case .connected(let c) = m.step else { return XCTFail("\(m.step)") }
        XCTAssertEqual(c.serverHost, "gkx.example")
        XCTAssertNil(m.failure)
    }

    /// QR の指紋が違う(TlsPinMismatch)ときはエラーを出し、先へ進まない(FR-002)。
    func testTlsPinMismatchShowsErrorAndStays() async {
        let (m, b) = makeModel()
        b.scanResult = .tlsPinMismatch
        await m.handleScannedCode("gkx://invite?badpin")
        XCTAssertEqual(m.step, .awaitingInvite)
        XCTAssertEqual(m.failure, .tlsPinMismatch)
        XCTAssertTrue(OnboardingFailure.tlsPinMismatch.message.contains("指紋"))
    }

    /// カメラは同じコードを連続で返す。拒否したコードは、エラーを閉じるまで再送しない。
    func testRejectedCodeIsNotResentUntilDismissed() async {
        let (m, b) = makeModel()
        b.scanResult = .inviteRejected
        await m.handleScannedCode("gkx://invite?used")
        await m.handleScannedCode("gkx://invite?used")
        XCTAssertEqual(b.scanCalls, 1)
        await m.handleScannedCode("gkx://invite?other")
        XCTAssertEqual(b.scanCalls, 2)
        m.dismissFailure()
        await m.handleScannedCode("gkx://invite?other")
        XCTAssertEqual(b.scanCalls, 3)
    }

    func testEveryErrorKindHasItsOwnMessage() {
        let errors: [OnboardingError] = [
            OnboardingErrorInvalidInvite(reason: .notAnInvite), OnboardingErrorTlsPinMismatch.shared,
            OnboardingErrorInviteRejected.shared, OnboardingErrorAdminExists.shared,
            OnboardingErrorNetwork(message: "x"), OnboardingErrorAppUpdateRequired(serverProto: 2, minProto: 2),
            OnboardingErrorServerUpdateRequired(serverProto: 1, minProto: 1),
            OnboardingErrorRegistrationUnconfirmed.shared, OnboardingErrorServerIdMismatch(expected: "a", actual: "b"),
        ]
        let messages = errors.map { OnboardingMapper.failure($0).message }
        XCTAssertEqual(Set(messages).count, errors.count, "種類ごとに文言が違う")
        XCTAssertEqual(OnboardingMapper.failure(OnboardingErrorTlsPinMismatch.shared), .tlsPinMismatch)
        XCTAssertEqual(OnboardingMapper.failure(OnboardingErrorInviteRejected.shared), .inviteRejected)
        XCTAssertEqual(OnboardingMapper.failure(OnboardingErrorAdminExists.shared), .adminExists)
        XCTAssertEqual(OnboardingMapper.failure(OnboardingErrorNetwork(message: "x")), .network)
        XCTAssertEqual(OnboardingMapper.failure(OnboardingErrorServerUpdateRequired(serverProto: 1, minProto: 1)), .serverUpdateRequired)
        XCTAssertEqual(OnboardingMapper.failure(OnboardingErrorAppUpdateRequired(serverProto: 2, minProto: 2)), .appUpdateRequired)
    }

    // MARK: パスワード

    func testPasswordMustMatchBeforeSubmit() async {
        let (m, _) = makeModel()
        await m.handleScannedCode("gkx://invite?ok")
        m.displayName = "はな"
        m.password = "abc"; m.passwordConfirm = "abd"
        XCTAssertFalse(m.canSubmitPassword)
        m.passwordConfirm = "abc"
        XCTAssertTrue(m.canSubmitPassword)
        m.password = ""; m.passwordConfirm = ""
        XCTAssertFalse(m.canSubmitPassword)
    }

    func testPasswordStrengthIsDeterministic() {
        XCTAssertEqual(PasswordStrength.evaluate(""), .empty)
        XCTAssertEqual(PasswordStrength.evaluate("abc"), .weak)
        XCTAssertEqual(PasswordStrength.evaluate("abcdefgh12"), .weak)
        XCTAssertEqual(PasswordStrength.evaluate("abcdefghijkl"), .fair)
        XCTAssertEqual(PasswordStrength.evaluate("Abcdefghij12"), .good)
        XCTAssertEqual(PasswordStrength.evaluate("correct Horse battery 9 staple!"), .strong)
        XCTAssertLessThan(PasswordStrength.evaluate("a"), PasswordStrength.evaluate("correct Horse battery 9 staple!"))
    }

    func testSubmitPasswordClearsSecretsAndShowsKit() async {
        let (m, _) = makeModel()
        await toKit(m)
        guard case .savingKit(let p) = m.step else { return XCTFail("\(m.step)") }
        XCTAssertEqual(p.stage, .presented)
        XCTAssertEqual(m.password, "")
        XCTAssertEqual(m.passwordConfirm, "")
    }

    // MARK: 戻る・飛ばす

    func testBackFromPasswordReturnsToInviteAndCanRescan() async {
        let (m, _) = makeModel()
        await m.handleScannedCode("gkx://invite?ok")
        XCTAssertTrue(m.canGoBack)
        m.goBack()
        XCTAssertEqual(m.step, .awaitingInvite)
        XCTAssertFalse(m.canGoBack)
        await m.handleScannedCode("gkx://invite?ok")
        if case .connected = m.step {} else { XCTFail("\(m.step)") }
    }

    func testCannotSkipPasswordOrKitSteps() async {
        let (m, b) = makeModel()
        await m.submitPassword() // 招待前
        XCTAssertEqual(b.submitCalls, 0)
        m.markKitSaved(.printed)
        m.confirmKit()
        await m.finish()
        XCTAssertEqual(b.finishCalls, 0)
        XCTAssertEqual(m.step, .awaitingInvite)
    }

    func testRegistrationUnconfirmedBlocksBackAndRetries() async {
        let (m, b) = makeModel()
        await m.handleScannedCode("gkx://invite?ok")
        m.displayName = "はな"; m.password = "x"; m.passwordConfirm = "x"
        b.submitResult = .registrationUnconfirmed
        await m.submitPassword()
        XCTAssertEqual(m.failure, .registrationUnconfirmed)
        guard case .connected(let c) = m.step else { return XCTFail("\(m.step)") }
        XCTAssertTrue(c.registrationUnconfirmed)
        XCTAssertFalse(m.canGoBack, "保留中の鍵を捨てないため戻れない")
        b.retryResult = nil
        await m.retryRegistration()
        if case .savingKit = m.step {} else { XCTFail("\(m.step)") }
    }

    // MARK: キット(Kotlin の KitSaveFlow は本物)

    /// 保存確認(SK と復旧コードの再入力)まで「完了」は押せず、backend の完了も呼ばれない(FR-009)。
    func testCannotFinishUntilKitConfirmed() async {
        let (m, b) = makeModel()
        await toKit(m)
        XCTAssertFalse(m.canFinish)
        await m.finish()
        XCTAssertEqual(b.finishCalls, 0)

        m.markKitSaved(.printed)
        guard case .savingKit(let p1) = m.step, case .savedClaimed(false, false, _) = p1.stage else { return XCTFail("\(m.step)") }
        XCTAssertFalse(m.canFinish)

        m.enteredSecretKey = "WRONG"; m.enteredRecoveryCode = "WRONG"
        m.confirmKit()
        guard case .savingKit(let p2) = m.step, case .savedClaimed(true, true, _) = p2.stage else { return XCTFail("\(m.step)") }
        XCTAssertFalse(m.canFinish)
        await m.finish()
        XCTAssertEqual(b.finishCalls, 0)
    }

    /// 印刷・PDF は区切り 1 つずつ、書き写しは全文を確かめる(人間の決定 2026-12-05)。
    func testPrintedKitAsksForOneGroupAndHandCopiedAsksForFullText() async {
        let (m, b) = makeModel()
        await toKit(m)
        m.markKitSaved(.printed)
        guard case .savingKit(let p) = m.step, case .savedClaimed(_, _, .groups(let skG, let rcG)) = p.stage else { return XCTFail("\(m.step)") }
        XCTAssertTrue((1...5).contains(skG) && (1...5).contains(rcG))
        let part = { (s: String, n: Int) in String(s.split(separator: "-")[n - 1]) }
        m.enteredSecretKey = part(b.kit.secretKeyDisplay, skG); m.enteredRecoveryCode = part(b.kit.recoveryCodeDisplay, rcG)
        m.confirmKit()
        guard case .savingKit(let q) = m.step else { return XCTFail("\(m.step)") }
        XCTAssertEqual(q.stage, .confirmed)

        m.restartKit()
        m.markKitSaved(.other)
        guard case .savingKit(let r) = m.step, case .savedClaimed(_, _, .full) = r.stage else { return XCTFail("\(m.step)") }
        m.enteredSecretKey = part(b.kit.secretKeyDisplay, 1); m.enteredRecoveryCode = part(b.kit.recoveryCodeDisplay, 1)
        m.confirmKit()
        guard case .savingKit(let t) = m.step, case .savedClaimed(true, true, .full) = t.stage else { return XCTFail("書き写しは区切りだけでは通らない: \(m.step)") }
    }

    func testCorrectReentryConfirmsAndFinishUnlocks() async {
        let (m, b) = makeModel()
        await toKit(m)
        m.markKitSaved(.file)
        m.enteredSecretKey = b.kit.secretKeyDisplay; m.enteredRecoveryCode = b.kit.recoveryCodeDisplay
        m.confirmKit()
        guard case .savingKit(let p) = m.step else { return XCTFail("\(m.step)") }
        XCTAssertEqual(p.stage, .confirmed)
        XCTAssertTrue(m.canFinish)
        b.finishResult = .unlocked
        await m.finish()
        XCTAssertEqual(b.finishCalls, 1)
        XCTAssertEqual(m.step, .finished)
    }

    func testMemberShowsAwaitingApprovalAfterFinish() async {
        let (m, b) = makeModel()
        await toKit(m)
        m.markKitSaved(.printed)
        m.enteredSecretKey = b.kit.secretKeyDisplay; m.enteredRecoveryCode = b.kit.recoveryCodeDisplay
        m.confirmKit()
        b.finishResult = .awaitingApproval
        await m.finish()
        XCTAssertEqual(m.step, .awaitingApproval)
    }

    func testFinishFailureKeepsKitStepAndAllowsRetry() async {
        let (m, b) = makeModel()
        await toKit(m)
        m.markKitSaved(.printed)
        m.enteredSecretKey = b.kit.secretKeyDisplay; m.enteredRecoveryCode = b.kit.recoveryCodeDisplay
        m.confirmKit()
        b.finishResult = .failed(.other)
        await m.finish()
        XCTAssertEqual(m.failure, .other)
        XCTAssertTrue(m.canFinish)
    }

    func testBackInKitStepStepsOneLevelAndNeverLeavesKit() async {
        let (m, b) = makeModel()
        await toKit(m)
        XCTAssertFalse(m.canGoBack, "キット表示の最初は戻れない(登録済み)")
        m.markKitSaved(.printed)
        XCTAssertTrue(m.canGoBack)
        m.goBack()
        guard case .savingKit(let p) = m.step else { return XCTFail("\(m.step)") }
        XCTAssertEqual(p.stage, .presented)
        m.markKitSaved(.other)
        m.restartKit()
        guard case .savingKit(let q) = m.step else { return XCTFail("\(m.step)") }
        XCTAssertEqual(q.stage, .presented)
        _ = b
    }

    func testKitTextCarriesBothLostWarning() async {
        let (m, _) = makeModel()
        await toKit(m)
        guard case .savingKit(let p) = m.step else { return XCTFail("\(m.step)") }
        XCTAssertTrue(p.kit.printableText.contains("両方をなくすと"))
        XCTAssertTrue(p.kit.printableText.contains("復旧できません"))
        XCTAssertTrue(p.kit.connectQrPayload.hasPrefix("gkx://connect?"))
        XCTAssertFalse(p.kit.connectQrPayload.contains(p.kit.secretKey), "接続 QR に SK を載せない")
        XCTAssertNotNil(KitDocument.qrImage(p.kit.connectQrPayload))
        XCTAssertGreaterThan(KitDocument.pdfData(for: p.kit).count, 100)
    }

    // MARK: 本物の AppFactory(通信しない範囲)

    func testLiveBackendRejectsGarbageInviteAndCannotFinishEarly() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("gkx-t51-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let runtime = try AppFactory(dataDirectory: dir.path).launch()
        defer { runtime.close() }
        guard let setup = (runtime.currentState as? AppStateNotEnrolled)?.setup else { return XCTFail("未導入のはず") }
        let backend = LiveOnboardingBackend(setup: setup)
        XCTAssertEqual(backend.step, .awaitingInvite)
        let f = await backend.scanInvite("not an invite")
        XCTAssertEqual(f, .invalidInvite(.notAnInvite))
        XCTAssertEqual(backend.step, .awaitingInvite)
        let r = await backend.finish()
        XCTAssertEqual(r, .failed(.invalidState))
        backend.back() // 何もしない(壊れない)
        XCTAssertEqual(backend.step, .awaitingInvite)
    }
}

/// 通信を伴う部分だけの模擬。キットの保存確認は Kotlin の本物の `KitSaveFlow` を使う。
@MainActor
final class FakeBackend: OnboardingBackend {
    var scanResult: OnboardingFailure?
    var submitResult: OnboardingFailure?
    var retryResult: OnboardingFailure?
    var finishResult: FinishResult = .unlocked
    private(set) var scanCalls = 0, submitCalls = 0, finishCalls = 0

    let kit = RecoveryKit(
        serverUrl: "https://gkx.example", spkiFingerprint: String(repeating: "A", count: 43) + "=", serverId: "sid-1",
        accountId: "00000000-0000-4000-8000-000000000001",
        // 区切りの確認(5 文字ずつ)を試せるよう、本物と同じ並び。チェック記号は合わないので全文の一致は模擬側で扱う
        secretKeyDisplay: "ABCDE-FGHJK-MNPQR-STVWX-YZ012-3U", recoveryCodeDisplay: "Z9Y8X-W7V6T-S5R4Q-P3N2M-K1J0H-G*",
        adminSignPk: KotlinByteArray(size: 32)
    )
    private lazy var kitFlow = KitSaveFlow(kit: kit)
    private var connected = false, unconfirmed = false, registered = false
    /// 本物の `KitSaveFlow` は実在する SK 形式(Codec)でしか一致しないので、完全一致の再入力は模擬側で確認済みにする。
    private var forcedConfirmed = false

    var step: OnboardingStep {
        if registered {
            let stage: KitStage = forcedConfirmed ? .confirmed : OnboardingMapper.stage(kitFlow.state)
            let s = OnboardingStateSavingKit(memberId: "m", role: .member, status: "pending", save: kitFlow.state)
            guard case .savingKit(let p) = OnboardingMapper.step(from: s) else { return .awaitingInvite }
            return .savingKit(KitProgress(role: p.role, status: p.status, kit: p.kit, stage: stage))
        }
        if connected { return .connected(ConnectedInfo(role: .member, serverHost: "gkx.example", registrationUnconfirmed: unconfirmed)) }
        return .awaitingInvite
    }

    func scanInvite(_ qrText: String) async -> OnboardingFailure? {
        scanCalls += 1
        if let f = scanResult { return f }
        connected = true
        return nil
    }

    func submitPassword(displayName: String, deviceName: String, masterPassword: String) async -> OnboardingFailure? {
        submitCalls += 1
        if let f = submitResult {
            if f == .registrationUnconfirmed { unconfirmed = true }
            return f
        }
        registered = true
        return nil
    }

    func retryRegistration() async -> OnboardingFailure? {
        if let f = retryResult { return f }
        unconfirmed = false; registered = true
        return nil
    }

    func markKitSaved(_ choice: KitSaveChoice) {
        kitFlow.markSaved(method: choice == .printed ? .printed : (choice == .file ? .file : .other))
    }

    func confirmKit(secretKey: String, recoveryCode: String) {
        kitFlow.confirm(enteredSecretKey: secretKey, enteredRecoveryCode: recoveryCode)
        if secretKey == kit.secretKeyDisplay && recoveryCode == kit.recoveryCodeDisplay { forcedConfirmed = true }
    }

    func restartKit() { forcedConfirmed = false; kitFlow.restart() }

    func back() {
        if registered { forcedConfirmed = false; kitFlow.back() } else if connected && !unconfirmed { connected = false }
    }

    func finish() async -> FinishResult {
        finishCalls += 1
        return finishResult
    }
}
