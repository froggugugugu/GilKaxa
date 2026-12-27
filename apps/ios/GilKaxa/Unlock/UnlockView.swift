import GkxApp
import SwiftUI

/// ロック中の画面。Face ID で解錠し、使えない・失敗したときはマスターパスワードで解錠する
/// (シークレットキーは端末に置いたものを使う。置いていない端末だけ SK の欄を出す)。
/// 解錠に成功すると `AppRuntime.watchState` が `Unlocked` を流し、`AppRouter.phase` が切り替わる。
struct UnlockView: View {
    @EnvironmentObject private var container: AppContainer

    var body: some View {
        let gate = (container.app?.state as? AppStateLocked)?.gate
        UnlockForm(actions: gate.map { GateUnlockActions(gate: $0) } ?? NoGateUnlockActions())
    }
}

struct UnlockForm: View {
    @StateObject private var model: UnlockModel
    @FocusState private var focus: Field?
    private enum Field { case secretKey, password }

    init(actions: UnlockActions) {
        _model = StateObject(wrappedValue: UnlockModel(actions: actions))
    }

    var body: some View {
        Form {
            Section { header }
                .listRowBackground(Color.clear)
            if model.needsBiometricReenroll { Section { reenrollNotice } }
            if model.canUseBiometrics {
                Section { biometricButton }
                    .listRowBackground(Color.clear)
                    .listRowInsets(EdgeInsets())
            }
            if model.showsPasswordForm { passwordSections }
            if let failure = model.failure {
                Section {
                    Label(failure.message, systemImage: Theme.Symbol.failure)
                        .font(.footnote)
                        .foregroundStyle(Theme.Palette.danger)
                        .accessibilityElement(children: .ignore)
                        .accessibilityLabel(failure.message)
                        .accessibilityIdentifier("unlock.error")
                }
            }
            if model.canUseBiometrics && !model.showsPasswordForm {
                Section {
                    Button("パスワードで解錠") { model.revealPasswordForm() }
                        .frame(maxWidth: .infinity, minHeight: 44)
                        .accessibilityIdentifier("unlock.usePassword")
                }
                .listRowBackground(Color.clear)
            }
        }
        .scrollDismissesKeyboard(.interactively)
        .task { await model.promptBiometricsOnAppear() }
        .accessibilityIdentifier("unlock.root")
    }

    private var header: some View {
        VStack(spacing: Theme.Spacing.s) {
            HeroIcon(systemName: "lock.fill")
            Text("ロック中")
                .font(.title2.bold())
                .foregroundStyle(Theme.Palette.primaryText)
                .accessibilityAddTraits(.isHeader)
            Text("解錠して保管庫を開きます")
                .font(.subheadline)
                .foregroundStyle(Theme.Palette.secondaryText)
        }
        .frame(maxWidth: .infinity)
        .padding(.top, Theme.Spacing.l)
    }

    private var reenrollNotice: some View {
        VStack(alignment: .leading, spacing: Theme.Spacing.xs) {
            Label("\(BiometryWording.name) の登録が変わりました", systemImage: Theme.Symbol.failure)
                .font(.subheadline.bold())
                .foregroundStyle(Theme.Palette.primaryText)
            Text("安全のため、保存していた \(BiometryWording.name) の鍵を消しました。マスターパスワードとシークレットキーで解錠すると、\(BiometryWording.name) を設定し直せます。")
                .font(.footnote)
                .foregroundStyle(Theme.Palette.secondaryText)
        }
        .accessibilityElement(children: .combine)
        .accessibilityIdentifier("unlock.reenrollNotice")
    }

    private var biometricButton: some View {
        Button {
            Task { await model.unlockWithBiometrics() }
        } label: {
            Label("\(BiometryWording.name) で解錠", systemImage: BiometryWording.symbol)
                .frame(maxWidth: .infinity, minHeight: 44)
        }
        .buttonStyle(.borderedProminent)
        .controlSize(.large)
        .disabled(model.isWorking)
        .accessibilityIdentifier("unlock.biometric")
    }

    @ViewBuilder private var passwordSections: some View {
        Section {
            if !model.usesSavedSecretKey {
                SecureField("シークレットキー", text: $model.secretKey)
                    .textInputAutocapitalization(.characters)
                    .autocorrectionDisabled()
                    .font(.body.monospaced())
                    .focused($focus, equals: .secretKey)
                    .submitLabel(.next)
                    .onSubmit { focus = .password }
                    .accessibilityIdentifier("unlock.secretKey")
            }
            SecureField("マスターパスワード", text: $model.masterPassword)
                .textContentType(.password)
                .focused($focus, equals: .password)
                .submitLabel(.go)
                .onSubmit { Task { await model.unlockWithPassword() } }
                .accessibilityIdentifier("unlock.password")
            if model.offersBiometricEnrollment {
                Toggle("次回から \(BiometryWording.name) で解錠", isOn: $model.enableBiometrics)
                    .accessibilityIdentifier("unlock.enableBiometrics")
            }
        }
        Section {
            if model.canUseBiometrics { submitButton.buttonStyle(.bordered) } else { submitButton.buttonStyle(.borderedProminent) }
        }
        .listRowBackground(Color.clear)
        .listRowInsets(EdgeInsets())
    }

    private var submitButton: some View {
        Button {
            Task { await model.unlockWithPassword() }
        } label: {
            Group {
                if model.isWorking { ProgressView() } else { Text("解錠") }
            }
            .frame(maxWidth: .infinity, minHeight: 44)
        }
        .controlSize(.large)
        .disabled(!model.canSubmitPassword)
        .accessibilityLabel("解錠")
        .accessibilityIdentifier("unlock.submit")
    }
}
