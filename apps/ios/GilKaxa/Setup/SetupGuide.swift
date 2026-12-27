#if os(iOS)
import AuthenticationServices
#endif
import GkxApp
import SwiftUI

// 導入の後半の案内(FR-031): 承認者の選択 → 自動入力の有効化。
// 次に出す段は Kotlin の `SetupGuide`(`UnlockedVault.setupGuide(autoFillEnabled:)`)が決め、ここは写して出すだけ(Swift で段を決めない)。

/// 次に出す段(Kotlin の `SetupStep` の写し)。
enum SetupStepModel: Equatable {
    case chooseApprover, enableAutoFill, done
}

/// 承認者の段の状態(Kotlin の `ApproverSetup` の写し)。
enum ApproverSetupModel: Equatable {
    case configured, choose, waitingForApproval, noOneToChoose, unknown

    var statusText: String {
        switch self {
        case .configured: return "設定済み"
        case .choose: return "未設定"
        case .waitingForApproval: return "管理者の承認を待っています。承認されたら選べます"
        case .noOneToChoose: return "選べる家族が、まだいません。家族が登録したら選べます"
        case .unknown: return "いまは確かめられません。あとで、メニューの「家族リカバリー」から設定できます"
        }
    }
}

struct SetupGuideModel: Equatable {
    var next: SetupStepModel
    var approver: ApproverSetupModel
    var autoFillEnabled: Bool
    /// 選べる人が管理者だけ(注意を出したうえで選べる)。
    var onlyAdminCandidates = false
}

@MainActor
protocol SetupGuideGateway: AnyObject {
    /// いまの案内。読めなければ nil(案内を出さない)。
    func guide() async -> SetupGuideModel?
}

/// Kotlin の実体。自動入力が有効かは OS に聞いた値を渡す(判定は Kotlin)。
/// Mac には自動入力拡張が無いので、その段は「済み」として渡す(Kotlin は承認者の段だけを見る)。
@MainActor
final class KotlinSetupGuideGateway: SetupGuideGateway {
    private let vault: UnlockedVault
    private let autoFillEnabled: () async -> Bool

    init(vault: UnlockedVault, autoFillEnabled: @escaping () async -> Bool) {
        self.vault = vault
        self.autoFillEnabled = autoFillEnabled
    }

    func guide() async -> SetupGuideModel? {
        #if os(macOS)
        let enabled = true
        #else
        let enabled = await autoFillEnabled()
        #endif
        guard !vault.isLocked, let g = try? await vault.setupGuide(autoFillEnabled: enabled) else { return nil }
        // 問い合わせのあいだにロックされたら、案内を立てない
        guard !vault.isLocked else { return nil }
        let next: SetupStepModel = g.next == .chooseApprover ? .chooseApprover : (g.next == .enableAutofill ? .enableAutoFill : .done)
        let approver: ApproverSetupModel
        switch g.approver {
        case .configured: approver = .configured
        case .choose: approver = .choose
        case .waitingForApproval: approver = .waitingForApproval
        case .noOneToChoose: approver = .noOneToChoose
        default: approver = .unknown
        }
        return SetupGuideModel(next: next, approver: approver, autoFillEnabled: g.autoFillEnabled, onlyAdminCandidates: g.onlyAdminCandidates)
    }
}

@MainActor
final class InMemorySetupGuideGateway: SetupGuideGateway {
    var model: SetupGuideModel?
    private(set) var reads = 0

    init(_ model: SetupGuideModel? = nil) { self.model = model }

    func guide() async -> SetupGuideModel? {
        reads += 1
        return model
    }
}

/// アプリに 1 つ。導入の直後に案内を出し、承認者をいま選べるあいだは一覧に入口を出し続ける。
@MainActor
final class SetupGuideCoordinator: ObservableObject {
    @Published private(set) var model: SetupGuideModel?
    /// 導入の直後の案内の画面を出しているか。
    @Published var presented = false

    private let gateway: () -> SetupGuideGateway?
    private let enabled: Bool
    /// 読み直しの通し番号(後から始めた読み直しや、ロックでの片付けを、古い応答で上書きしない)。
    private var generation = 0

    /// [enabled] が false なら何もしない(XCUITest の既定。DEBUG の起動引数 `-gkxSkipSetupGuide 1`)。
    init(enabled: Bool = true, gateway: @escaping () -> SetupGuideGateway?) {
        self.enabled = enabled
        self.gateway = gateway
    }

    /// 一覧の上に出す入口(承認者を、いま選べるのに決めていないときだけ)。
    var showsApproverReminder: Bool { model?.approver == .choose && !presented }

    /// 読み直す(解錠の直後・設定の画面から戻ったとき・前面への復帰)。読めなければ前の値を消す。
    func refresh() async {
        guard enabled else { return }
        generation += 1
        let mine = generation
        let read = await gateway()?.guide()
        guard mine == generation else { return }
        model = read
    }

    /// 導入を終えた直後: することが残っていれば案内を出す。
    func startAfterOnboarding() async {
        await refresh()
        if let m = model, m.next != .done { presented = true }
    }

    func close() { presented = false }

    /// ロック・未導入に戻ったら消す。
    func clear() {
        generation += 1
        model = nil
        presented = false
    }
}

/// 導入の直後の案内。項目ごとに状態を出し、Kotlin が決めた「次の段」を主なボタンにする。「あとで」で閉じられる。
struct SetupGuideView: View {
    @ObservedObject var coordinator: SetupGuideCoordinator
    @Environment(\.scenePhase) private var scenePhase
    @State private var showApprover = false
    #if os(iOS)
    @State private var settingsFailed = false
    #endif

