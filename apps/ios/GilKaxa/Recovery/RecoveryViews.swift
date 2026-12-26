import SwiftUI

// T129: 家族リカバリーの画面(FR-023。ADR-004 改訂)。
// 設定(承認者 1 人)・承認(照合の語)・進行中の要求の知らせと停止・完了の取り消し。新しい端末の画面は RecoveryNewDeviceView.swift。

/// 画面の中の失敗の知らせ(閉じられる)。
struct RecoveryFailureBanner: View {
    let failure: RecoveryFailure
    let onDismiss: () -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: Theme.Spacing.s) {
            Label("できませんでした", systemImage: Theme.Symbol.failure).font(.headline).foregroundStyle(Theme.Palette.danger)
            Text(failure.message).font(.subheadline).foregroundStyle(Theme.Palette.primaryText)
                .fixedSize(horizontal: false, vertical: true)
                .accessibilityIdentifier("recovery.error.message")
            Button("閉じる", action: onDismiss)
                .frame(minHeight: 44)
                .accessibilityIdentifier("recovery.error.dismiss")
        }
        .padding(Theme.Spacing.m)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Theme.Palette.surface, in: RoundedRectangle(cornerRadius: 12))
        .overlay(RoundedRectangle(cornerRadius: 12).stroke(Theme.Palette.danger, lineWidth: 1))
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("recovery.error")
    }
}

/// 照合の語(2 台で見比べる)。大きく、1 語ずつ区切って出す。
struct VerificationWordsView: View {
    let words: [String]

    var body: some View {
        Text(words.joined(separator: "  "))
            .font(.title3.weight(.semibold))
            .foregroundStyle(Theme.Palette.primaryText)
            .multilineTextAlignment(.center)
            .frame(maxWidth: .infinity)
            .padding(.vertical, Theme.Spacing.s)
            .accessibilityLabel("照合の語: " + words.joined(separator: "、"))
            .accessibilityIdentifier("recovery.words")
    }
}

// MARK: - 画面の上の知らせ(どの画面でも出す)

/// 進行中の自分への要求(止められる)と、取り消せる完了の知らせ。ロック中の画面にも出す。
struct RecoveryBanner: View {
    @ObservedObject var watch: RecoveryWatchModel
    @State private var stopping: RecoveryRequestModel?

    var body: some View {
        VStack(spacing: 0) {
            if let r = watch.alert {
                // 残り時間は 1 分ごとに描き直す(秒数は Kotlin が、読んだ時点の残りと経過から出す)
                TimelineView(.periodic(from: .now, by: 60)) { _ in
                    row(
                        symbol: Theme.Symbol.securityWarning, tint: Theme.Palette.danger, text: watch.alertMessage(r),
                        id: "recovery.alert", action: r.canCancel ? "止める" : nil, actionId: "recovery.alert.stop"
                    ) { stopping = r }
                }
            }
            // 家族のだれかの復旧(本人向けの赤い帯とは区別する: 色は注意、ボタンは無い)
            ForEach(watch.familyNotices) { n in
                TimelineView(.periodic(from: .now, by: 60)) { _ in
                    row(
                        symbol: "person.2.badge.key", tint: Theme.Palette.warning, text: watch.familyMessage(n),
                        id: "recovery.familyNotice.\(n.memberId)", action: nil, actionId: ""
                    ) {}
                }
            }
            if !watch.undos.isEmpty {
                row(
                    symbol: Theme.Symbol.securityWarning, tint: Theme.Palette.warning,
                    text: "あなたのアカウントは、家族リカバリーで復旧されました。心当たりが無ければ、取り消せます(\(RecoveryRemainingText.days(seconds: watch.undos[0].secondsLeft)))。",
                    id: "recovery.undo", action: "取り消す", actionId: "recovery.undo.open"
                ) { watch.undoPresented = true }
            }
        }
        .confirmationDialog("復旧を止めますか?", isPresented: Binding(get: { stopping != nil }, set: { if !$0 { stopping = nil } }), titleVisibility: .visible, presenting: stopping) { r in
            Button("止める", role: .destructive) { Task { await watch.cancel(requestId: r.requestId) } }
                .accessibilityIdentifier("recovery.alert.stop.confirm")
            Button("キャンセル", role: .cancel) {}
        } message: { _ in
            Text("止めると、新しい端末はあなたの保管庫を開けなくなります。あなたが始めた復旧なら、止めないでください。")
        }
        .alert("操作できませんでした", isPresented: Binding(get: { watch.errorMessage != nil }, set: { if !$0 { watch.errorMessage = nil } })) {
            Button("閉じる", role: .cancel) {}
        } message: { Text(watch.errorMessage ?? "") }
        .sheet(isPresented: $watch.undoPresented) {
            NavigationStack { RecoveryUndoView(model: RecoveryUndoViewModel(watch: watch)) { watch.undoPresented = false } }.macSheetSize()
        }
    }

