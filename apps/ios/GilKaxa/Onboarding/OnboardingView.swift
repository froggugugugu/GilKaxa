import GkxApp
import SwiftUI

/// T51: 招待 QR の読み取り → マスターパスワード → リカバリーキットの保存 → (メンバーは)管理者の承認待ち。
/// サーバー URL の手入力欄は作らない(接続先は招待 QR だけで受け取る。FR-002)。
/// 導入が終わると `finishOnboarding()` が Unlocked にし、画面の切り替えは `AppRouter`(T52 が `watchState` から写す)が行う。
struct OnboardingView: View {
    @EnvironmentObject private var container: AppContainer

    var body: some View {
        if let setup = (container.app?.state as? AppStateNotEnrolled)?.setup {
            OnboardingHost(backend: LiveOnboardingBackend(setup: setup), kitBackend: LiveKitAccessBackend(setup: setup))
        } else {
            OnboardingUnavailableView()
        }
    }
}

/// 起動時に未導入と判定されなかったとき(通常は出ない)。
struct OnboardingUnavailableView: View {
    var body: some View {
        VStack(spacing: Theme.Spacing.m) {
            Image(systemName: "exclamationmark.triangle").font(.largeTitle).foregroundStyle(Theme.Palette.danger)
                .accessibilityHidden(true)
            Text("導入を始められません").font(.title3.bold()).foregroundStyle(Theme.Palette.primaryText)
            Text("アプリを再起動してください。直らないときは管理者に連絡してください。")
                .font(.body).foregroundStyle(Theme.Palette.secondaryText).multilineTextAlignment(.center)
        }
        .padding(Theme.Spacing.l)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(Theme.Palette.groupedBackground)
        .accessibilityIdentifier("onboarding.unavailable")
    }
}

struct OnboardingHost: View {
    @StateObject private var model: OnboardingViewModel
    private let kitBackend: KitAccessBackend?

    init(backend: OnboardingBackend, kitBackend: KitAccessBackend? = nil) {
        _model = StateObject(wrappedValue: OnboardingViewModel(backend: backend))
        self.kitBackend = kitBackend
    }

    var body: some View { OnboardingContent(model: model, kitBackend: kitBackend) }
}

struct OnboardingContent: View {
    @ObservedObject var model: OnboardingViewModel
    /// キットの入口(新しい端末の登録・パスワードを忘れたときの復旧)。nil なら入口を出さない(プレビュー・テスト)。
    var kitBackend: KitAccessBackend?
    @State private var kitMode: KitAccessMode?

    var body: some View {
        VStack(spacing: 0) {
            header
            ScrollView {
                VStack(alignment: .leading, spacing: Theme.Spacing.m) {
                    UnrecoverableNotice()
                    if let f = model.failure { FailureBanner(failure: f) { model.dismissFailure() } }
                    stepBody
                }
                .padding(Theme.Spacing.m)
            }
        }
        .background(Theme.Palette.groupedBackground)
        .overlay { if model.isBusy { BusyOverlay() } }
        .animation(.default, value: model.step)
        .fullScreenCover(item: $kitMode) { mode in
            if let kitBackend { KitAccessView(mode: mode, backend: kitBackend) { kitMode = nil } }
        }
    }

    private var header: some View {
        HStack {
            if model.canGoBack {
                Button { model.goBack() } label: { Label("戻る", systemImage: "chevron.backward") }
                    .accessibilityIdentifier("onboarding.back")
            }
            Spacer()
            Text(progressText).font(.footnote).foregroundStyle(Theme.Palette.secondaryText)
                .accessibilityIdentifier("onboarding.progress")
        }
        .padding(.horizontal, Theme.Spacing.m)
        .padding(.vertical, Theme.Spacing.s)
        .frame(minHeight: 44)
        .background(Theme.Palette.background)
    }

    private var progressText: String {
        switch model.step {
        case .awaitingInvite: return "手順 1 / 4  招待"
        case .connected: return "手順 2 / 4  パスワード"
        case .savingKit: return "手順 3 / 4  リカバリーキット"
        case .awaitingApproval, .finished: return "手順 4 / 4  完了"
        }
    }

