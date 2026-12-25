import Foundation
import GkxApp

/// 解錠の失敗の種類(画面の文言を選ぶ)。
enum UnlockFailure: Equatable {
    case wrongCredentials
    /// SK は端末に置いたものを使った(入力はマスターパスワードだけ)。
    case wrongPassword
    case invalidSecretKey
    case emptyPassword
    case network
    case tlsPinMismatch
    case memberDisabled
    case rateLimited
    case serverUpdateRequired
    case appUpdateRequired
    /// 端末鍵の保管先(Keychain)が使えない。
    case deviceKeyUnavailable
    case biometricCancelled
    case biometricUnavailable
    case biometricKeyMismatch
    case notLocked
    case other

    var message: String {
        switch self {
        case .wrongCredentials: return "マスターパスワードかシークレットキーが違います。"
        case .wrongPassword: return "マスターパスワードが違います。"
        case .invalidSecretKey: return "シークレットキーの形式が正しくありません。"
        case .emptyPassword: return "マスターパスワードを入力してください。"
        case .network: return "サーバーに接続できません。接続を確かめてからもう一度お試しください。"
        case .tlsPinMismatch: return "サーバーの証明書が登録時と一致しません。接続先を確かめてください。"
        case .memberDisabled: return "この端末は無効化されています。管理者に確認してください。"
        case .rateLimited: return "試行が多すぎます。しばらくしてからもう一度お試しください。"
        case .serverUpdateRequired: return "サーバーの更新が必要です。管理者に連絡してください。"
        case .appUpdateRequired: return "アプリの更新が必要です。"
        case .deviceKeyUnavailable: return "この端末の鍵を使えません。もう一度お試しください。"
        case .biometricCancelled: return "\(BiometryWording.name) で解錠できませんでした。もう一度試すか、パスワードで解錠してください。"
        case .biometricUnavailable: return "\(BiometryWording.name) は使えません。パスワードで解錠してください。"
        case .biometricKeyMismatch: return "\(BiometryWording.name) の鍵を確認できませんでした。パスワードで解錠してください。"
        case .notLocked: return "いまは解錠できない状態です。"
        case .other: return "解錠できませんでした。もう一度お試しください。"
        }
    }
}

enum UnlockResult: Equatable {
    case unlocked
    case failure(UnlockFailure)
}

/// 解錠の操作(実体は `UnlockGate`)。画面の状態機械をテストできるよう、Kotlin の型から切り離す。
@MainActor
protocol UnlockActions {
    /// この端末で Face ID の解錠が使え、鍵を預かっているか。
    var isBiometricAvailable: Bool { get }
    /// 生体の登録が変わって預けた鍵を捨てたか(再設定の案内を出す)。
    var biometryInvalidated: Bool { get }
    /// 「次回から Face ID で解錠する」を出してよいか(生体が登録済みか)。
    var canOfferBiometrics: Bool { get }
    /// この端末にシークレットキーが置いてあるか(あれば、パスワードでの解錠で SK を入力させない)。
    var hasSavedSecretKey: Bool { get }
    /// `secretKey` が空なら端末に置いた SK を使う。
    func unlockWithPassword(secretKey: String, masterPassword: String, enableBiometrics: Bool) async -> UnlockResult
    func unlockWithBiometrics() async -> UnlockResult
}

/// `UnlockGate` を `UnlockActions` に包む。
@MainActor
struct GateUnlockActions: UnlockActions {
    let gate: UnlockGate
    var canOffer: () -> Bool = { LAContextAuthenticator().canEvaluate() }
    var invalidation: (String) -> Bool = { BiometricInvalidation.isInvalidated(memberId: $0) }

    var isBiometricAvailable: Bool { gate.isBiometricAvailable }
    var biometryInvalidated: Bool { invalidation(gate.memberId) }
    var canOfferBiometrics: Bool { canOffer() }
    var hasSavedSecretKey: Bool { gate.hasSavedSecretKey }

    func unlockWithPassword(secretKey: String, masterPassword: String, enableBiometrics: Bool) async -> UnlockResult {
        do {
            return Self.map(try await gate.unlockWithPassword(secretKey: secretKey, masterPassword: masterPassword, enableBiometrics: enableBiometrics))
        } catch {
            return .failure(.other)
        }
    }

    func unlockWithBiometrics() async -> UnlockResult {
        do { return Self.map(try await gate.unlockWithBiometrics()) } catch { return .failure(.other) }
    }

    static func map(_ result: AppResult) -> UnlockResult {
        guard let err = result as? AppResultErr else { return result is AppResultOk<AnyObject> ? .unlocked : .failure(.other) }
        switch err.error {
        case is AppErrorBiometricCancelled: return .failure(.biometricCancelled)
        case is AppErrorBiometricUnavailable: return .failure(.biometricUnavailable)
        case is AppErrorBiometricKeyMismatch: return .failure(.biometricKeyMismatch)
        case is AppErrorInvalidState: return .failure(.notLocked)
        case let e as AppErrorOnboarding: return .failure(map(e.error))
        default: return .failure(.other)
        }
    }