    private func row(symbol: String, tint: Color, text: String, id: String, action: String?, actionId: String, onAction: @escaping () -> Void) -> some View {
        HStack(alignment: .top, spacing: Theme.Spacing.s) {
            Image(systemName: symbol).foregroundStyle(tint).accessibilityHidden(true)
            Text(text).font(.footnote).foregroundStyle(Theme.Palette.primaryText)
                .fixedSize(horizontal: false, vertical: true)
                .accessibilityIdentifier(id)
            Spacer(minLength: 0)
            if let action {
                Button(action, action: onAction)
                    .buttonStyle(.borderedProminent)
                    .tint(tint)
                    .disabled(watch.busy)
                    .accessibilityIdentifier(actionId)
            }
        }
        .padding(Theme.Spacing.m)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Theme.Palette.surface)
        .overlay(alignment: .bottom) { Rectangle().fill(Theme.Palette.separator).frame(height: 1) }
    }
}

// MARK: - 完了の取り消し

struct RecoveryUndoView: View {
    @StateObject private var model: RecoveryUndoViewModel
    private let onClose: () -> Void

    init(model: RecoveryUndoViewModel, onClose: @escaping () -> Void) {
        _model = StateObject(wrappedValue: model)
        self.onClose = onClose
    }

    private static let formatter: DateFormatter = {
        let f = DateFormatter()
        f.locale = Locale(identifier: "ja_JP")
        f.dateStyle = .medium
        f.timeStyle = .short
        return f
    }()

    var body: some View {
        Form {
            if model.done {
                Section {
                    Label("復旧を取り消しました", systemImage: Theme.Symbol.done).font(.headline)
                        .accessibilityIdentifier("recovery.undo.done")
                    Text("資格情報は、復旧の前に戻りました。復旧で登録された端末は使えません。このあと、マスターパスワードを変え、リカバリーキットを作り直すことをおすすめします。")
                        .font(.footnote).foregroundStyle(Theme.Palette.secondaryText)
                }
            } else {
                if let f = model.failure {
                    Section { RecoveryFailureBanner(failure: f) {} }
                        .listRowBackground(Color.clear)
                        .listRowInsets(EdgeInsets())
                }
                Section {
                    Picker("取り消す復旧", selection: $model.selected) {
                        ForEach(model.undos) { u in
                            Text("\(Self.formatter.string(from: u.completedAt)) の復旧(\(RecoveryRemainingText.days(seconds: u.secondsLeft)))")
                                .tag(u.requestId as String?)
                        }
                    }
                    .pickerStyle(.inline)
                    .labelsHidden()
                } header: {
                    Text("取り消す復旧")
                } footer: {
                    Text(model.consequence).accessibilityIdentifier("recovery.undo.consequence")
                }
                Section {
                    SecureField("選んだ復旧の直前のマスターパスワード", text: $model.oldPassword)
                        .textContentType(.password)
                        .accessibilityIdentifier("recovery.undo.password")
                    if model.needsSecretKey {
                        TextField("シークレットキー(復旧の前のもの)", text: $model.secretKey)
                            .textInputAutocapitalization(.characters)
                            .autocorrectionDisabled()
                            .font(.body.monospaced())
                            .accessibilityIdentifier("recovery.undo.secretKey")
                    }
                }
                Section {
                    Button(role: .destructive) { Task { await model.submit() } } label: {
                        Text("復旧を取り消す").frame(maxWidth: .infinity, minHeight: 44)
                    }
                    .disabled(!model.canSubmit)
                    .accessibilityIdentifier("recovery.undo.submit")
                }
            }
        }
        .navigationTitle("復旧の取り消し")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar { ToolbarItem(placement: .cancellationAction) { Button("閉じる", action: onClose).accessibilityIdentifier("recovery.undo.close") } }
        .overlay { if model.busy { BusyOverlay() } }
    }
}