    @ViewBuilder private var stepBody: some View {
        switch model.step {
        case .awaitingInvite:
            InviteScanStep(model: model)
            if kitBackend != nil { KitAccessEntry { kitMode = $0 } }
        case .connected(let c): PasswordStep(model: model, info: c)
        case .savingKit(let p): KitStep(model: model, progress: p)
        case .awaitingApproval: AwaitingApprovalView()
        case .finished: FinishedStep()
        }
    }
}

// MARK: - 共通部品

/// 全画面で出す(FR-009)。
struct UnrecoverableNotice: View {
    var body: some View {
        HStack(alignment: .top, spacing: Theme.Spacing.s) {
            Image(systemName: "exclamationmark.shield").foregroundStyle(Theme.Palette.danger).accessibilityHidden(true)
            Text("マスターパスワードとリカバリーキットの両方をなくすと、データは復旧できません。")
                .font(.footnote.bold()).foregroundStyle(Theme.Palette.primaryText)
                .fixedSize(horizontal: false, vertical: true)
        }
        .padding(Theme.Spacing.m)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Theme.Palette.surface, in: RoundedRectangle(cornerRadius: 12))
        .accessibilityElement(children: .combine)
        .accessibilityIdentifier("onboarding.unrecoverableNotice")
    }
}

struct FailureBanner: View {
    let failure: OnboardingFailure
    /// キットの画面なら true(招待 QR 前提の文言を差し替える)。
    var kit = false
    let onDismiss: () -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: Theme.Spacing.s) {
            Label(failure.title, systemImage: "xmark.octagon").font(.headline).foregroundStyle(Theme.Palette.danger)
            Text(kit ? failure.kitMessage : failure.message).font(.subheadline).foregroundStyle(Theme.Palette.primaryText)
                .fixedSize(horizontal: false, vertical: true)
            Button("閉じる", action: onDismiss).font(.subheadline)
                .accessibilityIdentifier("onboarding.error.dismiss")
        }
        .padding(Theme.Spacing.m)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Theme.Palette.surface, in: RoundedRectangle(cornerRadius: 12))
        .overlay(RoundedRectangle(cornerRadius: 12).stroke(Theme.Palette.danger, lineWidth: 1))
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("onboarding.error")
    }
}

struct BusyOverlay: View {
    var body: some View {
        ProgressView("通信中…")
            .padding(Theme.Spacing.l)
            .background(Theme.Palette.surface, in: RoundedRectangle(cornerRadius: 12))
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .background(Theme.Palette.background.opacity(0.6))
            .accessibilityIdentifier("onboarding.busy")
    }
}

// MARK: - 1. 招待 QR

struct InviteScanStep: View {
    @ObservedObject var model: OnboardingViewModel
    @State private var camera: CameraStatus = .checking

    var body: some View {
        VStack(alignment: .leading, spacing: Theme.Spacing.m) {
            Text("招待 QR を読み取る").font(.title2.bold()).foregroundStyle(Theme.Palette.primaryText)
                .accessibilityAddTraits(.isHeader)
            Text("管理者の端末に表示された招待 QR にカメラを向けてください。サーバーの URL は入力しません(QR から自動で設定されます)。")
                .font(.body).foregroundStyle(Theme.Palette.secondaryText)

            scanner
                .frame(height: 280)
                .frame(maxWidth: .infinity)
                .background(Theme.Palette.surface)
                .clipShape(RoundedRectangle(cornerRadius: 12))
                .accessibilityLabel("招待 QR の読み取り枠")
                .accessibilityIdentifier("onboarding.scanner")

            #if DEBUG
            DebugInvitePaste(model: model)
            #endif
        }
    }

    @ViewBuilder private var scanner: some View {
        switch camera {
        case .denied:
            CameraMessage(text: "カメラの使用が許可されていません。設定アプリで GilKaxa のカメラを許可してください。", showSettings: true)
        case .unavailable:
            CameraMessage(text: "この端末ではカメラを使えません。", showSettings: false)
        case .checking, .running:
            QRScannerView(isPaused: model.isBusy || model.failure != nil, onStatus: { camera = $0 }, onCode: { code in
                Task { await model.handleScannedCode(code) }
            })
        }
    }
}

