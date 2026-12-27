import SwiftUI

/// 新しい端末の家族リカバリー(マスターパスワードもリカバリーキットも無いとき。FR-023)。
/// 1) 承認者の端末に出してもらった承認者の QR を読む → 2) この端末の「復旧の QR」と照合の語を承認者に見せる
/// → 3) 承認から 48 時間が過ぎたら、新しいマスターパスワードを決めて完了する → 新しいリカバリーキットを保存する。
/// 始めた内容は端末に残る(アプリを開き直しても続きから)。サーバーの URL は入力しない(承認者の QR から受け取る)。
struct RecoveryNewDeviceView: View {
    @StateObject private var model: RecoveryNewDeviceViewModel
    private let onClose: () -> Void

    init(backend: RecoveryNewDeviceBackend, onCompleted: @escaping (KitSaveDriver) -> Void, onClose: @escaping () -> Void) {
        _model = StateObject(wrappedValue: RecoveryNewDeviceViewModel(backend: backend, onCompleted: onCompleted))
        self.onClose = onClose
    }

    var body: some View { RecoveryNewDeviceContent(model: model, onClose: onClose) }
}

struct RecoveryNewDeviceContent: View {
    @ObservedObject var model: RecoveryNewDeviceViewModel
    let onClose: () -> Void
    @State private var camera: CameraStatus = .checking
    @State private var confirmAbandon = false

    var body: some View {
        NavigationStack {
            Form {
                // 失敗は、押したボタンのそばに出す(完了のボタンは下にあり、List は画面の外の行を作らない)
                if let t = model.ticket {
                    ticketSections(t)
                } else {
                    failureSection
                    scanSections
                }
            }
            .id(model.ticket == nil) // 段が変わったら先頭から出す(復旧の QR を画面の外に置かない)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("閉じる", action: onClose)
                        .disabled(model.busy || model.succeeded)
                        .accessibilityIdentifier("recovery.new.close")
                }
                ToolbarItem(placement: .principal) {
                    Text("家族に手伝ってもらって復旧する").font(.headline).foregroundStyle(Theme.Palette.primaryText)
                        .accessibilityAddTraits(.isHeader)
                        .accessibilityIdentifier("recovery.new.title")
                }
            }
        }
        .overlay {
            if model.busy { BusyOverlay() }
            if model.succeeded { BusyOverlay(text: "解錠しています…").accessibilityIdentifier("recovery.new.succeeded") }
        }
        .confirmationDialog("始めた復旧をやめますか?", isPresented: $confirmAbandon, titleVisibility: .visible) {
            Button("やめる", role: .destructive) { model.abandon() }
                .accessibilityIdentifier("recovery.new.abandon.confirm")
            Button("キャンセル", role: .cancel) {}
        } message: {
            Text("この端末の控えを消します。承認者がすでに承認していたら、承認者の端末で止めてもらってください。やり直すときは、最初の QR の読み取りからです。")
        }
    }

    @ViewBuilder private var failureSection: some View {
        if let f = model.failure {
            Section { RecoveryFailureBanner(failure: f) { model.dismissFailure() } }
                .listRowBackground(Color.clear)
                .listRowInsets(EdgeInsets())
        }
    }

    // MARK: 1. 承認者の QR

    @ViewBuilder private var scanSections: some View {
        Section {
            VStack(alignment: .leading, spacing: Theme.Spacing.s) {
                Text("承認者の QR を読み取る").font(.title2.bold()).foregroundStyle(Theme.Palette.primaryText)
                    .accessibilityAddTraits(.isHeader)
                Text("マスターパスワードもリカバリーキットも無いときの手順です。家族リカバリーで決めておいた承認者に、目の前で手伝ってもらいます。承認者の GilKaxa の「家族リカバリー」に出る「承認者の QR」 \(QRScanWording.howTo)")
                    .font(.body).foregroundStyle(Theme.Palette.secondaryText)
            }
        }
        .listRowBackground(Color.clear)
        .listRowInsets(EdgeInsets())
        Section {
            scanner
                .frame(height: 280)
                .frame(maxWidth: .infinity)
                .accessibilityLabel("承認者の QR の読み取り枠")
                .accessibilityIdentifier("recovery.new.scanner")
        }
        .listRowInsets(EdgeInsets())
        #if DEBUG
        Section("テスト用(DEBUG ビルドのみ)") {
            TextField("承認者の QR の文字列を貼り付け", text: $model.pastedQr, axis: .vertical)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .accessibilityIdentifier("recovery.new.debug.qrText")
            Button("この QR を使う") { model.handleScannedCode(model.pastedQr) }
                .disabled(model.pastedQr.isEmpty)
                .accessibilityIdentifier("recovery.new.debug.qrSubmit")
        }
        #endif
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
            QRScannerView(isPaused: model.busy || model.failure != nil, onStatus: { camera = $0 }, onCode: { code in
                model.handleScannedCode(code)
            })
        }
    }

    // MARK: 2. 復旧の QR と、3. 完了

    @ViewBuilder private func ticketSections(_ t: RecoveryTicketModel) -> some View {
        Section {
            if let image = QRCodeImage.make(from: t.recoveryQr) {
                Image(platformImage: image).interpolation(.none).resizable().scaledToFit()
                    .frame(maxWidth: 260, maxHeight: 260)
                    .padding(Theme.Spacing.s)
                    .background(Theme.Palette.qrBackground)
                    .frame(maxWidth: .infinity)
                    .accessibilityLabel("復旧の QR")
                    .accessibilityIdentifier("recovery.new.qr")
                    .modifier(DebugAccessibilityValue(value: t.recoveryQr))
            }
            VerificationWordsView(words: t.words)
        } header: {
            Text("1. 承認者に読み取ってもらう")
        } footer: {
            Text("承認者の GilKaxa の「家族リカバリー」→「復旧を承認する」で、この QR を読み取ってもらいます。承認者の端末に出る照合の語が、上の語と同じことを 2 人で確かめてください。接続先: \(t.serverHost)")
        }

        Section {
            Text("承認されると、48 時間の待機が始まります。その間、あなたのほかの端末に知らせが出ます。48 時間が過ぎたら、この端末でこの画面を開き、下の「完了する」へ進んでください。それまでは、アプリを消さないでください(この端末の控えが要ります)。")
                .font(.footnote).foregroundStyle(Theme.Palette.secondaryText)
                .accessibilityIdentifier("recovery.new.waitNote")
        } header: {
            Text("2. 48 時間待つ")
        }

        Section {
            TextField("この端末の名前", text: $model.deviceName)
                .accessibilityIdentifier("recovery.new.deviceName")
            SecureField("新しいマスターパスワード", text: $model.password)
                .textContentType(.newPassword)
                .accessibilityIdentifier("recovery.new.password")
            SecureField("もう一度入力(確認)", text: $model.passwordConfirm)
                .textContentType(.newPassword)
                .accessibilityIdentifier("recovery.new.passwordConfirm")
        } header: {
            Text("3. 新しいパスワードを決めて完了する")
        } footer: {
            VStack(alignment: .leading, spacing: Theme.Spacing.xs) {
                Text("強度の目安: \(model.strength.label)。\(model.strength.hint)")
                if !model.passwordConfirm.isEmpty && !model.passwordsMatch {
                    Text("確認用の入力が一致しません。").foregroundStyle(Theme.Palette.danger)
                        .accessibilityIdentifier("recovery.new.passwordMismatch")
                }
                Text("完了すると、古いマスターパスワードとリカバリーキットは使えなくなり、新しいキットを作ります。")
            }
        }

        failureSection
        Section {
            Button { Task { await model.finish() } } label: { Text("完了する").frame(maxWidth: .infinity, minHeight: 44) }
                .buttonStyle(.borderedProminent).controlSize(.large)
                .disabled(!model.canFinish)
                .accessibilityIdentifier("recovery.new.finish")
            Button("始めた復旧をやめる", role: .destructive) { confirmAbandon = true }
                .frame(maxWidth: .infinity, minHeight: 44)
                .disabled(model.busy || model.succeeded)
                .accessibilityIdentifier("recovery.new.abandon")
        }
        .listRowBackground(Color.clear)
    }
}