// MARK: - 設定

/// 家族リカバリーの設定の画面(解錠中)。
struct FamilyRecoveryView: View {
    @EnvironmentObject private var container: AppContainer

    var body: some View {
        FamilyRecoveryContent(model: RecoverySetupViewModel(gateway: RecoveryBackend.setup(for: container)), watch: container.recoveryWatch)
            // 承認者を決めたら、導入の後半の案内と一覧の入口を読み直す
            .onDisappear { Task { await container.setupGuide.refresh() } }
    }
}

struct FamilyRecoveryContent: View {
    @StateObject private var model: RecoverySetupViewModel
    @ObservedObject private var watch: RecoveryWatchModel
    @EnvironmentObject private var container: AppContainer
    @State private var confirmRemove = false
    @State private var showApprove = false
    @State private var connectQrFor: ApproverForModel?
    @State private var stopping: RecoveryRequestModel?

    init(model: RecoverySetupViewModel, watch: RecoveryWatchModel) {
        _model = StateObject(wrappedValue: model)
        self.watch = watch
    }

    private static let formatter: DateFormatter = {
        let f = DateFormatter()
        f.locale = Locale(identifier: "ja_JP")
        f.dateStyle = .medium
        f.timeStyle = .short
        return f
    }()

    var body: some View {
        Form {
            if let o = model.overview {
                recordSection
                currentSection(o)
                chooseSection(o)
                helpSection(o)
                requestsSection
            } else if let f = model.loadFailure {
                Section {
                    // 承認待ちは失敗ではないので、警告の色とアイコンにしない
                    Label(f.message, systemImage: f == .awaitingApproval ? "hourglass" : Theme.Symbol.failure).font(.footnote)
                        .foregroundStyle(f == .awaitingApproval ? Theme.Palette.secondaryText : Theme.Palette.warning)
                        .accessibilityElement(children: .combine)
                        .accessibilityIdentifier(f == .awaitingApproval ? "recovery.awaitingApproval" : "recovery.loadFailure")
                    Button("読み直す", systemImage: Theme.Symbol.reload) { Task { await model.load() } }
                }
            } else {
                Section { ProgressView().frame(maxWidth: .infinity) }
            }
        }
        .accessibilityIdentifier("recovery.settings")
        .navigationTitle("家族リカバリー")
        .navigationBarTitleDisplayMode(.inline)
        .overlay { if model.busy || watch.busy { BusyOverlay() } }
        .alert("操作できませんでした", isPresented: Binding(get: { model.errorMessage != nil }, set: { if !$0 { model.errorMessage = nil } })) {
            Button("閉じる", role: .cancel) {}
        } message: { Text(model.errorMessage ?? "") }
        .confirmationDialog("家族リカバリーの設定をやめますか?", isPresented: $confirmRemove, titleVisibility: .visible) {
            Button("設定をやめる", role: .destructive) { Task { await model.remove() } }
                .accessibilityIdentifier("recovery.remove.confirm")
            Button("キャンセル", role: .cancel) {}
        } message: {
            Text("やめると、マスターパスワードとリカバリーキットの両方をなくしたときに、復旧できなくなります。")
        }
        .confirmationDialog("復旧を止めますか?", isPresented: Binding(get: { stopping != nil }, set: { if !$0 { stopping = nil } }), titleVisibility: .visible, presenting: stopping) { r in
            Button("止める", role: .destructive) { Task { await watch.cancel(requestId: r.requestId) } }
                .accessibilityIdentifier("recovery.request.stop.confirm")
            Button("キャンセル", role: .cancel) {}
        } message: { r in
            Text("\(r.memberName)の復旧を止めます。止めると、新しい端末は保管庫を開けなくなります。")
        }
        .sheet(isPresented: $showApprove, onDismiss: { Task { await watch.refresh() } }) {
            RecoveryApproveView(model: RecoveryApproveViewModel(gateway: RecoveryBackend.setup(for: container))) { showApprove = false }
                .macSheetSize()
        }
        .sheet(item: $connectQrFor) { person in
            NavigationStack { RecoveryConnectQrView(person: person) { connectQrFor = nil } }.macSheetSize()
        }
        .task {
            await model.load()
            await watch.refresh()
        }
    }

