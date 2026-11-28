#if DEBUG
import GkxApp
import SwiftUI

/// **DEBUG・XCUITest 専用**の起動の口(T55)。ファイル全体が `#if DEBUG` なので、Release ビルドには型ごと含まれない。
///
/// | 起動引数 | 動き |
/// | -------- | ---- |
/// | `-gkxLoopback 1` | 通信の代わりにプロセス内の模擬サーバー(`LoopbackServer`)を使う。端末鍵はメモリ、Face ID は本物の口(`FaceIDBiometricUnlock`)。データは起動ごとに新しい一時ディレクトリ。画面の端に操作パネル(`debug.loopback.*`)を出す |
/// | `-gkxAutoLockSeconds <秒>` | 自動ロックの設定を書く(0 = 背面に移ったらすぐロック。解錠のシナリオ用) |
/// | `-gkxFreshData 1` | 本番の組み立て(実サーバーと通信)のまま、データだけを起動ごとに新しい一時ディレクトリに置く(実サーバーの XCUITest 用) |
///
/// `LoopbackServer` は端末署名を検証しない模擬なので、ここ以外(本番の経路)から作らない。
enum DebugLaunch {
    static var loopbackEnabled: Bool { UserDefaults.standard.bool(forKey: "gkxLoopback") }
    static var freshDataEnabled: Bool { UserDefaults.standard.bool(forKey: "gkxFreshData") }

    /// `-gkxLoopback 1` のときだけ作る(プロセスに 1 つ)。
    @MainActor static let loopback: LoopbackHarness? = loopbackEnabled ? LoopbackHarness() : nil

    /// 起動引数に応じた組み立て。どちらも無ければ nil(本番と同じ組み立て)。
    @MainActor static func stageFactory() -> StageFactory? {
        applyAutoLockArgument()
        if let harness = loopback {
            let server = harness.server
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

    private var secondRuntime: AppRuntime?
    private var secondVault: UnlockedVault?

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

private struct LoopbackDebugPanel: View {
    @ObservedObject var harness: LoopbackHarness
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
                Section("2 台目の端末") {
                    Button("2 台目を導入(メンバー「子」)") { Task { await harness.enrollSecondDevice() } }
                        .accessibilityIdentifier("debug.loopback.enrollSecond")
                    Text("second=\(harness.secondStatus)").accessibilityIdentifier("debug.loopback.second")
                    Text(harness.secondDeviceId).font(.caption.monospaced()).accessibilityIdentifier("debug.loopback.secondDeviceId")
                    Button("2 台目で同期") { Task { await harness.syncSecondDevice() } }
                        .accessibilityIdentifier("debug.loopback.syncSecond")
                    Text("secondSync=\(harness.secondSync)").accessibilityIdentifier("debug.loopback.secondSync")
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
