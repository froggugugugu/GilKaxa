#if DEBUG
import GkxApp
import SwiftUI

/// **DEBUG・XCUITest 専用**の起動の口(T55)。ファイル全体が `#if DEBUG` なので、Release ビルドには型ごと含まれない。
///
/// | 起動引数 | 動き |
/// | -------- | ---- |
/// | `-gkxLoopback 1` | 通信の代わりにプロセス内の模擬サーバー(`LoopbackServer`)を使う。端末鍵はメモリ、Face ID は本物の口(`FaceIDBiometricUnlock`)。データは起動ごとに新しい一時ディレクトリ。画面の端に操作パネル(`debug.loopback.*`)を出す |
/// | `-gkxAutoLockSeconds <秒>` | 自動ロックの設定を書く(0 = 背面に移ったらすぐロック。解錠のシナリオ用) |
/// | `-gkxSpikeS4 <件数>` | S-4 の計測の用意(`SpikeS4Setup.swift`)。合成のログインを計測用の置き場に作る。実データは開かない |
/// | `-gkxSelfCheck bad` / `ok` | (`-gkxLoopback 1` と併用)模擬サーバーのセルフチェックの結果を、異常 1 件 / すべて正常にする。無ければ結果なし |
/// | `-gkxFreshData 1` | 本番の組み立て(実サーバーと通信)のまま、データだけを起動ごとに新しい一時ディレクトリに置く(実サーバーの XCUITest 用) |
///
/// `LoopbackServer` は端末署名を検証しない模擬なので、ここ以外(本番の経路)から作らない。
enum DebugLaunch {
    /// 単体テストのホストとして起動されたか(XCTest が付ける環境変数)。macOS で、起動しただけで本物の組み立てを作らないために使う。
    static var isHostingTests: Bool { ProcessInfo.processInfo.environment["XCTestConfigurationFilePath"] != nil }

    static var loopbackEnabled: Bool { UserDefaults.standard.bool(forKey: "gkxLoopback") }
    static var freshDataEnabled: Bool { UserDefaults.standard.bool(forKey: "gkxFreshData") }

    /// `-gkxLoopback 1` のときだけ作る(プロセスに 1 つ)。
    @MainActor static let loopback: LoopbackHarness? = loopbackEnabled ? LoopbackHarness() : nil

    /// 起動引数に応じた組み立て。どちらも無ければ nil(本番と同じ組み立て)。
    @MainActor static func stageFactory() -> StageFactory? {
        applyAutoLockArgument()
        // S-4 の計測の用意(`-gkxSpikeS4 <件数>`。SpikeS4Setup.swift)。指定が無い普通の起動では、残っている計測用のデータを片付ける
        #if os(iOS)
        if spikeS4Count != nil { return idleStageFactory }
        SpikeS4Setup.cleanUp()
        #endif
        if let harness = loopback {
            let server = harness.server
            applySelfCheckArgument(to: server)
            return .make(dataDirectory: newDataDirectory("app")) { dir in
                AppFactory(dataDirectory: dir, loopback: server, biometrics: FaceIDBiometricUnlock.shared)
            }
        }
        if freshDataEnabled { return .make(dataDirectory: newDataDirectory("app")) }
        return nil
    }

    /// `-gkxAutoLockSeconds <秒>`: 自動ロックの設定(`gkx.autoLockSeconds`)を書く。0 は背面に移ったらすぐロック。
    /// 起動引数の値は文字列で届き、設定は数値だけを受け付けるので、ここで数値にして書く。
    static func applyAutoLockArgument() {
        guard let raw = UserDefaults.standard.string(forKey: "gkxAutoLockSeconds"), let seconds = TimeInterval(raw) else { return }
        UserDefaults.standard.set(seconds, forKey: SecuritySettings.autoLockKey)
    }