    // MARK: 自分のアカウントの記録

    @ViewBuilder private var recordSection: some View {
        if let r = model.record {
            Section {
                if let undone = r.undoneAt {
                    Label("家族リカバリーでの復旧は、\(Self.formatter.string(from: undone)) に取り消されました。", systemImage: Theme.Symbol.done)
                        .font(.footnote)
                        .accessibilityElement(children: .combine)
                        .accessibilityIdentifier("recovery.record.undone")
                } else {
                    Label("あなたのアカウントは、\(Self.formatter.string(from: r.recoveredAt)) に家族リカバリーで復旧されました。", systemImage: Theme.Symbol.securityWarning)
                        .font(.footnote).foregroundStyle(Theme.Palette.warning)
                        .accessibilityElement(children: .combine)
                        .accessibilityIdentifier("recovery.record.recovered")
                }
            }
        }
    }

    // MARK: いまの設定

    @ViewBuilder private func currentSection(_ o: RecoveryOverviewModel) -> some View {
        Section {
            if o.configured {
                LabeledContent("承認者", value: o.approverName ?? "")
                    .accessibilityIdentifier("recovery.current.approver")
                if o.approverInactive {
                    Label("この承認者は、家族から削除されています。別の人を選び直してください。", systemImage: Theme.Symbol.failure)
                        .font(.footnote).foregroundStyle(Theme.Palette.warning)
                        .accessibilityElement(children: .combine)
                        .accessibilityIdentifier("recovery.current.inactive")
                }
                if let w = model.configuredWarning {
                    Label(w, systemImage: Theme.Symbol.failure)
                        .font(.footnote).foregroundStyle(Theme.Palette.warning)
                        .accessibilityElement(children: .combine)
                        .accessibilityIdentifier("recovery.current.adminWarning")
                }
                Button("設定をやめる", role: .destructive) { confirmRemove = true }
                    .accessibilityIdentifier("recovery.remove")
            } else {
                Text("未設定").foregroundStyle(Theme.Palette.secondaryText)
                    .accessibilityIdentifier("recovery.current.none")
            }
        } header: {
            Text("あなたの設定")
        } footer: {
            Text("マスターパスワードとリカバリーキットの両方をなくしたとき、承認者に手伝ってもらって復旧できます。承認者が承認してから 48 時間は待ちます。その間、あなたの端末に知らせが出て、止められます。")
        }
    }

    // MARK: 承認者を選ぶ

    @ViewBuilder private func chooseSection(_ o: RecoveryOverviewModel) -> some View {
        if !o.canConfigure {
            Section {
                Text(RecoveryFailure.rosterUnavailable.message).font(.footnote).foregroundStyle(Theme.Palette.secondaryText)
                    .accessibilityIdentifier("recovery.cannotConfigure")
            }
        } else if o.candidates.isEmpty {
            Section {
                Text("承認者に選べる家族が、まだいません。家族が登録して承認されると、選べるようになります。")
                    .font(.footnote).foregroundStyle(Theme.Palette.secondaryText)
                    .accessibilityIdentifier("recovery.noCandidates")
            }
        } else {
            Section {
                Picker("承認者", selection: $model.selected) {
                    ForEach(o.candidates) { c in
                        Text(c.isServerAdmin ? "\(c.displayName)(サーバーの管理者)" : c.displayName).tag(c.memberId as String?)
                    }
                }
                .pickerStyle(.inline)
                .labelsHidden()
                if let w = model.selectionWarning {
                    Label(w, systemImage: Theme.Symbol.failure)
                        .font(.footnote).foregroundStyle(Theme.Palette.warning)
                        .accessibilityElement(children: .combine)
                        .accessibilityIdentifier("recovery.adminWarning")
                }
            } header: {
                Text(o.configured ? "承認者を変える" : "承認者を選ぶ(1 人)")
            }
            if model.selected != nil {
                Section {
                    SecureField("マスターパスワード", text: $model.password)
                        .textContentType(.password)
                        .accessibilityIdentifier("recovery.password")
                    if model.needsSecretKey {
                        TextField("シークレットキー", text: $model.secretKey)
                            .textInputAutocapitalization(.characters)
                            .autocorrectionDisabled()
                            .font(.body.monospaced())
                            .accessibilityIdentifier("recovery.secretKey")
                    }
                    Button { Task { await model.submit() } } label: {
                        Text(o.configured ? "この人に変える" : "この人を承認者にする").frame(maxWidth: .infinity, minHeight: 44)
                    }
                    .disabled(!model.canSubmit)
                    .accessibilityIdentifier("recovery.submit")
                } footer: {
                    Text("本人の操作であることを確かめるため、いまのマスターパスワードを入力します。")
                }
            }
        }
    }

