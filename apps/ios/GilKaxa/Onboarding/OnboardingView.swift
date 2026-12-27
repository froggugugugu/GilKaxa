import GkxApp
import SwiftUI

/// T51: 招待 QR の読み取り → マスターパスワード → リカバリーキットの保存 → (メンバーは)管理者の承認待ち。
/// サーバー URL の手入力欄は作らない(接続先は招待 QR だけで受け取る。FR-002)。
/// 導入が終わると `finishOnboarding()` が Unlocked にし、画面の切り替えは `AppRouter`(T52 が `watchState` から写す)が行う。
struct OnboardingView: View {
    @EnvironmentObject private var container: AppContainer

    var body: some View {
        if let setup = (container.app?.state as? AppStateNotEnrolled)?.setup {
            OnboardingHost(
                backend: LiveOnboardingBackend(setup: setup), kitBackend: LiveKitAccessBackend(setup: setup),
                recoveryBackend: LiveRecoveryNewDeviceBackend(setup: setup),
                onRecovered: { [weak container] kit in container?.showRecoveredKit(kit) }
            )
        } else {
            OnboardingUnavailableView()
        }
    }
}

/// 起動時に未導入と判定されなかったとき(通常は出ない)。
struct OnboardingUnavailableView: View {
    var body: some View {
        VStack(spacing: Theme.Spacing.m) {
            HeroIcon(systemName: Theme.Symbol.failure, color: Theme.Palette.danger)
            Text("導入を始められません").font(.title2.bold()).foregroundStyle(Theme.Palette.primaryText)
                .accessibilityAddTraits(.isHeader)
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
    private let recoveryBackend: RecoveryNewDeviceBackend?
    private let onRecovered: (KitSaveDriver) -> Void

    init(
        backend: OnboardingBackend, kitBackend: KitAccessBackend? = nil,
        recoveryBackend: RecoveryNewDeviceBackend? = nil, onRecovered: @escaping (KitSaveDriver) -> Void = { _ in }
    ) {
        _model = StateObject(wrappedValue: OnboardingViewModel(backend: backend))
        self.kitBackend = kitBackend
        self.recoveryBackend = recoveryBackend
        self.onRecovered = onRecovered
    }

    var body: some View {
        OnboardingContent(model: model, kitBackend: kitBackend, recoveryBackend: recoveryBackend, onRecovered: onRecovered)
    }
}

struct OnboardingContent: View {
    @ObservedObject var model: OnboardingViewModel
    /// キットの入口(新しい端末の登録・パスワードを忘れたときの復旧)。nil なら入口を出さない(プレビュー・テスト)。
    var kitBackend: KitAccessBackend?
    /// 家族リカバリーの入口(マスターパスワードもキットも無い人)。nil なら入口を出さない。
    var recoveryBackend: RecoveryNewDeviceBackend?
    var onRecovered: (KitSaveDriver) -> Void = { _ in }
    @State private var kitMode: KitAccessMode?
    @State private var showFamilyRecovery = false
    /// 始めた家族リカバリーが端末に残っているか(入口の文言を「続きへ」にする)。画面が出たときと、復旧の画面を閉じたときに読む。
    @State private var hasPendingRecovery = false

    var body: some View {
        NavigationStack {
            Form {
                Section { UnrecoverableNotice() }
                if let f = model.failure {
                    Section { FailureBanner(failure: f) { model.dismissFailure() } }
                        .listRowBackground(Color.clear)
                        .listRowInsets(EdgeInsets())
                }
                stepSections
            }
            // 段が変わったら先頭から表示する(Form は前の段のスクロール位置を引き継ぐ)
            .id(progressText)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                if model.canGoBack {
                    ToolbarItem(placement: .topBarLeading) {
                        Button { model.goBack() } label: { Label("戻る", systemImage: "chevron.backward") }
                            .accessibilityIdentifier("onboarding.back")
                    }
                }
                ToolbarItem(placement: .principal) {
                    Text(progressText).font(.subheadline).foregroundStyle(Theme.Palette.secondaryText)
                        .accessibilityIdentifier("onboarding.progress")
                }
            }
        }
        .overlay { if model.isBusy { BusyOverlay() } }
        .animation(.default, value: model.step)
        .fullScreenCover(item: $kitMode) { mode in
            if let kitBackend { KitAccessView(mode: mode, backend: kitBackend) { kitMode = nil } }
        }
        .onAppear { hasPendingRecovery = recoveryBackend?.pending() != nil }
        .fullScreenCover(isPresented: $showFamilyRecovery, onDismiss: { hasPendingRecovery = recoveryBackend?.pending() != nil }) {
            if let recoveryBackend {
                RecoveryNewDeviceView(backend: recoveryBackend, onCompleted: onRecovered) { showFamilyRecovery = false }.macSheetSize()
            }
        }
    }

    private var progressText: String {
        switch model.step {
        case .awaitingInvite: return "手順 1 / 4  招待"
        case .connected: return "手順 2 / 4  パスワード"
        case .savingKit: return "手順 3 / 4  リカバリーキット"
        case .awaitingApproval, .finished: return "手順 4 / 4  完了"
        }
    }

    @ViewBuilder private var stepSections: some View {
        switch model.step {
        case .awaitingInvite:
            InviteScanStep(model: model)
            if kitBackend != nil { KitAccessEntry { kitMode = $0 } }
            if recoveryBackend != nil {
                FamilyRecoveryEntry(hasPending: hasPendingRecovery) { showFamilyRecovery = true }
            }
        case .connected(let c): PasswordStep(model: model, info: c)
        case .savingKit(let p): KitStep(model: model, progress: p)
        case .awaitingApproval: Section { AwaitingApprovalView() }
        case .finished: Section { FinishedStep() }.listRowBackground(Color.clear)
        }
    }
}

// MARK: - 共通部品

/// 各段の見出しと説明(フォームの最初の行。背景なし)。
struct StepHeading: View {
    let title: String
    var detail: String?