/// 招待ではなくリカバリーキットで始める入口(FR-009 / FR-014)。招待を受けていない人(端末の買い替え・パスワードの忘却)が使う。
struct KitAccessEntry: View {
    let onSelect: (KitAccessMode) -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: Theme.Spacing.s) {
            Text("すでに登録したことがある場合").font(.headline).foregroundStyle(Theme.Palette.primaryText)
                .accessibilityAddTraits(.isHeader)
            Text("招待は要りません。印刷したリカバリーキットを手元に用意してください。")
                .font(.footnote).foregroundStyle(Theme.Palette.secondaryText)
            Button { onSelect(.newDevice) } label: {
                Label(KitAccessMode.newDevice.title, systemImage: "iphone.and.arrow.forward").frame(maxWidth: .infinity, alignment: .leading)
            }
            .buttonStyle(.bordered)
            .accessibilityIdentifier("onboarding.kitAccess.newDevice")
            Button { onSelect(.recover) } label: {
                Label(KitAccessMode.recover.title, systemImage: "key.horizontal").frame(maxWidth: .infinity, alignment: .leading)
            }
            .buttonStyle(.bordered)
            .accessibilityIdentifier("onboarding.kitAccess.recover")
        }
        .padding(.top, Theme.Spacing.m)
    }
}

private struct CameraMessage: View {
    let text: String
    let showSettings: Bool
    @Environment(\.openURL) private var openURL

    var body: some View {
        VStack(spacing: Theme.Spacing.s) {
            Image(systemName: "camera.fill").font(.largeTitle).foregroundStyle(Theme.Palette.secondaryText).accessibilityHidden(true)
            Text(text).font(.subheadline).foregroundStyle(Theme.Palette.primaryText).multilineTextAlignment(.center)
            if showSettings {
                Button("設定を開く") { if let u = URL(string: UIApplication.openSettingsURLString) { openURL(u) } }
                    .accessibilityIdentifier("onboarding.openSettings")
            }
        }
        .padding(Theme.Spacing.m)
        .accessibilityIdentifier("onboarding.cameraMessage")
    }
}

#if DEBUG
/// シミュレータ用: 招待 QR の文字列(`gkx://invite?...`)を貼り付ける。URL の入力欄ではない。本番ビルドには含まれない。
private struct DebugInvitePaste: View {
    @ObservedObject var model: OnboardingViewModel

    var body: some View {
        VStack(alignment: .leading, spacing: Theme.Spacing.s) {
            Text("テスト用(DEBUG ビルドのみ)").font(.caption.bold()).foregroundStyle(Theme.Palette.secondaryText)
            TextField("招待 QR の文字列を貼り付け", text: $model.pastedInvite, axis: .vertical)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .padding(Theme.Spacing.s)
                .background(Theme.Palette.surface, in: RoundedRectangle(cornerRadius: 8))
                .accessibilityIdentifier("onboarding.debug.inviteText")
            Button("この招待を使う") { Task { await model.handleScannedCode(model.pastedInvite) } }
                .buttonStyle(.bordered)
                .disabled(model.pastedInvite.isEmpty || model.isBusy)
                .accessibilityIdentifier("onboarding.debug.inviteSubmit")
        }
    }
}
#endif

// MARK: - 2. パスワード

struct PasswordStep: View {
    @ObservedObject var model: OnboardingViewModel
    let info: ConnectedInfo

    var body: some View {
        VStack(alignment: .leading, spacing: Theme.Spacing.m) {
            Text("マスターパスワードを決める").font(.title2.bold()).foregroundStyle(Theme.Palette.primaryText)
                .accessibilityAddTraits(.isHeader)
            Text("接続先: \(info.serverHost)(\(info.role == .admin ? "管理者として登録" : "メンバーとして登録"))")
                .font(.subheadline).foregroundStyle(Theme.Palette.secondaryText)
                .accessibilityIdentifier("onboarding.serverHost")

            if info.registrationUnconfirmed {
                Text("登録の応答を受け取れませんでした。登録できたか確かめるまで、この画面から戻れません。")
                    .font(.subheadline).foregroundStyle(Theme.Palette.primaryText)
                Button("通信を確認して再試行") { Task { await model.retryRegistration() } }
                    .buttonStyle(.borderedProminent)
                    .accessibilityIdentifier("onboarding.retryRegistration")
            } else {
                form
            }
        }
    }