    // MARK: 承認者として手伝う

    @ViewBuilder private func helpSection(_ o: RecoveryOverviewModel) -> some View {
        if !o.approverFor.isEmpty {
            Section {
                ForEach(o.approverFor) { p in
                    HStack {
                        Text(p.name)
                        Spacer(minLength: 0)
                        if p.connectQr != nil {
                            Button("承認者の QR を表示") { connectQrFor = p }
                                .buttonStyle(.borderless)
                                .accessibilityIdentifier("recovery.help.connectQr.\(p.memberId)")
                        }
                    }
                    .accessibilityIdentifier("recovery.help.person.\(p.memberId)")
                }
                Button("復旧を承認する(復旧の QR を読み取る)", systemImage: "qrcode.viewfinder") { showApprove = true }
                    .accessibilityIdentifier("recovery.help.approve")
            } header: {
                Text("あなたを承認者に選んでいる人")
            } footer: {
                Text("手伝うとき: 1) 本人の新しい端末に「承認者の QR」を読み取ってもらう。2) 新しい端末に出た「復旧の QR」をここで読み取り、照合の語を見比べて承認する。必ず、本人が目の前に居ることを確かめてください。")
            }
        }
    }

    // MARK: 進行中の要求

    @ViewBuilder private var requestsSection: some View {
        if let s = watch.status {
            let mine = s.incoming.filter { $0.inProgress || $0.configLost }
            let approved = s.approved.filter { $0.inProgress }
            // 自分への要求・自分が承認した要求は上の行で出すので、家族の知らせからは除く
            let shown = Set(mine.map(\.memberId) + approved.map(\.memberId))
            let family = s.family.filter { !$0.isSelf && !shown.contains($0.memberId) }
            if !mine.isEmpty || !approved.isEmpty || !family.isEmpty {
                Section("進んでいる復旧") {
                    ForEach(mine + approved) { r in requestRow(r) }
                    ForEach(family) { n in
                        TimelineView(.periodic(from: .now, by: 60)) { _ in
                            Text("\(n.memberName)の復旧が進んでいます(\(watch.remainingText(n)))。")
                                .font(.footnote)
                                .accessibilityIdentifier("recovery.family.\(n.memberId)")
                        }
                    }
                }
            }
        }
    }

    private func requestRow(_ r: RecoveryRequestModel) -> some View {
        TimelineView(.periodic(from: .now, by: 60)) { _ in
            VStack(alignment: .leading, spacing: Theme.Spacing.xs) {
                Text("\(r.memberName)の復旧(承認者: \(r.approverName))").font(.body)
                Text(r.configLost && !r.inProgress
                    ? "完了せずに終わりました。家族リカバリーの設定は消えています。設定し直してください。"
                    : [r.stage.title, watch.remainingText(r)].compactMap { $0 }.joined(separator: "・"))
                    .font(.footnote).foregroundStyle(Theme.Palette.secondaryText)
                    .accessibilityIdentifier("recovery.request.state.\(r.requestId)")
                if r.canCancel {
                    Button("止める", role: .destructive) { stopping = r }
                        .buttonStyle(.borderless)
                        .frame(minHeight: 44)
                        .accessibilityIdentifier("recovery.request.stop.\(r.requestId)")
                }
            }
            .accessibilityIdentifier("recovery.request.\(r.requestId)")
        }
    }
}