    var body: some View {
        Section {
            VStack(alignment: .leading, spacing: Theme.Spacing.s) {
                Text(title).font(.title2.bold()).foregroundStyle(Theme.Palette.primaryText)
                    .accessibilityAddTraits(.isHeader)
                if let detail { Text(detail).font(.body).foregroundStyle(Theme.Palette.secondaryText) }
            }
        }
        .listRowBackground(Color.clear)
        .listRowInsets(EdgeInsets(top: Theme.Spacing.s, leading: Theme.Spacing.xs, bottom: Theme.Spacing.s, trailing: Theme.Spacing.xs))
    }
}

/// 全画面で出す(FR-009)。フォームの行として置く。
struct UnrecoverableNotice: View {
    var body: some View {
        Label {
            Text("マスターパスワードとリカバリーキットの両方をなくすと、データは復旧できません。")
                .font(.footnote.bold()).foregroundStyle(Theme.Palette.primaryText)
                .fixedSize(horizontal: false, vertical: true)
        } icon: {
            Image(systemName: Theme.Symbol.securityWarning).foregroundStyle(Theme.Palette.danger)
        }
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
            Label(failure.title, systemImage: Theme.Symbol.failure).font(.headline).foregroundStyle(Theme.Palette.danger)
            Text(kit ? failure.kitMessage : failure.message).font(.subheadline).foregroundStyle(Theme.Palette.primaryText)
                .fixedSize(horizontal: false, vertical: true)
            Button("閉じる", action: onDismiss)
                .frame(minHeight: 44)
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
    var text = "通信しています…"

    var body: some View {
        ProgressView(text)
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
        StepHeading(title: "招待 QR を読み取る",
                    detail: "管理者の端末に表示された招待 QR \(QRScanWording.howTo)サーバーの URL は入力しません(QR から自動で設定されます)。")
        Section {
            scanner
                .frame(height: 280)
                .frame(maxWidth: .infinity)
                .accessibilityLabel("招待 QR の読み取り枠")
                .accessibilityIdentifier("onboarding.scanner")
        }
        .listRowInsets(EdgeInsets())
        #if DEBUG
        DebugInvitePaste(model: model)
        #endif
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
        Section {
            Button { onSelect(.newDevice) } label: {
                Label(KitAccessMode.newDevice.title, systemImage: "iphone.and.arrow.forward")
            }
            .accessibilityIdentifier("onboarding.kitAccess.newDevice")
            Button { onSelect(.recover) } label: {
                Label(KitAccessMode.recover.title, systemImage: "key.horizontal")
            }
            .accessibilityIdentifier("onboarding.kitAccess.recover")
        } header: {
            Text("すでに登録したことがある場合").accessibilityAddTraits(.isHeader)
        } footer: {
            Text("招待は要りません。印刷したリカバリーキットを手元に用意してください。")
        }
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
                Button("設定を開く") { if let u = URL(string: PlatformDevice.cameraSettingsURL) { openURL(u) } }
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
        Section("テスト用(DEBUG ビルドのみ)") {
            TextField("招待 QR の文字列を貼り付け", text: $model.pastedInvite, axis: .vertical)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .accessibilityIdentifier("onboarding.debug.inviteText")
            Button("この招待を使う") { Task { await model.handleScannedCode(model.pastedInvite) } }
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
        StepHeading(title: "マスターパスワードを決める")
        Section {
            Text("接続先: \(info.serverHost)(\(info.role == .admin ? "管理者として登録" : "メンバーとして登録"))")
                .foregroundStyle(Theme.Palette.primaryText)
                .accessibilityIdentifier("onboarding.serverHost")
        }
        if info.registrationUnconfirmed {
            Section {
                Text("登録の応答を受け取れませんでした。登録できたか確かめるまで、この画面から戻れません。")
                    .foregroundStyle(Theme.Palette.primaryText)
                Button("再試行") { Task { await model.retryRegistration() } }
                    .accessibilityIdentifier("onboarding.retryRegistration")
            }
        } else {
            formSections
        }
    }

    @ViewBuilder private var formSections: some View {
        Section {
            TextField("表示名(家族に見える名前)", text: $model.displayName)
                .accessibilityIdentifier("onboarding.displayName")
            TextField("この端末の名前", text: $model.deviceName)
                .accessibilityIdentifier("onboarding.deviceName")
        }

        Section {
            SecureField("マスターパスワード", text: $model.password)
                .textContentType(.newPassword)
                .accessibilityIdentifier("onboarding.password")
            strengthMeter
            SecureField("もう一度入力(確認)", text: $model.passwordConfirm)
                .textContentType(.newPassword)
                .accessibilityIdentifier("onboarding.passwordConfirm")
        } footer: {
            VStack(alignment: .leading, spacing: Theme.Spacing.xs) {
                if !model.passwordConfirm.isEmpty && !model.passwordsMatch {
                    Text("確認用の入力が一致しません。").foregroundStyle(Theme.Palette.danger)
                        .accessibilityIdentifier("onboarding.passwordMismatch")
                }
                Text("このパスワードは端末にもサーバーにも平文では保存されません。忘れた場合は、リカバリーキットでしか復旧できません。")
            }
        }

        Section {
            Button { Task { await model.submitPassword() } } label: {
                Text("登録してキットを作る").frame(maxWidth: .infinity, minHeight: 44)
            }
            .buttonStyle(.borderedProminent)
            .controlSize(.large)
            .disabled(!model.canSubmitPassword)
            .accessibilityIdentifier("onboarding.passwordSubmit")
        }
        .listRowBackground(Color.clear)
        .listRowInsets(EdgeInsets())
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
    /// 最後のボタンの文言(家族リカバリーの後のキットの保存では「保存を確認して閉じる」)。
    var finishTitle = "導入を完了する"

    @State private var pdfURL: URL?
    @State private var exportError = false

    var body: some View {
        StepHeading(title: "リカバリーキットを保存する")
        Section {
            labeled("シークレットキー", progress.kit.secretKey, id: "onboarding.kit.secretKey")
            labeled("復旧コード", progress.kit.recoveryCode, id: "onboarding.kit.recoveryCode")
            if let qr = KitDocument.qrImage(progress.kit.connectQrPayload) {
                Image(platformImage: qr).interpolation(.none).resizable().scaledToFit()
                    .frame(maxWidth: 160, maxHeight: 160)
                    .padding(Theme.Spacing.s)
                    .background(Theme.Palette.qrBackground)
                    .accessibilityLabel("サーバー接続 QR")
                    .accessibilityIdentifier("onboarding.kit.connectQr")
                    .modifier(DebugAccessibilityValue(value: progress.kit.connectQrPayload))
            }
        } footer: {
            Text("最後の 1 文字は確認用の記号で、* ~ $ = U のこともあります。")
        }
        .sheet(item: Binding(get: { pdfURL.map(PDFItem.init) }, set: { pdfURL = $0?.url })) { item in
            KitPDFExporter(url: item.url) { saved in
                pdfURL = nil
                if saved { model.markKitSaved(.file) }
            }
        }
        .alert("PDF を作れませんでした", isPresented: $exportError) {
            Button("閉じる", role: .cancel) {}
        } message: {
            Text("もう一度お試しください。うまくいかないときは、印刷するか書き写して保存してください。")
        }

        Section { warning }

        switch progress.stage {
        case .presented: saveActions
        case .savedClaimed(let sk, let rc, let check): confirmSections(secretKeyMismatch: sk, recoveryCodeMismatch: rc, check: check)
        case .confirmed: confirmed
        }
    }

    private struct PDFItem: Identifiable { let url: URL; var id: URL { url } }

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

    @ViewBuilder private var saveActions: some View {
        Section {
            VStack(spacing: Theme.Spacing.s) {
                Button { KitPrinter.present(progress.kit) { done in if done { model.markKitSaved(.printed) } } } label: {
                    Label("印刷する", systemImage: "printer").frame(maxWidth: .infinity, minHeight: 44)
                }
                .buttonStyle(.borderedProminent).controlSize(.large)
                .accessibilityIdentifier("onboarding.kit.print")

                Button {
                    do { pdfURL = try KitDocument.writePDF(progress.kit) } catch { exportError = true }
                } label: {
                    Label("PDF をファイルに保存", systemImage: "doc").frame(maxWidth: .infinity, minHeight: 44)
                }
                .buttonStyle(.bordered).controlSize(.large)
                .accessibilityIdentifier("onboarding.kit.pdf")

                Button("書き写すなど、別の方法で保存した") { model.markKitSaved(.other) }
                    .frame(maxWidth: .infinity, minHeight: 44)
                    .accessibilityIdentifier("onboarding.kit.savedOther")
            }
        }
        .listRowBackground(Color.clear)
        .listRowInsets(EdgeInsets())
    }

    @ViewBuilder private func confirmSections(secretKeyMismatch: Bool, recoveryCodeMismatch: Bool, check: KitCheckRange) -> some View {
        Section {
            switch check {
            case .full:
                entry("シークレットキー", text: $model.enteredSecretKey, id: "onboarding.kit.enterSecretKey", mismatch: secretKeyMismatch)
                entry("復旧コード", text: $model.enteredRecoveryCode, id: "onboarding.kit.enterRecoveryCode", mismatch: recoveryCodeMismatch)
            case .groups(let skGroup, let rcGroup):
                entry("シークレットキーの \(skGroup) 番目の区切り(5 文字)", text: $model.enteredSecretKey, id: "onboarding.kit.enterSecretKey", mismatch: secretKeyMismatch)
                entry("復旧コードの \(rcGroup) 番目の区切り(5 文字)", text: $model.enteredRecoveryCode, id: "onboarding.kit.enterRecoveryCode", mismatch: recoveryCodeMismatch)
            }
        } header: {
            Text("保存したキットの確認")
        } footer: {
            switch check {
            case .full:
                Text("書き写したキットを見ながら、シークレットキーと復旧コードを全部入力し直してください。写し間違いがあると復旧できないため、両方が合うまで先へ進めません。")
            case .groups:
                Text("保存したキットを見ながら、指定した区切り(ハイフンで区切られた 5 文字)を入力してください。両方が合うまで先へ進めません。")
            }
        }
        Section {
            VStack(spacing: Theme.Spacing.s) {
                Button { model.confirmKit() } label: { Text("確認する").frame(maxWidth: .infinity, minHeight: 44) }
                    .buttonStyle(.borderedProminent).controlSize(.large)
                    .disabled(!model.canConfirmKit)
                    .accessibilityIdentifier("onboarding.kit.confirm")
                Button("保存からやり直す") { model.restartKit() }
                    .frame(maxWidth: .infinity, minHeight: 44)
                    .accessibilityIdentifier("onboarding.kit.restart")
            }
        }
        .listRowBackground(Color.clear)
        .listRowInsets(EdgeInsets())
    }

    @ViewBuilder private func entry(_ title: String, text: Binding<String>, id: String, mismatch: Bool) -> some View {
        TextField(title, text: text)
            .textInputAutocapitalization(.characters)
            .autocorrectionDisabled()
            .font(.body.monospaced())
            .accessibilityLabel(title)
            .accessibilityIdentifier(id)
        if mismatch {
            Label("入力が保存したキットと一致しません。見直してください。", systemImage: Theme.Symbol.failure)
                .font(.footnote).foregroundStyle(Theme.Palette.danger)
                .accessibilityElement(children: .ignore)
                .accessibilityLabel("\(title)が、保存したキットと一致しません。見直してください。")
                .accessibilityIdentifier("\(id).mismatch")
        }
    }

    @ViewBuilder private var confirmed: some View {
        Section {
            Label("キットの保存を確認しました", systemImage: Theme.Symbol.verified).font(.headline).foregroundStyle(Theme.Palette.primaryText)
                .accessibilityIdentifier("onboarding.kit.confirmed")
            if progress.role == .member {
                Text("このあと、管理者の承認を待ちます。承認されるまで、他の人の保存内容は見られません。")
                    .font(.footnote).foregroundStyle(Theme.Palette.secondaryText)
            }
        }
        Section {
            Button { Task { await model.finish() } } label: { Text(finishTitle).frame(maxWidth: .infinity, minHeight: 44) }
                .buttonStyle(.borderedProminent).controlSize(.large)
                .disabled(!model.canFinish)
                .accessibilityIdentifier("onboarding.finish")
        }
        .listRowBackground(Color.clear)
        .listRowInsets(EdgeInsets())
    }
}

// MARK: - 4. 承認待ち・完了

/// メンバーの導入後。管理者が承認するまで、変更は端末に残って承認後に送られる。
struct AwaitingApprovalView: View {
    var body: some View {
        VStack(alignment: .leading, spacing: Theme.Spacing.m) {
            HeroIcon(systemName: "hourglass")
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