    static func map(_ error: OnboardingError) -> UnlockFailure {
        switch error {
        case is OnboardingErrorWrongCredentials: return .wrongCredentials
        case is OnboardingErrorInvalidSecretKey: return .invalidSecretKey
        case is OnboardingErrorEmptyPassword: return .emptyPassword
        case is OnboardingErrorNetwork: return .network
        case is OnboardingErrorTlsPinMismatch: return .tlsPinMismatch
        case is OnboardingErrorMemberDisabled: return .memberDisabled
        case is OnboardingErrorRateLimited: return .rateLimited
        case is OnboardingErrorServerUpdateRequired: return .serverUpdateRequired
        case is OnboardingErrorAppUpdateRequired: return .appUpdateRequired
        case is OnboardingErrorDeviceKeyUnavailable: return .deviceKeyUnavailable
        default: return .other
        }
    }
}

/// 共有の状態が `Locked` でないとき(DEBUG の起動引数で画面だけ出す場合など)の口。解錠はしない。
@MainActor
struct NoGateUnlockActions: UnlockActions {
    var isBiometricAvailable: Bool { false }
    var biometryInvalidated: Bool { false }
    var canOfferBiometrics: Bool { false }
    var hasSavedSecretKey: Bool { false }
    func unlockWithPassword(secretKey: String, masterPassword: String, enableBiometrics: Bool) async -> UnlockResult { .failure(.notLocked) }
    func unlockWithBiometrics() async -> UnlockResult { .failure(.notLocked) }
}

/// 解錠画面の状態。解錠そのものの成否は `AppRuntime.watchState` → `AppRouter.phase` で画面が切り替わる。
/// ここは入力・進行中・エラー表示だけを持つ。
@MainActor
final class UnlockModel: ObservableObject {
    @Published var secretKey = ""
    @Published var masterPassword = ""
    @Published var enableBiometrics = true
    @Published private(set) var isWorking = false
    @Published private(set) var failure: UnlockFailure?
    /// パスワード入力を前面に出すか(Face ID が使えない・失敗したとき)。
    @Published private(set) var showsPasswordForm: Bool
    /// 生体登録の変更で Face ID の鍵を捨てた。マスターパスワード + SK で解錠すると Face ID を再設定できる。
    @Published private(set) var needsBiometricReenroll: Bool
    /// 端末に置いた SK を使う(SK の欄を出さない)。
    let usesSavedSecretKey: Bool

    private let actions: UnlockActions
    private var didAutoPrompt = false

    init(actions: UnlockActions) {
        self.actions = actions
        self.needsBiometricReenroll = actions.biometryInvalidated
        self.showsPasswordForm = !actions.isBiometricAvailable
        self.usesSavedSecretKey = actions.hasSavedSecretKey
    }

    var canUseBiometrics: Bool { actions.isBiometricAvailable }
    var offersBiometricEnrollment: Bool { actions.canOfferBiometrics }
    var canSubmitPassword: Bool { !isWorking && (usesSavedSecretKey || !secretKey.isEmpty) && !masterPassword.isEmpty }

    /// 画面を開いたときに Face ID を 1 回だけ自動で出す。
    func promptBiometricsOnAppear() async {
        guard canUseBiometrics, !didAutoPrompt else { return }
        didAutoPrompt = true
        await unlockWithBiometrics()
    }

    func unlockWithBiometrics() async {
        guard !isWorking else { return }
        isWorking = true
        failure = nil
        let result = await actions.unlockWithBiometrics()
        isWorking = false
        switch result {
        case .unlocked:
            finishUnlocked()
        case .failure(let f):
            // 失敗・取り消しでは解錠しない。パスワードに切り替えられるようにする。
            failure = f
            showsPasswordForm = true
            needsBiometricReenroll = actions.biometryInvalidated
        }
    }

    func revealPasswordForm() { showsPasswordForm = true }

    func unlockWithPassword() async {
        guard canSubmitPassword else { return }
        isWorking = true
        failure = nil
        let result = await actions.unlockWithPassword(
            secretKey: usesSavedSecretKey ? "" : secretKey.trimmingCharacters(in: .whitespacesAndNewlines),
            masterPassword: masterPassword,
            enableBiometrics: enableBiometrics && actions.canOfferBiometrics
        )
        isWorking = false
        switch result {
        case .unlocked:
            finishUnlocked()
        case .failure(let f):
            failure = (f == .wrongCredentials && usesSavedSecretKey) ? .wrongPassword : f
            masterPassword = ""
        }
    }

    private func finishUnlocked() {
        secretKey = ""
        masterPassword = ""
        failure = nil
        needsBiometricReenroll = false
    }
}
