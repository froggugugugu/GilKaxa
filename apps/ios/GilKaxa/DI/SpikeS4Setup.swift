#if DEBUG && os(iOS)
import GkxApp
import SwiftUI

// **DEBUG・iOS 専用**(macOS には入れない。ADR-021): S-4(自動入力拡張のメモリと起動。`docs/spikes/S-4.md`)の計測の用意。ファイル全体が `#if DEBUG`。
// 起動引数 `-gkxSpikeS4 <件数>` で、合成のログインを計測用の置き場(App Group の `GilKaxa-S4`)に作る。
// サーバーはプロセス内の模擬(`LoopbackServer`)で、実データの置き場と実サーバーには触れない。
// 拡張(DEBUG)は、この置き場があるあいだだけそこを読む。本体を普通に起動すると片付ける(`SpikeS4Setup.cleanUp`)。

extension DebugLaunch {
    /// `-gkxSpikeS4 <件数>`。指定が無ければ nil。
    static var spikeS4Count: Int? {
        let n = UserDefaults.standard.integer(forKey: "gkxSpikeS4")
        return n > 0 ? min(n, 10_000) : nil
    }

    /// 計測の用意のあいだ、いつもの組み立て(実データを開く)をしないための空の組み立て。
    static var idleStageFactory: StageFactory {
        StageFactory(
            platform: { PlatformStage() }, crypto: { _ in CryptoStage() }, storage: { _, _ in StorageStage() },
            sync: { _, _ in SyncStage() }, app: { _, _ in AppStage() }
        )
    }
}

enum SpikeS4Setup {
    /// 計測用の置き場と、合成のメンバーの生体の口の項目を消す。無ければ何もしない。
    static func cleanUp() {
        guard let dir = SpikeS4.directory(), FileManager.default.fileExists(atPath: dir.path) else { return }
        if let member = SpikeS4.memberId() {
            FaceIDBiometricUnlock.shared.remove(memberId: member)
            BiometricInvalidation.set(false, memberId: member)
        }
        try? FileManager.default.removeItem(at: dir)
    }
}

@MainActor
final class SpikeS4Model: ObservableObject {
    enum Phase: Equatable { case working, done, failed(String) }

    let count: Int
    @Published private(set) var phase: Phase = .working
    @Published private(set) var created = 0
    @Published private(set) var seconds = 0.0

    /// 用意が終わっても DB を開いたままにしないよう、最後に閉じる。途中で失敗したときの診断用に持つ。
    private var runtime: AppRuntime?

    init(count: Int) { self.count = count }

    func run() async {
        let start = Date()
        phase = .working
        created = 0
        SpikeS4Setup.cleanUp()
        guard let dir = SpikeS4.directory() else { phase = .failed("App Group のコンテナが使えません(署名に App Group が入っているか)"); return }
        guard LAContextAuthenticator().canEvaluate() else { phase = .failed("Face ID が使えません(端末で登録されているか)"); return }
        do {
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            let server = LoopbackServer(serverId: LoopbackServer.companion.DEFAULT_SERVER_ID)
            let runtime = try AppFactory(dataDirectory: dir.path, loopback: server, biometrics: FaceIDBiometricUnlock.shared).launch()
            self.runtime = runtime
            guard let setup = (runtime.currentState as? AppStateNotEnrolled)?.setup else { phase = .failed("state"); return }
            let backend = LiveOnboardingBackend(setup: setup)
            if let f = await backend.scanInvite(server.issueInvite(role: "admin")) { phase = .failed("scan \(f)"); return }
            if let f = await backend.submitPassword(displayName: "S-4", deviceName: "S-4 の計測", masterPassword: "s4 spike synthetic password 1") {
                phase = .failed("password \(f)"); return
            }
            guard case .savingKit(let progress) = backend.step else { phase = .failed("kit"); return }
            backend.markKitSaved(.other)
            backend.confirmKit(secretKey: progress.kit.secretKey, recoveryCode: progress.kit.recoveryCode)
            _ = await backend.finish() // 生体が使えるので、合成のメンバーの鍵が生体の口(拡張と共有)に預けられる
            guard let vault = (runtime.currentState as? AppStateUnlocked)?.vault else { phase = .failed("unlock"); return }
            try vault.memberId.write(to: dir.appendingPathComponent(SpikeS4.memberName), atomically: true, encoding: .utf8)
            _ = try? await vault.syncNow() // 個人保管庫を受け取る
            for i in 1...count {
                let n = String(format: "%04d", i)
                let form = ItemForm.companion.login(
                    name: "サイト \(n)", username: "hanako\(n)@example.com", password: "s4-synthetic-\(n)",
                    url: "https://site\(n).example/login", notes: ""
                )
                if let err = vault.createItem(form: form) as? AppResultErr { phase = .failed("create \(i): \(err.error)"); return }
                if i % 25 == 0 {
                    created = i
                    seconds = Date().timeIntervalSince(start)
                    await Task.yield()
                }
            }
            created = count
            _ = try? await vault.syncNow() // 模擬サーバーへ送り、最後の同期の時刻を付ける
            vault.lock()
            try Data().write(to: dir.appendingPathComponent(SpikeS4.markerName))
            seconds = Date().timeIntervalSince(start)
            phase = .done
        } catch {
            phase = .failed(String(describing: error))
        }
    }

    func cleanUp() {
        SpikeS4Setup.cleanUp()
        phase = .failed("片付けました。アプリを終了して、普通に起動してください。")
    }
}

/// 計測の用意の画面。`-gkxSpikeS4 <件数>` のときだけ、いつもの画面の代わりに出す。
struct SpikeS4View: View {
    @StateObject private var model: SpikeS4Model

    init(count: Int) { _model = StateObject(wrappedValue: SpikeS4Model(count: count)) }

    var body: some View {
        NavigationStack {
            List {
                Section {
                    LabeledContent("合成のログイン", value: "\(model.created) / \(model.count) 件")
                    LabeledContent("かかった時間", value: String(format: "%.1f 秒", model.seconds))
                    switch model.phase {
                    case .working:
                        HStack { ProgressView(); Text("用意しています") }
                    case .done:
                        Label("用意ができました", systemImage: "checkmark.circle.fill")
                            .accessibilityElement(children: .combine)
                            .accessibilityIdentifier("s4.done")
                    case .failed(let message):
                        Text(message).foregroundStyle(Theme.Palette.danger).accessibilityIdentifier("s4.failed")
                    }
                } footer: {
                    Text("Safari でログイン画面を開き、キーボードの上の鍵のマークから GilKaxa を選ぶと、一覧の下に計測値が出ます。実データは変えていません。終わったら GilKaxa を普通に開くと、計測用のデータは消えます。")
                }
                Section {
                    Button("計測用のデータを消す", role: .destructive) { model.cleanUp() }
                        .accessibilityIdentifier("s4.cleanUp")
                }
            }
            .navigationTitle("S-4 計測の用意(DEBUG)")
            .navigationBarTitleDisplayMode(.inline)
        }
        .task { await model.run() }
    }
}
#endif
