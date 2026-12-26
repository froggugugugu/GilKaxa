import Foundation
import GkxApp

/// 導入フローの口。画面の状態(ViewModel)はこの protocol にだけ依存する。
/// 本番は Kotlin の `OnboardingFlow` / `AppSetup` を包んだ `LiveOnboardingBackend`。テストは差し替える。
@MainActor
protocol OnboardingBackend: AnyObject {
    var step: OnboardingStep { get }
    func scanInvite(_ qrText: String) async -> OnboardingFailure?
    func submitPassword(displayName: String, deviceName: String, masterPassword: String) async -> OnboardingFailure?
    func retryRegistration() async -> OnboardingFailure?
    func markKitSaved(_ choice: KitSaveChoice)
    func confirmKit(secretKey: String, recoveryCode: String)
    func restartKit()
    func back()
    /// キットの保存確認が済んでいるときだけ導入を完了する(`next()` → `finishOnboarding()`。直後の同期は Kotlin の自動同期)。
    func finish() async -> FinishResult
}

/// Kotlin の型 → 画面用の値。
enum OnboardingMapper {
    static func step(from state: OnboardingState) -> OnboardingStep {
        switch state {
        case let s as OnboardingStateConnected:
            return .connected(ConnectedInfo(
                role: role(s.invite.role),
                serverHost: URL(string: s.invite.serverUrl)?.host ?? s.invite.serverUrl,
                registrationUnconfirmed: s.registrationUnconfirmed
            ))
        case let s as OnboardingStateSavingKit:
            let kit = s.save.kit
            return .savingKit(KitProgress(
                role: role(s.role),
                status: s.status,
                kit: KitSnapshot(
                    printableText: kit.printableText(),
                    connectQrPayload: kit.connectQrPayload(),
                    secretKey: kit.secretKeyDisplay,
                    recoveryCode: kit.recoveryCodeDisplay
                ),
                stage: stage(s.save)
            ))
        case is OnboardingStateDone:
            return .finished
        default:
            return .awaitingInvite
        }
    }

    static func stage(_ s: KitSaveState) -> KitStage {
        switch s {
        case let c as KitSaveStateSavedClaimed:
            return .savedClaimed(secretKeyMismatch: c.secretKeyMismatch, recoveryCodeMismatch: c.recoveryCodeMismatch, check: check(c.check))
        case is KitSaveStateConfirmed, is KitSaveStateCompleted:
            return .confirmed
        default:
            return .presented
        }
    }

    static func check(_ c: KitCheck) -> KitCheckRange {
        if let g = c as? KitCheckGroups { return .groups(secretKey: Int(g.secretKeyGroup), recoveryCode: Int(g.recoveryCodeGroup)) }
        return .full
    }

    static func role(_ r: InviteRole) -> OnboardingRole { r == .admin ? .admin : .member }

    static func failure(_ e: OnboardingError) -> OnboardingFailure {
        switch e {
        case let i as OnboardingErrorInvalidInvite: return .invalidInvite(problem(i.reason))
        case is OnboardingErrorTlsPinMismatch: return .tlsPinMismatch
        case is OnboardingErrorInviteRejected: return .inviteRejected
        case is OnboardingErrorAdminExists: return .adminExists
        case is OnboardingErrorNetwork: return .network
        case is OnboardingErrorAppUpdateRequired: return .appUpdateRequired
        case is OnboardingErrorServerUpdateRequired: return .serverUpdateRequired
        case is OnboardingErrorServerIdMismatch: return .serverIdMismatch
        case is OnboardingErrorRateLimited: return .rateLimited
        case is OnboardingErrorRegistrationUnconfirmed: return .registrationUnconfirmed
        case is OnboardingErrorEmptyPassword: return .emptyPassword
        case is OnboardingErrorKdfParamsOutOfRange: return .kdfParamsOutOfRange
        case is OnboardingErrorConflict: return .conflict
        case is OnboardingErrorCorruptedKeys: return .corruptedResponse
        case is OnboardingErrorInvalidSecretKey: return .invalidSecretKey
        case is OnboardingErrorInvalidRecoveryCode: return .invalidRecoveryCode
        case is OnboardingErrorWrongCredentials: return .wrongCredentials
        case is OnboardingErrorRecoveryFailed: return .recoveryFailed
        case is OnboardingErrorMemberDisabled: return .memberDisabled
        case is OnboardingErrorDeviceKeyUnavailable: return .deviceKeyUnavailable
        case let i as OnboardingErrorInvalidInput:
            switch i.field {
            case "state": return .invalidState
            case "connect_qr": return .invalidConnectQr
            default: return .other
            }
        default: return .other
        }
    }

