import Combine
import GkxApp
import SwiftUI

/// リカバリーキットを使う 2 つの入口(FR-009 / FR-014。`ops/recovery-device.md`・`ops/recovery-password.md`)。
/// - `newDevice`: マスターパスワードを覚えている人が、端末を失くした・買い替えたときに、この端末を新しく登録する
/// - `recover`: マスターパスワードを忘れた人が、キットの復旧コードと新しいパスワードで復旧する(管理者の承認は要らない)
/// どちらもキットの「サーバー接続 QR」で接続先と指紋を固定する。サーバー URL の手入力欄は作らない(FR-002)。
enum KitAccessMode: String, Identifiable {
    case newDevice
    case recover

    var id: String { rawValue }

    var title: String {
        switch self {
        case .newDevice: return "キットで新しい端末を登録"
        case .recover: return "マスターパスワードを忘れた"
        }
    }
}

/// キットの入口の口。本番は `AppSetup` を包む。テストは差し替える。
@MainActor
protocol KitAccessBackend: AnyObject {
    /// サーバー接続 QR として解釈できればサーバーの URL(表示用)。通信しない。
    func serverUrl(ofConnectQr text: String) -> String?
    func enroll(connectQr: String, secretKey: String, masterPassword: String, deviceName: String) async -> OnboardingFailure?
    func recover(connectQr: String, secretKey: String, recoveryCode: String, newPassword: String, deviceName: String) async -> OnboardingFailure?
}

@MainActor
final class LiveKitAccessBackend: KitAccessBackend {
    private let setup: AppSetup

    init(setup: AppSetup) { self.setup = setup }

    func serverUrl(ofConnectQr text: String) -> String? { setup.connectQrServerUrl(connectQr: text) }

    func enroll(connectQr: String, secretKey: String, masterPassword: String, deviceName: String) async -> OnboardingFailure? {
        await run {
            try await self.setup.enrollWithKit(
                connectQr: connectQr, secretKey: secretKey, masterPassword: masterPassword, deviceName: deviceName,
                enableBiometrics: LAContextAuthenticator().canEvaluate()
            )
        }
    }

    func recover(connectQr: String, secretKey: String, recoveryCode: String, newPassword: String, deviceName: String) async -> OnboardingFailure? {
        await run {
            try await self.setup.recoverWithKit(
                connectQr: connectQr, secretKey: secretKey, recoveryCode: recoveryCode, newPassword: newPassword, deviceName: deviceName,
                enableBiometrics: LAContextAuthenticator().canEvaluate()
            )
        }
    }

    /// 成功すると Kotlin 側が解錠中(Unlocked)にし、画面の切り替えは `AppRouter` が行う。
    private func run(_ body: () async throws -> AppResult) async -> OnboardingFailure? {
        do {
            if let err = try await body() as? AppResultErr { return OnboardingMapper.failure(err.error) }
            return nil
        } catch {
            return .other
        }
    }
}

@MainActor
final class KitAccessViewModel: ObservableObject {
    let mode: KitAccessMode
    @Published private(set) var connectQr: String?
    @Published private(set) var serverHost = ""
    @Published private(set) var failure: OnboardingFailure?
    @Published private(set) var isBusy = false
    /// 成功した(画面は Kotlin の状態の変化で切り替わる。それまでの間、入力を受け付けない)。
    @Published private(set) var succeeded = false

    @Published var secretKey = ""
    @Published var recoveryCode = ""
    @Published var password = ""
    @Published var passwordConfirm = ""
    @Published var deviceName: String
    #if DEBUG
    /// DEBUG のテスト用: サーバー接続 QR の文字列を貼る欄(本番ビルドには無い)。
    @Published var pastedQr = ""
    #endif

    private let backend: KitAccessBackend
    /// 拒否した QR は、エラーを閉じるか別の QR を読むまで再処理しない(カメラは同じコードを連続で返す)。
    private var rejectedCode: String?

    init(mode: KitAccessMode, backend: KitAccessBackend, deviceName: String = PlatformDevice.name) {
        self.mode = mode
        self.backend = backend
        self.deviceName = deviceName
    }

    var strength: PasswordStrength { PasswordStrength.evaluate(password) }
    var passwordsMatch: Bool { !passwordConfirm.isEmpty && password == passwordConfirm }
    /// 復旧では新しいパスワードを決めるので、確認の入力を求める。新しい端末の登録では今のパスワードを 1 回入れる。
    var needsConfirm: Bool { mode == .recover }