/// 口の選び方(解錠中は Kotlin の実体)。DEBUG の `-gkxDemoItems 1` では見本(メモリ上)。
@MainActor
enum RecoveryBackend {
    static func setup(for container: AppContainer) -> RecoverySetupGateway {
        #if DEBUG
        if ItemsBackend.demoEnabled { return demoSetup }
        #endif
        if let vault = container.unlockedVault { return KotlinRecoverySetupGateway(vault: vault) }
        return InMemoryRecoverySetupGateway()
    }

    #if DEBUG
    /// 見本: 選べる人は、花子と、サーバーの管理者の太郎。自分を承認者に選んでいるのは次郎。
    static let demoSetup: InMemoryRecoverySetupGateway = {
        var o = RecoveryOverviewModel()
        o.canConfigure = true
        o.candidates = [
            ApproverCandidateModel(memberId: "hanako", displayName: "花子", isServerAdmin: false),
            ApproverCandidateModel(memberId: "taro", displayName: "太郎", isServerAdmin: true),
        ]
        o.approverFor = [ApproverForModel(memberId: "jiro", name: "次郎", connectQr: "gkx://connect?v=1&demo=1")]
        return InMemoryRecoverySetupGateway(o)
    }()

    /// 見本: 自分への要求が進んでいる(`-gkxDemoRecovery alert`)・取り消せる完了が 2 件ある(`undo`)。
    static let demoWatch: InMemoryRecoveryWatchGateway = {
        var s = RecoveryStatusModel()
        switch UserDefaults.standard.string(forKey: "gkxDemoRecovery") {
        case "alert":
            s.incoming = [InMemoryRecoveryWatchGateway.request("demo-request", approver: "花子", seconds: 172_800 - 60)]
        case "undoOne": // 取り消せる完了が 1 件(取り消すと帯に出すものが無くなる)
            s.undos = [RecoveryUndoModel(requestId: "demo-undo-1", completedAt: Date().addingTimeInterval(-86_400), secondsLeft: 29 * 86_400)]
        case "undo":
            s.undos = [
                RecoveryUndoModel(requestId: "demo-undo-2", completedAt: Date().addingTimeInterval(-86_400), secondsLeft: 29 * 86_400),
                RecoveryUndoModel(requestId: "demo-undo-1", completedAt: Date().addingTimeInterval(-10 * 86_400), secondsLeft: 20 * 86_400),
            ]
        default: break
        }
        return InMemoryRecoveryWatchGateway(s)
    }()
    #endif
}

// MARK: - 承認者: 承認者の QR を見せる

/// 復旧する本人の新しい端末に読んでもらう承認者の QR(接続先・指紋・その人のメンバー ID。秘密は入らない)。
struct RecoveryConnectQrView: View {
    let person: ApproverForModel
    let onClose: () -> Void

    var body: some View {
        Form {
            Section {
                if let text = person.connectQr, let image = QRCodeImage.make(from: text) {
                    Image(platformImage: image).interpolation(.none).resizable().scaledToFit()
                        .frame(maxWidth: 280, maxHeight: 280)
                        .padding(Theme.Spacing.s)
                        .background(Theme.Palette.qrBackground)
                        .frame(maxWidth: .infinity)
                        .accessibilityLabel("\(person.name)に見せる承認者の QR")
                        .accessibilityIdentifier("recovery.connectQr")
                        .modifier(DebugAccessibilityValue(value: text))
                }
            } footer: {
                Text("\(person.name)の新しい端末で GilKaxa を開き、「家族に手伝ってもらって復旧する」からこの QR を読み取ってもらいます。この QR に秘密は入っていません。")
            }
        }
        .navigationTitle("承認者の QR")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar { ToolbarItem(placement: .cancellationAction) { Button("閉じる", action: onClose).accessibilityIdentifier("recovery.connectQr.close") } }
    }
}

// MARK: - 承認者: 承認する

struct RecoveryApproveView: View {
    @StateObject private var model: RecoveryApproveViewModel
    private let onClose: () -> Void
    @State private var camera: CameraStatus = .checking