    static func failure(_ e: AppError) -> OnboardingFailure {
        switch e {
        case let o as AppErrorOnboarding: return failure(o.error)
        case is AppErrorInvalidState: return .invalidState
        default: return .other
        }
    }

    static func problem(_ r: InviteQrError) -> InviteProblem {
        switch r {
        case .notAnInvite: return .notAnInvite
        case .unsupportedVersion: return .unsupportedVersion
        case .malformed: return .malformed
        case .missingServerUrl, .missingFingerprint, .missingServerId, .missingToken, .missingAdminKey: return .incomplete
        default: return .invalidField
        }
    }
}

/// 本番の口。`AppSetup`(未導入のときの操作)を包む。
@MainActor
final class LiveOnboardingBackend: OnboardingBackend {
    private let setup: AppSetup
    private var flow: OnboardingFlow { setup.onboarding }
    /// `next()` の直前のメンバー状態(承認待ちの判定に使う。完了後は状態が Done になり値を失うため)。
    private var lastStatus = ""

    init(setup: AppSetup) { self.setup = setup }

    var step: OnboardingStep { OnboardingMapper.step(from: flow.state) }

    func scanInvite(_ qrText: String) async -> OnboardingFailure? {
        await run { try await self.flow.scanInvite(qrText: qrText) }
    }

    func submitPassword(displayName: String, deviceName: String, masterPassword: String) async -> OnboardingFailure? {
        await run { try await self.flow.submitPassword(displayName: displayName, deviceName: deviceName, masterPassword: masterPassword) }
    }

    func retryRegistration() async -> OnboardingFailure? {
        await run { try await self.flow.retryRegistration() }
    }

    private func run(_ body: () async throws -> OnboardingResult) async -> OnboardingFailure? {
        do {
            if let err = try await body() as? OnboardingResultErr { return OnboardingMapper.failure(err.error) }
            return nil
        } catch {
            return .other
        }
    }

    func markKitSaved(_ choice: KitSaveChoice) {
        switch choice {
        case .printed: flow.markKitSaved(method: .printed)
        case .file: flow.markKitSaved(method: .file)
        case .other: flow.markKitSaved(method: .other)
        }
    }

    func confirmKit(secretKey: String, recoveryCode: String) {
        flow.confirmKit(enteredSecretKey: secretKey, enteredRecoveryCode: recoveryCode)
    }

    func restartKit() { flow.restartKit() }
    func back() { flow.back() }

    func finish() async -> FinishResult {
        if case .savingKit(let p) = step { lastStatus = p.status }
        // 完了処理が失敗して再試行するときは、すでに Done なので `next()` は呼ばない。
        if !(flow.state is OnboardingStateDone), !flow.next() { return .failed(.invalidState) }
        // 導入の直後から Face ID で戻れるよう、生体が使えるなら鍵を預ける(SK は Kotlin 側が端末に置く)
        let result = setup.finishOnboarding(enableBiometrics: LAContextAuthenticator().canEvaluate())
        if let err = result as? AppResultErr { return .failed(OnboardingMapper.failure(err.error)) }
        // 直後の同期は Kotlin 側の自動同期が行う(解錠の直後。承認待ちなら AwaitingApproval になる。結果は同期状態の購読で見る)。
        return lastStatus == "active" ? .unlocked : .awaitingApproval
    }
}
