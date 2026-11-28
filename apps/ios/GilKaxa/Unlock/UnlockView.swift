import GkxApp
import SwiftUI

/// ロック中の画面。Face ID で解錠し、使えない・失敗したときはマスターパスワードとシークレットキーで解錠する。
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
        ScrollView {
            VStack(spacing: Theme.Spacing.l) {
                header
                if model.needsBiometricReenroll { reenrollNotice }
                if model.canUseBiometrics { biometricButton }
                if model.showsPasswordForm { passwordForm }
                if let failure = model.failure {
                    Text(failure.message)
                        .font(.footnote)
                        .foregroundStyle(Theme.Palette.danger)
                        .multilineTextAlignment(.center)
                        .accessibilityIdentifier("unlock.error")
                }
                if model.canUseBiometrics && !model.showsPasswordForm {
                    Button("パスワードで解錠する") { model.revealPasswordForm() }
                        .font(.footnote)
                        .accessibilityIdentifier("unlock.usePassword")
                }
            }
            .padding(Theme.Spacing.m)
            .frame(maxWidth: 480)
            .frame(maxWidth: .infinity)
        }
        .scrollDismissesKeyboard(.interactively)
        .background(Theme.Palette.groupedBackground)
        .task { await model.promptBiometricsOnAppear() }
        .accessibilityIdentifier("unlock.root")
    }

    private var header: some View {
        VStack(spacing: Theme.Spacing.s) {
            Image(systemName: "lock.fill")
                .font(.system(size: 44))
                .foregroundStyle(Theme.Palette.accent)
                .accessibilityHidden(true)
            Text("ロック中")
                .font(.title2.bold())
                .foregroundStyle(Theme.Palette.primaryText)
            Text("解錠して保管庫を開きます")
                .font(.subheadline)
                .foregroundStyle(Theme.Palette.secondaryText)
        }
        .padding(.top, Theme.Spacing.l)
    }

    private var reenrollNotice: some View {
        VStack(alignment: .leading, spacing: Theme.Spacing.xs) {
            Label("Face ID の登録が変わりました", systemImage: "exclamationmark.triangle.fill")
                .font(.subheadline.bold())
                .foregroundStyle(Theme.Palette.primaryText)
            Text("安全のため、保存していた Face ID の鍵を消しました。マスターパスワードとシークレットキーで解錠すると、Face ID を設定し直せます。")
                .font(.footnote)
                .foregroundStyle(Theme.Palette.secondaryText)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(Theme.Spacing.m)
        .background(Theme.Palette.surface, in: RoundedRectangle(cornerRadius: 12))
        .accessibilityElement(children: .combine)
        .accessibilityIdentifier("unlock.reenrollNotice")
    }

    private var biometricButton: some View {
        Button {
            Task { await model.unlockWithBiometrics() }
        } label: {
            Label("Face ID で解錠", systemImage: "faceid")
                .frame(maxWidth: .infinity, minHeight: 44)
        }
        .buttonStyle(.borderedProminent)
        .disabled(model.isWorking)
        .accessibilityIdentifier("unlock.biometric")
    }

    private var passwordForm: some View {
        VStack(spacing: Theme.Spacing.m) {
            VStack(spacing: 0) {
                SecureField("シークレットキー", text: $model.secretKey)
                    .textInputAutocapitalization(.characters)
                    .autocorrectionDisabled()
                    .font(.body.monospaced())
                    .focused($focus, equals: .secretKey)
                    .submitLabel(.next)
                    .onSubmit { focus = .password }
                    .padding(Theme.Spacing.m)
                    .accessibilityIdentifier("unlock.secretKey")
                Divider().overlay(Theme.Palette.separator)
                SecureField("マスターパスワード", text: $model.masterPassword)
                    .textContentType(.password)
                    .focused($focus, equals: .password)
                    .submitLabel(.go)
                    .onSubmit { Task { await model.unlockWithPassword() } }
                    .padding(Theme.Spacing.m)
                    .accessibilityIdentifier("unlock.password")
            }
            .background(Theme.Palette.surface, in: RoundedRectangle(cornerRadius: 12))

            if model.offersBiometricEnrollment {
                Toggle("次回から Face ID で解錠する", isOn: $model.enableBiometrics)
                    .font(.subheadline)
                    .accessibilityIdentifier("unlock.enableBiometrics")
            }

            if model.canUseBiometrics { submitButton.buttonStyle(.bordered) } else { submitButton.buttonStyle(.borderedProminent) }
        }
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
        .disabled(!model.canSubmitPassword)
        .accessibilityIdentifier("unlock.submit")
    }
}
