import Combine
import Foundation
import UIKit

/// 導入画面の状態。手順の正しさ(戻る・飛ばす)は Kotlin の状態機械(`OnboardingFlow`)が守り、
/// ここはその状態を写して入力値・通信中・エラー表示を持つ。画面は `backend.step` を直接信用して描く。
@MainActor
final class OnboardingViewModel: ObservableObject {
    @Published private(set) var step: OnboardingStep
    @Published private(set) var failure: OnboardingFailure?
    @Published private(set) var isBusy = false

    @Published var displayName = ""
    @Published var deviceName: String
    @Published var password = ""
    @Published var passwordConfirm = ""
    @Published var enteredSecretKey = ""
    @Published var enteredRecoveryCode = ""
    /// DEBUG のテスト用: 招待 QR の文字列を貼る欄(本番ビルドでは画面に出さない)。
    @Published var pastedInvite = ""

    private let backend: OnboardingBackend
    /// 拒否された QR を、エラーを閉じるか別の QR を読むまで再処理しない(カメラは同じコードを連続で返す)。
    private var rejectedCode: String?

    init(backend: OnboardingBackend, deviceName: String = UIDevice.current.name) {
        self.backend = backend
        self.step = backend.step
        self.deviceName = deviceName
    }

    // MARK: 派生

    var strength: PasswordStrength { PasswordStrength.evaluate(password) }
    var passwordsMatch: Bool { !passwordConfirm.isEmpty && password == passwordConfirm }
    var canSubmitPassword: Bool {
        !isBusy && !password.isEmpty && passwordsMatch
            && !displayName.trimmingCharacters(in: .whitespaces).isEmpty
            && !deviceName.trimmingCharacters(in: .whitespaces).isEmpty
    }

    /// 戻れるのは、招待の読み直し(登録前)とキットの一段戻しだけ。登録の保留中・キット表示の最初・完了後は戻れない。
    var canGoBack: Bool {
        guard !isBusy else { return false }
        switch step {
        case .connected(let c): return !c.registrationUnconfirmed
        case .savingKit(let p): return p.stage != .presented
        default: return false
        }
    }

    /// キットの保存確認が済むまで「完了」を押せない(FR-009)。
    var canFinish: Bool {
        if case .savingKit(let p) = step, p.stage == .confirmed, !isBusy { return true }
        return false
    }

    var canConfirmKit: Bool {
        guard !isBusy, case .savingKit(let p) = step, case .savedClaimed = p.stage else { return false }
        return !enteredSecretKey.trimmingCharacters(in: .whitespaces).isEmpty
            && !enteredRecoveryCode.trimmingCharacters(in: .whitespaces).isEmpty
    }

    // MARK: 操作

    func dismissFailure() {
        failure = nil
        rejectedCode = nil
    }

    /// カメラまたは(DEBUG の)貼り付けから届いた招待 QR の文字列。
    func handleScannedCode(_ text: String) async {
        guard case .awaitingInvite = step, !isBusy, text != rejectedCode else { return }
        isBusy = true
        failure = nil
        let f = await backend.scanInvite(text)
        isBusy = false
        failure = f
        rejectedCode = f == nil ? nil : text
        sync()
    }

    func submitPassword() async {
        guard case .connected(let c) = step, !c.registrationUnconfirmed, canSubmitPassword else { return }
        isBusy = true
        failure = nil
        let f = await backend.submitPassword(
            displayName: displayName.trimmingCharacters(in: .whitespaces),
            deviceName: deviceName.trimmingCharacters(in: .whitespaces),
            masterPassword: password
        )
        isBusy = false
        failure = f
        if f == nil { password = ""; passwordConfirm = "" }
        sync()
    }

    func retryRegistration() async {
        guard case .connected(let c) = step, c.registrationUnconfirmed, !isBusy else { return }
        isBusy = true
        failure = nil
        let f = await backend.retryRegistration()
        isBusy = false
        failure = f
        if f == nil { password = ""; passwordConfirm = "" }
        sync()
    }

    func markKitSaved(_ choice: KitSaveChoice) {
        guard case .savingKit = step, !isBusy else { return }
        failure = nil
        backend.markKitSaved(choice)
        sync()
    }

    func confirmKit() {
        guard canConfirmKit else { return }
        backend.confirmKit(secretKey: enteredSecretKey, recoveryCode: enteredRecoveryCode)
        sync()
        if case .savingKit(let p) = step, p.stage == .confirmed { enteredSecretKey = ""; enteredRecoveryCode = "" }
    }

    func restartKit() {
        guard case .savingKit = step, !isBusy else { return }
        backend.restartKit()
        enteredSecretKey = ""
        enteredRecoveryCode = ""
        sync()
    }

    func goBack() {
        guard canGoBack else { return }
        failure = nil
        rejectedCode = nil
        backend.back()
        enteredSecretKey = ""
        enteredRecoveryCode = ""
        sync()
    }

    func finish() async {
        guard canFinish else { return }
        isBusy = true
        failure = nil
        let r = await backend.finish()
        isBusy = false
        switch r {
        case .unlocked: step = .finished
        case .awaitingApproval: step = .awaitingApproval
        case .failed(let f): failure = f; sync()
        }
    }

    private func sync() { step = backend.step }
}