    var canSubmit: Bool {
        guard !isBusy, !succeeded, connectQr != nil else { return false }
        let filled = !secretKey.trimmingCharacters(in: .whitespaces).isEmpty
            && !password.isEmpty
            && !deviceName.trimmingCharacters(in: .whitespaces).isEmpty
        switch mode {
        case .newDevice: return filled
        case .recover: return filled && !recoveryCode.trimmingCharacters(in: .whitespaces).isEmpty && passwordsMatch
        }
    }

    func dismissFailure() {
        failure = nil
        rejectedCode = nil
    }

    /// カメラまたは(DEBUG の)貼り付けから届いた文字列。サーバー接続 QR なら次の入力へ進む。
    func handleScannedCode(_ text: String) {
        guard connectQr == nil, !isBusy, text != rejectedCode else { return }
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let url = backend.serverUrl(ofConnectQr: trimmed) else {
            failure = .invalidConnectQr
            rejectedCode = text
            return
        }
        failure = nil
        connectQr = trimmed
        serverHost = URL(string: url)?.host ?? url
    }

    /// QR を読み直す(入力した値は消す)。
    func rescan() {
        guard !isBusy, !succeeded else { return }
        connectQr = nil
        serverHost = ""
        clearSecrets()
        failure = nil
        rejectedCode = nil
    }

    func submit() async {
        guard canSubmit, let qr = connectQr else { return }
        isBusy = true
        failure = nil
        let f: OnboardingFailure?
        switch mode {
        case .newDevice:
            f = await backend.enroll(connectQr: qr, secretKey: secretKey, masterPassword: password, deviceName: deviceName)
        case .recover:
            f = await backend.recover(connectQr: qr, secretKey: secretKey, recoveryCode: recoveryCode, newPassword: password, deviceName: deviceName)
        }
        isBusy = false
        failure = f
        if f == nil {
            succeeded = true
            clearSecrets()
        } else {
            // 打ち間違いを直せるよう SK と RC は残し、パスワードだけ消す
            password = ""
            passwordConfirm = ""
        }
    }

    private func clearSecrets() {
        secretKey = ""
        recoveryCode = ""
        password = ""
        passwordConfirm = ""
    }
}

struct KitAccessView: View {
    @StateObject private var model: KitAccessViewModel
    let onCancel: () -> Void

    init(mode: KitAccessMode, backend: KitAccessBackend, onCancel: @escaping () -> Void) {
        _model = StateObject(wrappedValue: KitAccessViewModel(mode: mode, backend: backend))
        self.onCancel = onCancel
    }

    var body: some View { KitAccessContent(model: model, onCancel: onCancel) }
}

struct KitAccessContent: View {
    @ObservedObject var model: KitAccessViewModel
    let onCancel: () -> Void
    @State private var camera: CameraStatus = .checking