    private var form: some View {
        VStack(alignment: .leading, spacing: Theme.Spacing.m) {
            field("表示名(家族に見える名前)", text: $model.displayName, id: "onboarding.displayName")
            field("この端末の名前", text: $model.deviceName, id: "onboarding.deviceName")

            VStack(alignment: .leading, spacing: Theme.Spacing.xs) {
                SecureField("マスターパスワード", text: $model.password)
                    .textContentType(.newPassword)
                    .padding(Theme.Spacing.s)
                    .background(Theme.Palette.surface, in: RoundedRectangle(cornerRadius: 8))
                    .accessibilityIdentifier("onboarding.password")
                strengthMeter
            }

            VStack(alignment: .leading, spacing: Theme.Spacing.xs) {
                SecureField("もう一度入力(確認)", text: $model.passwordConfirm)
                    .textContentType(.newPassword)
                    .padding(Theme.Spacing.s)
                    .background(Theme.Palette.surface, in: RoundedRectangle(cornerRadius: 8))
                    .accessibilityIdentifier("onboarding.passwordConfirm")
                if !model.passwordConfirm.isEmpty && !model.passwordsMatch {
                    Text("確認用の入力が一致しません。").font(.footnote).foregroundStyle(Theme.Palette.danger)
                        .accessibilityIdentifier("onboarding.passwordMismatch")
                }
            }

            Text("このパスワードは端末にもサーバーにも平文では保存されません。忘れた場合は、リカバリーキットでしか復旧できません。")
                .font(.footnote).foregroundStyle(Theme.Palette.secondaryText)

            Button { Task { await model.submitPassword() } } label: {
                Text("登録してキットを作る").frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
            .controlSize(.large)
            .disabled(!model.canSubmitPassword)
            .accessibilityIdentifier("onboarding.passwordSubmit")
        }
    }

    private func field(_ title: String, text: Binding<String>, id: String) -> some View {
        TextField(title, text: text)
            .padding(Theme.Spacing.s)
            .background(Theme.Palette.surface, in: RoundedRectangle(cornerRadius: 8))
            .accessibilityLabel(title)
            .accessibilityIdentifier(id)
    }

    private var strengthMeter: some View {
        VStack(alignment: .leading, spacing: Theme.Spacing.xs) {
            ProgressView(value: model.strength.fraction)
                .tint(model.strength >= .good ? Theme.Palette.accent : Theme.Palette.danger)
                .accessibilityHidden(true)
            Text("強度の目安: \(model.strength.label)").font(.footnote.bold()).foregroundStyle(Theme.Palette.primaryText)
            Text(model.strength.hint).font(.footnote).foregroundStyle(Theme.Palette.secondaryText)
        }
        .accessibilityElement(children: .combine)
        .accessibilityLabel("パスワードの強度の目安: \(model.strength.label)。\(model.strength.hint)")
        .accessibilityIdentifier("onboarding.strength")
    }
}

// MARK: - 3. リカバリーキット

struct KitStep: View {
    @ObservedObject var model: OnboardingViewModel
    let progress: KitProgress

    @State private var pdfURL: URL?
    @State private var exportError = false

    var body: some View {
        VStack(alignment: .leading, spacing: Theme.Spacing.m) {
            Text("リカバリーキットを保存する").font(.title2.bold()).foregroundStyle(Theme.Palette.primaryText)
                .accessibilityAddTraits(.isHeader)

            kitCard
            warning

            switch progress.stage {
            case .presented: saveActions
            case .savedClaimed(let sk, let rc): confirmForm(secretKeyMismatch: sk, recoveryCodeMismatch: rc)
            case .confirmed: confirmed
            }
        }
        .sheet(item: Binding(get: { pdfURL.map(PDFItem.init) }, set: { pdfURL = $0?.url })) { item in
            KitPDFExporter(url: item.url) { saved in
                pdfURL = nil
                if saved { model.markKitSaved(.file) }
            }
        }
        .alert("PDF を作れませんでした", isPresented: $exportError) { Button("閉じる", role: .cancel) {} }
    }