    var body: some View {
        NavigationStack {
            Form {
                if let m = coordinator.model {
                    Section {
                        Text("GilKaxa を安心して使うために、あと少しだけ設定があります。あとからでも設定できます。")
                            .font(.subheadline).foregroundStyle(Theme.Palette.secondaryText)
                    }
                    .listRowBackground(Color.clear)
                    approverSection(m)
                    #if os(iOS)
                    autoFillSection(m)
                    #endif
                    if m.next == .done {
                        Section {
                            Label("設定は済みました", systemImage: Theme.Symbol.done).font(.headline)
                                .accessibilityIdentifier("setup.done")
                        }
                    }
                }
            }
            .navigationTitle("次の設定")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button(coordinator.model?.next == .done ? "閉じる" : "あとで") { coordinator.close() }
                        .accessibilityIdentifier("setup.close")
                }
            }
            .navigationDestination(isPresented: $showApprover) { FamilyRecoveryView() }
        }
        #if os(macOS)
        .frame(minWidth: 480, minHeight: 420)
        #endif
        // 設定アプリから戻ったときに、Kotlin に次の段を聞き直す(承認者の画面から戻ったときは FamilyRecoveryView が読み直す)
        .onChange(of: scenePhase) { _, phase in if phase == .active { Task { await coordinator.refresh() } } }
    }

    @ViewBuilder private func approverSection(_ m: SetupGuideModel) -> some View {
        Section {
            LabeledContent("家族リカバリーの承認者", value: m.approver == .configured ? "設定済み" : "未設定")
                .accessibilityIdentifier("setup.approver.status")
            if m.approver != .configured && m.approver != .choose {
                Text(m.approver.statusText).font(.footnote).foregroundStyle(Theme.Palette.secondaryText)
                    .accessibilityIdentifier("setup.approver.note")
            }
            if m.approver == .choose {
                if m.onlyAdminCandidates {
                    Text("いま選べるのは、サーバーを管理している人だけです。選べますが、ほかの家族が登録したら、別の人に選び直すことをおすすめします。")
                        .font(.footnote).foregroundStyle(Theme.Palette.warning)
                        .accessibilityIdentifier("setup.approver.onlyAdmin")
                }
                step(title: "承認者を選ぶ", isNext: m.next == .chooseApprover, id: "setup.approver.choose") { showApprover = true }
            }
        } header: {
            Text("承認者を選ぶ")
        } footer: {
            Text("マスターパスワードとリカバリーキットの両方をなくしたときに、手伝ってもらう家族を 1 人決めておきます。")
        }
    }

    #if os(iOS)
    @ViewBuilder private func autoFillSection(_ m: SetupGuideModel) -> some View {
        Section {
            LabeledContent("パスワードの自動入力", value: m.autoFillEnabled ? "オン" : "オフ")
                .accessibilityIdentifier("setup.autofill.status")
            if !m.autoFillEnabled {
                step(title: "設定アプリを開く", isNext: m.next == .enableAutoFill, id: "setup.autofill.open") {
                    ASSettingsHelper.openCredentialProviderAppSettings { error in
                        if error != nil { Task { @MainActor in settingsFailed = true } }
                    }
                }
                if settingsFailed {
                    Text("設定アプリを開けませんでした。下の手順で開いてください。")
                        .font(.footnote).foregroundStyle(Theme.Palette.warning)
                }
            }
        } header: {
            Text("自動入力をオンにする")
        } footer: {
            Text("設定 → 一般 → 自動入力とパスワード で、GilKaxa をオンにします。オンにすると、Safari やアプリのログイン画面で GilKaxa のパスワードを選べます。")
        }
    }
    #endif

    /// 段のボタン。Kotlin が「次」と決めた段だけを目立たせる。
    @ViewBuilder private func step(title: String, isNext: Bool, id: String, action: @escaping () -> Void) -> some View {
        if isNext {
            Button(action: action) { Text(title).frame(maxWidth: .infinity, minHeight: 44) }
                .buttonStyle(.borderedProminent)
                .accessibilityIdentifier(id)
        } else {
            Button(title, action: action).accessibilityIdentifier(id)
        }
    }
}

/// 根の画面に付ける(iOS の一覧・Mac の 3 ペインの両方)。導入の直後に案内をシートで出す。
struct SetupGuideHost: ViewModifier {
    @ObservedObject var coordinator: SetupGuideCoordinator

    func body(content: Content) -> some View {
        content.sheet(isPresented: $coordinator.presented) { SetupGuideView(coordinator: coordinator) }
    }
}

/// 一覧の上の入口(承認者を、いま選べるのに決めていないとき)。
struct ApproverReminderSection: View {
    @EnvironmentObject private var container: AppContainer

    var body: some View { ApproverReminderContent(coordinator: container.setupGuide) }
}

private struct ApproverReminderContent: View {
    @ObservedObject var coordinator: SetupGuideCoordinator
    @EnvironmentObject private var router: AppRouter

    var body: some View {
        if coordinator.showsApproverReminder {
            Section {
                Button { router.push(.familyRecovery) } label: {
                    Label("家族リカバリーの承認者を決めましょう", systemImage: "person.2.badge.key")
                        .accessibilityElement(children: .combine)
                }
                .accessibilityIdentifier("items.approverReminder")
            } footer: {
                Text("マスターパスワードとリカバリーキットの両方をなくしたときに、手伝ってもらう家族です。")
            }
        }
    }
}