    var body: some View {
        NavigationStack {
            Form {
                if let f = model.failure {
                    Section { FailureBanner(failure: f, kit: true) { model.dismissFailure() } }
                        .listRowBackground(Color.clear)
                        .listRowInsets(EdgeInsets())
                }
                if model.connectQr == nil { scanSections } else { formSections }
            }
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("キャンセル", action: onCancel)
                        .disabled(model.isBusy || model.succeeded)
                        .accessibilityIdentifier("kitAccess.cancel")
                }
                ToolbarItem(placement: .principal) {
                    Text(model.mode.title).font(.headline).foregroundStyle(Theme.Palette.primaryText)
                        .accessibilityAddTraits(.isHeader)
                        .accessibilityIdentifier("kitAccess.title")
                }
            }
        }
        .overlay {
            if model.isBusy { BusyOverlay() }
            if model.succeeded { BusyOverlay(text: "解錠しています…").accessibilityIdentifier("kitAccess.succeeded") }
        }
    }

    // MARK: 1. キットの QR

    @ViewBuilder private var scanSections: some View {
        Section {
            VStack(alignment: .leading, spacing: Theme.Spacing.s) {
                Text("サーバー接続 QR を読み取る").font(.title2.bold()).foregroundStyle(Theme.Palette.primaryText)
                    .accessibilityAddTraits(.isHeader)
                Text(scanHint).font(.body).foregroundStyle(Theme.Palette.secondaryText)
            }
        }
        .listRowBackground(Color.clear)
        .listRowInsets(EdgeInsets())
        Section {
            scanner
                .frame(height: 280)
                .frame(maxWidth: .infinity)
                .accessibilityLabel("サーバー接続 QR の読み取り枠")
                .accessibilityIdentifier("kitAccess.scanner")
        }
        .listRowInsets(EdgeInsets())
        #if DEBUG
        Section("テスト用(DEBUG ビルドのみ)") {
            TextField("サーバー接続 QR の文字列を貼り付け", text: $model.pastedQr, axis: .vertical)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .accessibilityIdentifier("kitAccess.debug.qrText")
            Button("この QR を使う") { model.handleScannedCode(model.pastedQr) }
                .disabled(model.pastedQr.isEmpty)
                .accessibilityIdentifier("kitAccess.debug.qrSubmit")
        }
        #endif
    }

    private var scanHint: String {
        switch model.mode {
        case .newDevice:
            return "マスターパスワードを覚えている場合の手順です。印刷したリカバリーキットのサーバー接続 QR \(QRScanWording.howTo)サーバーの URL は入力しません。"
        case .recover:
            return "印刷したリカバリーキットのサーバー接続 QR \(QRScanWording.howTo)復旧には、キットのシークレットキーと復旧コードが要ります。管理者の承認は要りませんが、復旧したことは管理者の画面に記録されます。"
        }
    }

    @ViewBuilder private var scanner: some View {
        switch camera {
        case .denied:
            Text("カメラの使用が許可されていません。設定アプリで GilKaxa のカメラを許可してください。")
                .font(.subheadline).foregroundStyle(Theme.Palette.primaryText).multilineTextAlignment(.center).padding(Theme.Spacing.m)
        case .unavailable:
            Text("この端末ではカメラを使えません。")
                .font(.subheadline).foregroundStyle(Theme.Palette.primaryText).padding(Theme.Spacing.m)
        case .checking, .running:
            QRScannerView(isPaused: model.isBusy || model.failure != nil, onStatus: { camera = $0 }, onCode: { code in
                model.handleScannedCode(code)
            })
        }
    }

    // MARK: 2. キットの値とパスワード

    @ViewBuilder private var formSections: some View {
        Section {
            Text("接続先: \(model.serverHost)").foregroundStyle(Theme.Palette.primaryText)
                .accessibilityIdentifier("kitAccess.serverHost")
            Button("QR を読み直す") { model.rescan() }
                .disabled(model.isBusy || model.succeeded)
                .accessibilityIdentifier("kitAccess.rescan")
        } footer: {
            Text("接続先の指紋は、登録のときにキットの値と照合します。一致しなければ接続を中止します。")
        }

        Section {
            secretField("シークレットキー", text: $model.secretKey, id: "kitAccess.secretKey")
            if model.mode == .recover {
                secretField("復旧コード", text: $model.recoveryCode, id: "kitAccess.recoveryCode")
            }
        } header: {
            Text("リカバリーキット")
        } footer: {
            Text("キットの表記どおりに入力してください(ハイフンは省いてもかまいません)。最後の 1 文字は確認用の記号で、* ~ $ = U のこともあります。")
        }

        Section {
            TextField("この端末の名前", text: $model.deviceName)
                .accessibilityIdentifier("kitAccess.deviceName")
        }

        Section {
            SecureField(model.mode == .recover ? "新しいマスターパスワード" : "マスターパスワード", text: $model.password)
                .textContentType(model.mode == .recover ? .newPassword : .password)
                .accessibilityIdentifier("kitAccess.password")
            if model.needsConfirm {
                SecureField("もう一度入力(確認)", text: $model.passwordConfirm)
                    .textContentType(.newPassword)
                    .accessibilityIdentifier("kitAccess.passwordConfirm")
            }
        } footer: {
            VStack(alignment: .leading, spacing: Theme.Spacing.xs) {
                if model.mode == .recover {
                    Text("強度の目安: \(model.strength.label)。\(model.strength.hint)")
                        .accessibilityIdentifier("kitAccess.strength")
                }
                if model.needsConfirm && !model.passwordConfirm.isEmpty && !model.passwordsMatch {
                    Text("確認用の入力が一致しません。").foregroundStyle(Theme.Palette.danger)
                        .accessibilityIdentifier("kitAccess.passwordMismatch")
                }
                if model.needsConfirm {
                    Text("復旧すると、古いマスターパスワードは使えなくなります。他の端末でも、次の解錠から新しいパスワードを使います。")
                }
            }
        }

        Section {
            Button { Task { await model.submit() } } label: {
                Text(model.mode == .recover ? "復旧する" : "この端末を登録する").frame(maxWidth: .infinity, minHeight: 44)
            }
            .buttonStyle(.borderedProminent)
            .controlSize(.large)
            .disabled(!model.canSubmit)
            .accessibilityIdentifier("kitAccess.submit")
        }
        .listRowBackground(Color.clear)
        .listRowInsets(EdgeInsets())
    }

    private func secretField(_ title: String, text: Binding<String>, id: String) -> some View {
        TextField(title, text: text)
            .textInputAutocapitalization(.characters)
            .autocorrectionDisabled()
            .font(.body.monospaced())
            .accessibilityIdentifier(id)
    }
}