    private struct PDFItem: Identifiable { let url: URL; var id: URL { url } }

    private var kitCard: some View {
        VStack(alignment: .leading, spacing: Theme.Spacing.s) {
            labeled("シークレットキー", progress.kit.secretKey, id: "onboarding.kit.secretKey")
            labeled("復旧コード", progress.kit.recoveryCode, id: "onboarding.kit.recoveryCode")
            if let qr = KitDocument.qrImage(progress.kit.connectQrPayload) {
                Image(uiImage: qr).interpolation(.none).resizable().scaledToFit()
                    .frame(maxWidth: 160, maxHeight: 160)
                    .accessibilityLabel("接続 QR(サーバーへの接続情報)")
                    .accessibilityIdentifier("onboarding.kit.connectQr")
                    .modifier(DebugAccessibilityValue(value: progress.kit.connectQrPayload))
            }
        }
        .padding(Theme.Spacing.m)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Theme.Palette.surface, in: RoundedRectangle(cornerRadius: 12))
    }

    private func labeled(_ title: String, _ value: String, id: String) -> some View {
        VStack(alignment: .leading, spacing: Theme.Spacing.xs) {
            Text(title).font(.caption).foregroundStyle(Theme.Palette.secondaryText)
            Text(value).font(.system(.body, design: .monospaced)).foregroundStyle(Theme.Palette.primaryText)
                .textSelection(.disabled).privacySensitive()
        }
        // 見出しと値を 1 つの要素として読み上げる(見出し → 値)。識別子はまとめた要素に付け、値は accessibilityValue で読める
        // (子に付けた識別子は `.combine` で消え、XCUITest から見えなかった)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(title)
        .accessibilityValue(value)
        .accessibilityIdentifier(id)
    }

    private var warning: some View {
        VStack(alignment: .leading, spacing: Theme.Spacing.xs) {
            Text("マスターパスワードとこのキットの両方をなくすと復旧できません。").font(.subheadline.bold())
                .foregroundStyle(Theme.Palette.danger)
            Text("このキットがあれば、パスワードなしでも復旧できます。印刷して金庫など安全な場所に保管してください。写真に撮ったり、iCloud などのクラウドや メモ・メッセージに保存したりしないでください。スクリーンショットも避けてください。")
                .font(.footnote).foregroundStyle(Theme.Palette.primaryText)
        }
        .accessibilityElement(children: .combine)
        .accessibilityIdentifier("onboarding.kit.warning")
    }

    private var saveActions: some View {
        VStack(spacing: Theme.Spacing.s) {
            Button { KitPrinter.present(progress.kit) { done in if done { model.markKitSaved(.printed) } } } label: {
                Label("印刷する", systemImage: "printer").frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent).controlSize(.large)
            .accessibilityIdentifier("onboarding.kit.print")

            Button {
                do { pdfURL = try KitDocument.writePDF(progress.kit) } catch { exportError = true }
            } label: {
                Label("PDF をファイルに保存", systemImage: "doc").frame(maxWidth: .infinity)
            }
            .buttonStyle(.bordered).controlSize(.large)
            .accessibilityIdentifier("onboarding.kit.pdf")

            Button("書き写すなど、別の方法で保存した") { model.markKitSaved(.other) }
                .font(.subheadline)
                .accessibilityIdentifier("onboarding.kit.savedOther")
        }
    }