    /// 起動ごとに新しい一時ディレクトリ(前回のテストのデータを持ち込まない)。
    /// `-gkxSelfCheck bad`: 模擬サーバーの管理の状態に、異常が 1 件のセルフチェック(Tailscale)を入れる(FR-028 #3 の画面の確認用)。
    /// `ok` はすべて正常。指定が無ければ項目を返さない(古いサーバーと同じ)。
    @MainActor static func applySelfCheckArgument(to server: LoopbackServer) {
        switch UserDefaults.standard.string(forKey: "gkxSelfCheck") {
        case "bad":
            server.selfCheckJson = #"""
            {"checked_at":1800000000,"ok":false,"items":[
              {"id":"disk","ok":true,"code":"ok","message":"ディスクの空きは十分です。"},
              {"id":"tailscale","ok":false,"code":"tailscale_no_address","message":"サーバーが Tailscale につながっていません。","fix":"手順書 ops/tailscale.md の §7.2 を上から順に確かめてください。"}]}
            """#
        case "ok":
            server.selfCheckJson = #"{"checked_at":1800000000,"ok":true,"items":[{"id":"disk","ok":true,"code":"ok","message":"ディスクの空きは十分です。"}]}"#
        default:
            break
        }
    }

    static func newDataDirectory(_ label: String) -> String {
        let url = FileManager.default.temporaryDirectory
            .appendingPathComponent("gkx-uitest-\(label)-\(UUID().uuidString)", isDirectory: true)
        try? FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
        return url.path
    }
}

/// Loopback の模擬サーバーと、その操作(招待の発行・オフライン・2 台目の端末)。操作パネルから使う。
@MainActor
final class LoopbackHarness: ObservableObject {
    let server = LoopbackServer(serverId: LoopbackServer.companion.DEFAULT_SERVER_ID)

    @Published private(set) var lastInvite = ""
    @Published private(set) var online = true
    @Published private(set) var itemWrites = 0
    /// 2 台目の端末の状態(`none` / `enrolling` / `enrolled` / `error:<理由>`)。
    @Published private(set) var secondStatus = "none"
    @Published private(set) var secondDeviceId = ""
    /// 2 台目の端末の同期状態(バーと同じ文言)。
    @Published private(set) var secondSync = ""
    /// 2 台目の端末(本人)の「パスワード変更を促す一覧」(`<件数>:<名前,…>`。FR-011 の本人側の確認)。
    @Published private(set) var secondReview = ""

    private var secondRuntime: AppRuntime?
    private var secondVault: UnlockedVault?

    /// 置いた合成のパスキーの数と、最後に置いたものの識別子(`<件数>:<保管庫 ID/アイテム ID>`。解錠していなければ `locked`)。
    @Published private(set) var stagedPasskey = ""
    private var stagedPasskeys = 0

    /// 自動入力拡張がパスキーを登録したのと同じ状態を作る(受け渡し領域に置くだけ。取り込むのは本体の解錠の直後・前面への復帰)。
    func stageSamplePasskey(in vault: UnlockedVault?) {
        guard let vault, !vault.isLocked else { stagedPasskey = "locked"; return }
        stagedPasskeys += 1
        let id = server.stageSamplePasskey(vault: vault, rpId: "passkey\(stagedPasskeys).example", userName: "hanako")
        stagedPasskey = "\(stagedPasskeys):\(id)"
    }

    func issueInvite(role: String) { lastInvite = server.issueInvite(role: role); refresh() }

    /// 主の端末(AppContainer)に接続の復帰を知らせる口。本物の端末では `NetworkMonitor`(経路の変化)が呼ぶ。
    var onOnline: (() -> Void)?

    func setOnline(_ value: Bool) {
        let restored = value && !server.online
        server.online = value
        if restored {
            onOnline?()
            secondRuntime?.onNetworkAvailable()
        }
        refresh()
    }

    func refresh() {
        online = server.online
        itemWrites = Int(server.itemWriteCount)
    }

    /// 2 台目の端末(メンバー「子」)を同じ模擬サーバーに導入する。管理者の承認は管理画面で行う。
    func enrollSecondDevice() async {
        guard secondRuntime == nil else { return }
        secondStatus = "enrolling"
        do {
            let runtime = try AppFactory(dataDirectory: DebugLaunch.newDataDirectory("second"), loopback: server).launch()
            secondRuntime = runtime
            guard let setup = (runtime.currentState as? AppStateNotEnrolled)?.setup else { secondStatus = "error:state"; return }
            let backend = LiveOnboardingBackend(setup: setup)
            if let f = await backend.scanInvite(server.issueInvite(role: "member")) { secondStatus = "error:scan \(f)"; return }
            if let f = await backend.submitPassword(displayName: "子", deviceName: "子の iPhone", masterPassword: "second device password 1") {
                secondStatus = "error:password \(f)"; return
            }
            guard case .savingKit(let progress) = backend.step else { secondStatus = "error:kit"; return }
            backend.markKitSaved(.other)
            backend.confirmKit(secretKey: progress.kit.secretKey, recoveryCode: progress.kit.recoveryCode)
            _ = await backend.finish()
            guard let vault = (runtime.currentState as? AppStateUnlocked)?.vault else { secondStatus = "error:unlock"; return }
            secondVault = vault
            secondDeviceId = vault.deviceId
            secondStatus = "enrolled"
        } catch {
            secondStatus = "error:\(error)"
        }
        refresh()
    }

    /// 2 台目の端末で 1 回同期し、状態の文言を出す(無効化のあとに同期が止まることを確かめる)。
    func syncSecondDevice() async {
        guard let vault = secondVault else { secondSync = "no-device"; return }
        secondSync = "syncing"
        do {
            _ = try await vault.syncNow()
            secondSync = SyncPresentation.make(SyncState(kotlin: vault.currentSyncStatus)).barText
        } catch {
            secondSync = "error:\(error)"
        }
        refresh()
    }

    /// ボタンを押した時点で同期中にする(XCUITest が前の結果を完了と見誤らないように)。
    func markSecondSyncStarted() { secondSync = "syncing" }

    /// 2 台目の端末で同期して個人保管庫を受け取り、ログインを 1 件作って送る(承認のあとに使う)。
    func addLoginOnSecondDevice() async {
        guard let vault = secondVault else { secondSync = "no-device"; return }
        // 承認の前は個人保管庫が届いていないので、先に 1 回同期して受け取る
        _ = try? await vault.syncNow()
        let form = ItemForm.companion.login(name: "子の銀行", username: "ko", password: "second-device-secret", url: "https://bank.example", notes: "")
        if let err = vault.createItem(form: form) as? AppResultErr { secondSync = "error:create \(err.error)"; return }
        await syncSecondDevice()
    }

    /// 2 台目の端末(本人)の「パスワード変更を促す一覧」を読む。無効化のあとも端末内のデータから作れる。
    func readSecondReview() {
        guard let vault = secondVault else { secondReview = "no-device"; return }
        let list = vault.passwordChangeReview()
        secondReview = "\(list.count):" + list.map(\.name).joined(separator: ",")
    }
}

/// 操作パネルを開くボタン(画面の左下)。`-gkxLoopback 1` のときだけ出す。
struct LoopbackDebugOverlay: ViewModifier {
    @State private var open = false

    func body(content: Content) -> some View {
        if let harness = DebugLaunch.loopback {
            content
                .overlay(alignment: .bottomLeading) {
                    Button { open = true } label: {
                        Image(systemName: "ladybug").font(.footnote).padding(Theme.Spacing.s)
                    }
                    .background(Theme.Palette.surface.opacity(0.8), in: Circle())
                    .padding(.leading, Theme.Spacing.s)
                    .padding(.bottom, 56)
                    .accessibilityLabel("Loopback の操作")
                    .accessibilityIdentifier("debug.loopback.open")
                }
                .sheet(isPresented: $open) { LoopbackDebugPanel(harness: harness) }
        } else {
            content
        }
    }
}

/// 合成の取り込み(XCUITest 用。実データは入れない)。同じサイト・同じユーザー名の重複、パスキー、対応していない種類を含む。
struct SampleImportSource: ImportSource {
    func load() async throws -> ImportBatch {
        func login(_ title: String, _ user: String, _ pass: String, _ url: String, _ at: Int64) -> ImportedItem {
            ImportedItem(title: title, modifiedAt: KotlinLong(value: at), credentials: [ImportedCredentialPassword(username: user, password: pass, urls: [url])])
        }
        return ImportBatch(sourceName: "合成の取り込み元", items: [
            login("銀行(古い)", "hanako", "old-pw", "https://bank.example/login", 100),
            login("銀行", "hanako", "new-pw", "https://bank.example", 300),
            login("通販", "hanako", "shop-pw", "https://shop.example", 100),
            ImportedItem(title: "Wi-Fi", modifiedAt: nil, credentials: [ImportedCredentialNote(text: "ルーターの裏")]),
            ImportedItem(title: "予備のカード", modifiedAt: nil, credentials: [ImportedCredentialCard(number: "4111 1111 1111 1111", holder: "TARO", expiry: "07/31", code: "123")]),
            ImportedItem(title: "GitHub", modifiedAt: nil, credentials: [ImportedCredentialPasskey(relyingParty: "github.com", username: "taro")]),
            ImportedItem(title: "自宅", modifiedAt: nil, credentials: [ImportedCredentialUnsupported(kind: "wifi")]),
        ], diagnostics: ["sample"])
    }
}

private struct LoopbackDebugPanel: View {
    @ObservedObject var harness: LoopbackHarness
    @EnvironmentObject private var imports: ImportCoordinator
    @EnvironmentObject private var container: AppContainer
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            List {
                Section("招待") {
                    Button("管理者の招待を発行") { harness.issueInvite(role: "admin") }
                        .accessibilityIdentifier("debug.loopback.issueAdmin")
                    Text(harness.lastInvite.isEmpty ? "(未発行)" : harness.lastInvite)
                        .font(.caption.monospaced())
                        .lineLimit(2) // 読み上げのラベルは全文のまま(パネルを 1 画面に収める)
                        .accessibilityIdentifier("debug.loopback.invite")
                }
                Section("通信") {
                    Text(harness.online ? "online" : "offline").accessibilityIdentifier("debug.loopback.onlineState")
                    Button("オフラインにする") { harness.setOnline(false) }.accessibilityIdentifier("debug.loopback.goOffline")
                    Button("オンラインに戻す") { harness.setOnline(true) }.accessibilityIdentifier("debug.loopback.goOnline")
                    Text("itemWrites=\(harness.itemWrites)").accessibilityIdentifier("debug.loopback.itemWrites")
                }
                Section("取り込み") {
                    // パネルを閉じてから届ける(シートを 2 枚重ねない)
                    Button("合成の取り込みを届ける") {
                        dismiss()
                        DispatchQueue.main.asyncAfter(deadline: .now() + 0.8) { imports.receive(SampleImportSource()) }
                    }
                    .accessibilityIdentifier("debug.loopback.importSample")
                }
                Section("2 台目の端末") {
                    Button("2 台目を導入(メンバー「子」)") { Task { await harness.enrollSecondDevice() } }
                        .accessibilityIdentifier("debug.loopback.enrollSecond")
                    Text("second=\(harness.secondStatus)").accessibilityIdentifier("debug.loopback.second")
                    Text(harness.secondDeviceId).font(.caption.monospaced()).accessibilityIdentifier("debug.loopback.secondDeviceId")
                    Button("2 台目で同期") { harness.markSecondSyncStarted(); Task { await harness.syncSecondDevice() } }
                        .accessibilityIdentifier("debug.loopback.syncSecond")
                    Text("secondSync=\(harness.secondSync)").accessibilityIdentifier("debug.loopback.secondSync")
                    Button("2 台目にログインを追加") { harness.markSecondSyncStarted(); Task { await harness.addLoginOnSecondDevice() } }
                        .accessibilityIdentifier("debug.loopback.addSecondLogin")
                    Button("2 台目の変更を促す一覧を読む") { harness.readSecondReview() }
                        .accessibilityIdentifier("debug.loopback.readSecondReview")
                    Text("secondReview=\(harness.secondReview)").accessibilityIdentifier("debug.loopback.secondReview")
                }
                Section("パスキー(拡張の代わり)") {
                    // 既存のシナリオはこの上の行を画面内にある前提で押すので、節は最後に足す(List は画面の外の行を作らない)
                    // 拡張は XCUITest から動かせないので、拡張が登録したのと同じ状態(受け渡し領域に 1 件)を作る
                    Button("合成のパスキーを受け渡し領域に置く") {
                        harness.stageSamplePasskey(in: (container.app?.runtime?.currentState as? AppStateUnlocked)?.vault)
                    }
                    .accessibilityIdentifier("debug.loopback.stagePasskey")
                    Text("stagedPasskey=\(harness.stagedPasskey)").accessibilityIdentifier("debug.loopback.stagedPasskey")
                }
            }
            .navigationTitle("Loopback(DEBUG)")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("閉じる") { dismiss() }.accessibilityIdentifier("debug.loopback.close")
                }
            }
            .onAppear { harness.refresh() }
        }
    }
}
#endif