/// 導入の最初の画面の入口(マスターパスワードもキットも無い人)。始めた復旧が残っていれば「続きから」。
struct FamilyRecoveryEntry: View {
    let hasPending: Bool
    let onSelect: () -> Void

    var body: some View {
        Section {
            Button(action: onSelect) {
                Label(hasPending ? "始めた復旧の続きへ(家族リカバリー)" : "家族に手伝ってもらって復旧する", systemImage: "person.2.badge.key")
            }
            .accessibilityIdentifier("onboarding.familyRecovery")
        } footer: {
            Text("マスターパスワードもリカバリーキットも無いときに使います。家族リカバリーで承認者を決めてあった場合だけ使えます。")
        }
    }
}

/// 家族リカバリーで復旧した直後の、新しいリカバリーキットの保存。保存を確認するまで閉じられない(導入のキットの段と同じ画面)。
struct RecoveredKitView: View {
    @StateObject private var model: OnboardingViewModel

    init(backend: RecoveredKitBackend) {
        _model = StateObject(wrappedValue: OnboardingViewModel(backend: backend))
    }

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    Text("復旧が完了しました。シークレットキーと復旧コードを作り直したので、古いリカバリーキットは使えません。新しいキットを、いま保存してください。この画面を閉じると、復旧コードはもう表示できません。")
                        .font(.footnote).foregroundStyle(Theme.Palette.primaryText)
                        .accessibilityIdentifier("recovery.kit.note")
                }
                if case .savingKit(let p) = model.step {
                    KitStep(model: model, progress: p, finishTitle: "保存を確認して閉じる")
                }
            }
            .navigationTitle("新しいリカバリーキット")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                if model.canGoBack {
                    ToolbarItem(placement: .topBarLeading) {
                        Button { model.goBack() } label: { Label("戻る", systemImage: "chevron.backward") }
                            .accessibilityIdentifier("onboarding.back")
                    }
                }
            }
        }
        .accessibilityIdentifier("recovery.kit")
    }
}