    private func confirmForm(secretKeyMismatch: Bool, recoveryCodeMismatch: Bool) -> some View {
        VStack(alignment: .leading, spacing: Theme.Spacing.m) {
            Text("保存したキットを見ながら、シークレットキーと復旧コードを入力し直してください。両方が合うまで先へ進めません。")
                .font(.subheadline).foregroundStyle(Theme.Palette.primaryText)
            entry("シークレットキー", text: $model.enteredSecretKey, id: "onboarding.kit.enterSecretKey", mismatch: secretKeyMismatch)
            entry("復旧コード", text: $model.enteredRecoveryCode, id: "onboarding.kit.enterRecoveryCode", mismatch: recoveryCodeMismatch)

            Button { model.confirmKit() } label: { Text("確認する").frame(maxWidth: .infinity) }
                .buttonStyle(.borderedProminent).controlSize(.large)
                .disabled(!model.canConfirmKit)
                .accessibilityIdentifier("onboarding.kit.confirm")

            Button("保存からやり直す") { model.restartKit() }
                .font(.subheadline)
                .accessibilityIdentifier("onboarding.kit.restart")
        }
    }

    private func entry(_ title: String, text: Binding<String>, id: String, mismatch: Bool) -> some View {
        VStack(alignment: .leading, spacing: Theme.Spacing.xs) {
            TextField(title, text: text)
                .textInputAutocapitalization(.characters)
                .autocorrectionDisabled()
                .padding(Theme.Spacing.s)
                .background(Theme.Palette.surface, in: RoundedRectangle(cornerRadius: 8))
                .overlay(RoundedRectangle(cornerRadius: 8).stroke(mismatch ? Theme.Palette.danger : Theme.Palette.separator, lineWidth: 1))
                .accessibilityLabel(title)
                .accessibilityIdentifier(id)
            if mismatch {
                Text("\(title)が保存したキットと一致しません。見直してください。")
                    .font(.footnote).foregroundStyle(Theme.Palette.danger)
                    .accessibilityIdentifier("\(id).mismatch")
            }
        }
    }

    private var confirmed: some View {
        VStack(alignment: .leading, spacing: Theme.Spacing.m) {
            Label("キットの保存を確認しました", systemImage: "checkmark.seal").font(.headline).foregroundStyle(Theme.Palette.primaryText)
                .accessibilityIdentifier("onboarding.kit.confirmed")
            if progress.role == .member {
                Text("このあと、管理者の承認を待ちます。承認されるまで、他の人の保存内容は見られません。")
                    .font(.footnote).foregroundStyle(Theme.Palette.secondaryText)
            }
            Button { Task { await model.finish() } } label: { Text("導入を完了する").frame(maxWidth: .infinity) }
                .buttonStyle(.borderedProminent).controlSize(.large)
                .disabled(!model.canFinish)
                .accessibilityIdentifier("onboarding.finish")
        }
    }
}

// MARK: - 4. 承認待ち・完了

/// メンバーの導入後。管理者が承認するまで、変更は端末に残って承認後に送られる。
struct AwaitingApprovalView: View {
    var body: some View {
        VStack(alignment: .leading, spacing: Theme.Spacing.m) {
            Image(systemName: "hourglass").font(.largeTitle).foregroundStyle(Theme.Palette.accent).accessibilityHidden(true)
            Text("管理者の承認を待っています").font(.title2.bold()).foregroundStyle(Theme.Palette.primaryText)
                .accessibilityAddTraits(.isHeader)
            Text("導入は完了しました。管理者があなたの端末を承認すると、家族の保存内容が見られるようになります。承認されるまでの間に追加した内容は端末に残り、承認後に送られます。管理者に承認を依頼してください。")
                .font(.body).foregroundStyle(Theme.Palette.secondaryText)
        }
        .accessibilityIdentifier("onboarding.awaitingApproval")
    }
}

private struct FinishedStep: View {
    var body: some View {
        VStack(spacing: Theme.Spacing.m) {
            ProgressView()
            Text("準備しています…").font(.body).foregroundStyle(Theme.Palette.secondaryText)
        }
        .frame(maxWidth: .infinity)
        .padding(Theme.Spacing.l)
        .accessibilityIdentifier("onboarding.finished")
    }
}

/// DEBUG ビルドだけ、要素の値に文字列を載せる(XCUITest がキットの接続 QR を読むため。シミュレータではカメラで読めない)。
/// Release では何もしない(読み上げに長い文字列を出さない)。
struct DebugAccessibilityValue: ViewModifier {
    let value: String

    func body(content: Content) -> some View {
        #if DEBUG
        content.accessibilityValue(value)
        #else
        content
        #endif
    }
}
