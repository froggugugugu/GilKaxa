import Foundation

/// キットの保存の確認の口(表示 → 保存したと申告 → 再入力で確認)。照合の規則は Kotlin の `KitSaveFlow` が持つ。
@MainActor
protocol KitSaveDriver: AnyObject {
    var kit: KitSnapshot { get }
    var stage: KitStage { get }
    func markSaved(_ choice: KitSaveChoice)
    func confirm(secretKey: String, recoveryCode: String)
    func restart()
    func back()
}

/// テストと DEBUG の見本用(全文の一致だけを見る。本物の照合は Kotlin)。
@MainActor
final class PlainKitSaveDriver: KitSaveDriver {
    let kit: KitSnapshot
    private(set) var stage: KitStage = .presented

    init(kit: KitSnapshot = KitSnapshot(printableText: "kit", connectQrPayload: "gkx://connect?v=1", secretKey: "SK-DEMO", recoveryCode: "RC-DEMO")) {
        self.kit = kit
    }

    func markSaved(_ choice: KitSaveChoice) {
        if stage == .presented { stage = .savedClaimed(secretKeyMismatch: false, recoveryCodeMismatch: false, check: .full) }
    }

    func confirm(secretKey: String, recoveryCode: String) {
        guard case .savedClaimed = stage else { return }
        let sk = secretKey == kit.secretKey
        let rc = recoveryCode == kit.recoveryCode
        stage = sk && rc ? .confirmed : .savedClaimed(secretKeyMismatch: !sk, recoveryCodeMismatch: !rc, check: .full)
    }

    func restart() { stage = .presented }

    func back() {
        switch stage {
        case .savedClaimed: stage = .presented
        case .confirmed: stage = .savedClaimed(secretKeyMismatch: false, recoveryCodeMismatch: false, check: .full)
        case .presented: break
        }
    }
}

/// 家族リカバリーで作り直したキットを、導入と同じ保存の画面(`KitStep`)に通すための口。
/// 登録はもう済んでいるので、使うのはキットの段だけ。保存を確認して「完了」を押すと `onFinished` を呼ぶ。
@MainActor
final class RecoveredKitBackend: OnboardingBackend, Identifiable {
    private let driver: KitSaveDriver
    private let onFinished: () -> Void

    init(driver: KitSaveDriver, onFinished: @escaping () -> Void) {
        self.driver = driver
        self.onFinished = onFinished
    }

    var step: OnboardingStep {
        .savingKit(KitProgress(role: .admin, status: "active", kit: driver.kit, stage: driver.stage))
    }

    func scanInvite(_ qrText: String) async -> OnboardingFailure? { .invalidState }
    func submitPassword(displayName: String, deviceName: String, masterPassword: String) async -> OnboardingFailure? { .invalidState }
    func retryRegistration() async -> OnboardingFailure? { .invalidState }
    func markKitSaved(_ choice: KitSaveChoice) { driver.markSaved(choice) }
    func confirmKit(secretKey: String, recoveryCode: String) { driver.confirm(secretKey: secretKey, recoveryCode: recoveryCode) }
    func restartKit() { driver.restart() }
    func back() { driver.back() }

    func finish() async -> FinishResult {
        guard driver.stage == .confirmed else { return .failed(.invalidState) }
        onFinished()
        return .unlocked
    }
}