    init(model: RecoveryApproveViewModel, onClose: @escaping () -> Void) {
        _model = StateObject(wrappedValue: model)
        self.onClose = onClose
    }

    var body: some View {
        NavigationStack {
            Form {
                if let f = model.failure {
                    Section { RecoveryFailureBanner(failure: f) { model.dismissFailure() } }
                        .listRowBackground(Color.clear)
                        .listRowInsets(EdgeInsets())
                }
                switch model.step {
                case .scan: scanSections
                case .confirm(let p): confirmSections(p)
                case .approved(let name): approvedSection(name)
                }
            }
            .navigationTitle("復旧を承認する")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(model.step == .scan ? "キャンセル" : "閉じる", action: onClose)
                        .disabled(model.busy)
                        .accessibilityIdentifier("recovery.approve.close")
                }
            }
        }
        .overlay { if model.busy { BusyOverlay() } }
    }

    @ViewBuilder private var scanSections: some View {
        Section {
            Text("本人の新しい端末に出ている「復旧の QR」\(QRScanWording.howTo)")
                .font(.body).foregroundStyle(Theme.Palette.secondaryText)
        }
        .listRowBackground(Color.clear)
        Section {
            scanner
                .frame(height: 280)
                .frame(maxWidth: .infinity)
                .accessibilityLabel("復旧の QR の読み取り枠")
                .accessibilityIdentifier("recovery.approve.scanner")
        }
        .listRowInsets(EdgeInsets())
        #if DEBUG
        Section("テスト用(DEBUG ビルドのみ)") {
            TextField("復旧の QR の文字列を貼り付け", text: $model.pastedQr, axis: .vertical)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
                .accessibilityIdentifier("recovery.approve.debug.qrText")
            Button("この QR を使う") { Task { await model.handleScannedCode(model.pastedQr) } }
                .disabled(model.pastedQr.isEmpty)
                .accessibilityIdentifier("recovery.approve.debug.qrSubmit")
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
                Task { await model.handleScannedCode(code) }
            })
        }
    }

    @ViewBuilder private func confirmSections(_ p: RecoveryApprovalPreviewModel) -> some View {
        Section {
            LabeledContent("復旧する人", value: p.memberName)
                .accessibilityIdentifier("recovery.approve.member")
        }
        Section {
            VerificationWordsView(words: p.words)
        } header: {
            Text("照合の語")
        } footer: {
            Text("新しい端末に出ている語と、1 語ずつ見比べてください。1 語でも違えば、承認しないでください(別の端末が割り込んでいる疑いがあります)。")
        }
        Section {
            Toggle("\(p.memberName)本人が目の前に居て、語がすべて同じです", isOn: $model.confirmed)
                .accessibilityIdentifier("recovery.approve.confirmed")
        } footer: {
            Text("電話やメッセージで頼まれただけのときは、承認しないでください。承認すると 48 時間の待機が始まり、そのあと新しい端末が\(p.memberName)の保管庫を開けるようになります。")
        }
        Section {
            Button { Task { await model.approve() } } label: { Text("承認する").frame(maxWidth: .infinity, minHeight: 44) }
                .buttonStyle(.borderedProminent).controlSize(.large)
                .disabled(!model.canApprove)
                .accessibilityIdentifier("recovery.approve.submit")
            Button("語が違う・本人が居ない(承認しない)", role: .destructive) { model.reject() }
                .frame(maxWidth: .infinity, minHeight: 44)
                .accessibilityIdentifier("recovery.approve.reject")
        }
        .listRowBackground(Color.clear)
    }

    @ViewBuilder private func approvedSection(_ name: String) -> some View {
        Section {
            Label("承認しました", systemImage: Theme.Symbol.verified).font(.headline)
                .accessibilityIdentifier("recovery.approve.done")
            Text("48 時間の待機が始まりました。\(name)のほかの端末には知らせが出て、\(name)本人・あなた・管理者が止められます。48 時間が過ぎたら、新しい端末で続きを行ってもらってください。")
                .font(.footnote).foregroundStyle(Theme.Palette.secondaryText)
        }
    }
}
