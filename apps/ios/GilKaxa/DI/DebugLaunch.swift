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
    /// `-gkxSkipSetupGuide 1`: 導入の後半の案内を出さない(XCUITest の既定。案内のシナリオだけ外す)。
    static var skipSetupGuide: Bool { UserDefaults.standard.bool(forKey: "gkxSkipSetupGuide") }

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

    /// 相手役(プロセス内のほかの端末)の組み立て。無操作の自動ロックは実質かけない(遅い実行で、相手役が途中でロックされないように)。
    private func peerFactory(_ label: String) -> AppFactory {
        let factory = AppFactory(dataDirectory: DebugLaunch.newDataDirectory(label), loopback: server)
        factory.autoLockAfterMillis = 30 * 24 * 60 * 60 * 1000 // 48 時間の待機を進めるシナリオより長く
        return factory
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
            let runtime = try peerFactory("second").launch()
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

    // MARK: 家族リカバリー(T129。相手の端末 = 父・子・新しい端末を、同じ模擬サーバーの上にプロセス内で作る)

    /// 主の端末の本人(パネルを開いたときに解錠中なら控える。ロック中に復旧を始めるシナリオ用)。
    var lastMainMemberId: String?

    /// 段階の印(`none` / `father` / `approved` / `requested` / `finish=<結果>` / `staged` / `approvedPending` / `advanced` / `error:<理由>`)。
    @Published private(set) var familyStatus = "none"
    /// 父(管理者)が出した招待(名簿を検証できる本物の招待。`server.issueInvite` の member 招待では共有も家族リカバリーも使えない)。
    @Published private(set) var familyInvite = ""
    /// 子の新しい端末に読ませる承認者の QR。
    @Published private(set) var familyConnectQr = ""

    private static let familyPassword = "family recovery password 1"
    private var fatherRuntime: AppRuntime?
    private var father: UnlockedVault?
    private var child: UnlockedVault?
    private var otherRuntime: AppRuntime?
    private var otherNewDevice: LiveRecoveryNewDeviceBackend?

    private func enroll(invite: String, name: String, label: String) async -> (AppRuntime, UnlockedVault)? {
        guard let runtime = try? peerFactory(label).launch(),
              let setup = (runtime.currentState as? AppStateNotEnrolled)?.setup else { return nil }
        let backend = LiveOnboardingBackend(setup: setup)
        guard await backend.scanInvite(invite) == nil,
              await backend.submitPassword(displayName: name, deviceName: "\(name)の iPhone", masterPassword: Self.familyPassword) == nil,
              case .savingKit(let progress) = backend.step else { return nil }
        backend.markKitSaved(.other)
        backend.confirmKit(secretKey: progress.kit.secretKey, recoveryCode: progress.kit.recoveryCode)
        _ = await backend.finish()
        guard let vault = (runtime.currentState as? AppStateUnlocked)?.vault else { return nil }
        return (runtime, vault)
    }

    private func adminGateway() -> KotlinAdminGateway? { KotlinAdminGateway.make(from: fatherRuntime?.currentState) }

    /// 父(管理者)の端末を作り、メンバーの招待を出す。この端末(主)は、その招待で導入する。
    func createFather() async {
        guard father == nil else { return }
        familyStatus = "working"
        guard let (runtime, vault) = await enroll(invite: server.issueInvite(role: "admin"), name: "父", label: "father") else { familyStatus = "error:father"; return }
        fatherRuntime = runtime
        father = vault
        _ = try? await vault.syncNow()
        guard let invite = try? await adminGateway()?.inviteMember().get() else { familyStatus = "error:invite"; return }
        familyInvite = invite.qr
        familyStatus = "father"
    }

    /// 父が、承認待ちのメンバーを全員承認する(指紋の読み合わせは省く)。`main` は主の端末(承認を受け取るために同期する)。
    func fatherApprovesPending(main: UnlockedVault?) async {
        familyStatus = "working"
        guard let admin = adminGateway(), let pending = try? await admin.pendingMembers().get(), !pending.isEmpty else { familyStatus = "error:pending"; return }
        for p in pending {
            if case .failure(let f) = await admin.approve(memberId: p.id, confirmedFingerprint: p.fingerprintText) { familyStatus = "error:approve \(f)"; return }
        }
        _ = try? await father?.syncNow()
        _ = try? await main?.syncNow()
        familyStatus = "approved"
    }

    /// 別の新しい端末が、メンバー [memberId](主の端末の本人)の復旧を始め、父が承認する(48 時間の待機が始まる)。
    func startRecovery(ofMember memberId: String?) async {
        familyStatus = "working"
        guard let father, let memberId, let qr = father.connectQrForMember(memberId: memberId) else { familyStatus = "error:connectQr"; return }
        guard let runtime = try? peerFactory("recovering").launch(),
              let setup = (runtime.currentState as? AppStateNotEnrolled)?.setup else { familyStatus = "error:newDevice"; return }
        let backend = LiveRecoveryNewDeviceBackend(setup: setup)
        guard case .success(let ticket) = backend.begin(connectQr: qr) else { familyStatus = "error:begin"; return }
        if let f = await KotlinRecoverySetupGateway(vault: father).approve(recoveryQr: ticket.recoveryQr) { familyStatus = "error:approve \(f)"; return }
        otherRuntime = runtime
        otherNewDevice = backend
        familyStatus = "requested"
    }

    /// 模擬サーバーの時計を 48 時間進め、別の新しい端末で完了を試す(止めてあれば完了できない)。
    func finishOtherAfter48Hours() async {
        guard let backend = otherNewDevice else { familyStatus = "error:noNewDevice"; return }
        familyStatus = "working"
        server.advanceClock(seconds: 172_801)
        switch await backend.finish(newPassword: "taken over password 1", deviceName: "別の端末") {
        case .success: familyStatus = "finish=ok"
        case .failure(let f): familyStatus = "finish=\(f)"
        }
    }

    /// 父(管理者)と子(メンバー)の家を作り、子が父を承認者に選ぶ。子の新しい端末に読ませる承認者の QR を出す。
    func stageFamily() async {
        await createFather()
        guard let father, !familyInvite.isEmpty else { return }
        familyStatus = "working"
        guard let (_, vault) = await enroll(invite: familyInvite, name: "子", label: "child") else { familyStatus = "error:child"; return }
        child = vault
        await fatherApprovesPending(main: vault)
        guard familyStatus == "approved" else { return }
        familyStatus = "working"
        if case .failure(let f) = await KotlinRecoverySetupGateway(vault: vault).setApprover(memberId: father.memberId, secretKey: "", masterPassword: Self.familyPassword) {
            familyStatus = "error:configure \(f)"; return
        }
        guard let qr = father.connectQrForMember(memberId: vault.memberId) else { familyStatus = "error:connectQr"; return }
        familyConnectQr = qr
        familyStatus = "staged"
    }

    /// 父が、主の端末(未導入)が始めた復旧を承認する。
    func fatherApprovesRecovery(startedBy runtime: AppRuntime?) async {
        familyStatus = "working"
        guard let father, let qr = (runtime?.currentState as? AppStateNotEnrolled)?.setup.pendingFamilyRecovery()?.recoveryQr else { familyStatus = "error:noPending"; return }
        if let f = await KotlinRecoverySetupGateway(vault: father).approve(recoveryQr: qr) { familyStatus = "error:approve \(f)"; return }
        familyStatus = "approvedPending"
    }

    /// 復旧の QR(承認の画面の貼り付け欄に入れる)。
    @Published private(set) var familyRecoveryQr = ""

    /// 主の端末(管理者。解錠中)を承認者に選んだメンバー「子」を作り、子の新しい端末が復旧を始める。復旧の QR を出す。
    func stageMemberNeedingHelp(main runtime: AppRuntime?) async {
        familyStatus = "working"
        guard let main = (runtime?.currentState as? AppStateUnlocked)?.vault, let admin = KotlinAdminGateway.make(from: runtime?.currentState) else { familyStatus = "error:main"; return }
        _ = try? await main.syncNow()
        guard let invite = try? await admin.inviteMember().get(),
              let (_, child) = await enroll(invite: invite.qr, name: "子", label: "helped") else { familyStatus = "error:child"; return }
        guard let pending = try? await admin.pendingMembers().get(), let one = pending.first,
              case .success = await admin.approve(memberId: one.id, confirmedFingerprint: one.fingerprintText) else { familyStatus = "error:approve"; return }
        _ = try? await main.syncNow()
        _ = try? await child.syncNow()
        if case .failure(let f) = await KotlinRecoverySetupGateway(vault: child).setApprover(memberId: main.memberId, secretKey: "", masterPassword: Self.familyPassword) {
            familyStatus = "error:configure \(f)"; return
        }
        guard let qr = main.connectQrForMember(memberId: child.memberId),
              let newRuntime = try? peerFactory("helped-new").launch(),
              let setup = (newRuntime.currentState as? AppStateNotEnrolled)?.setup else { familyStatus = "error:newDevice"; return }
        let backend = LiveRecoveryNewDeviceBackend(setup: setup)
        guard case .success(let ticket) = backend.begin(connectQr: qr) else { familyStatus = "error:begin"; return }
        otherRuntime = newRuntime
        otherNewDevice = backend
        familyRecoveryQr = ticket.recoveryQr
        familyStatus = "needsHelp"
    }

    // MARK: 編集の衝突(FR-024。父と主の端末が、共有の保管庫の同じアイテムを編集する)
    // Loopback には「キットで 2 台目を登録する」口(`/v1/auth/enroll-device`)が無いので、同じ人の 2 台ではなく、共有の保管庫の 2 人で起こす。

    private var conflictItem: (vaultId: String, itemId: String)?

    /// 父が共有の保管庫「家族」を作り、主の端末の本人を編集できるメンバーに足し、ログイン「衝突の銀行」を入れる。
    /// 先に `createFather` → 主の端末の導入 → `fatherApprovesPending` を済ませておく。
    func stageSharedLogin(main: UnlockedVault?) async {
        familyStatus = "working"
        guard let father, let main else { familyStatus = "error:noFather"; return }
        let gateway = KotlinVaultsGateway(vault: father)
        do {
            let shared = try await gateway.createSharedVault(name: "家族", color: nil, icon: nil)
            try await gateway.addMember(vaultId: shared, memberId: main.memberId, canEdit: true)
            let form = ItemForm.companion.login(name: "衝突の銀行", username: "hanako", password: "original-pw", url: "https://bank.example", notes: "")
            if let err = father.createItem(form: form) as? AppResultErr { familyStatus = "error:create \(err.error)"; return }
            guard let created = father.listItems().first else { familyStatus = "error:noItem"; return }
            let moved = try gateway.moveItem(vaultId: created.vaultId, itemId: created.itemId, toVaultId: shared)
            conflictItem = (shared, moved)
        } catch { familyStatus = "error:share \(error)"; return }
        _ = try? await father.syncNow()
        _ = try? await main.syncNow()
        _ = try? await main.syncNow()
        familyStatus = "sharedReady"
    }

    /// 模擬サーバーをオンラインに戻し、主の端末が同期する前に、父が同じアイテムを編集して送る。そのあと主の端末に接続の復帰を知らせる
    /// (主の端末の未送信の編集は、古い版が土台なので衝突する)。
    func fatherEditsBeforeMainSyncs() async {
        familyStatus = "working"
        guard let father, let item = conflictItem else { familyStatus = "error:noItem"; return }
        server.online = true
        let form = ItemForm.companion.login(name: "衝突の銀行", username: "hanako", password: "from-the-other-device", url: "https://bank.example", notes: "")
        if let err = father.updateItem(vaultId: item.vaultId, itemId: item.itemId, form: form) as? AppResultErr { familyStatus = "error:update \(err.error)"; return }
        _ = try? await father.syncNow()
        onOnline?()
        refresh()
        familyStatus = "fatherEdited"
    }

    func advance48Hours() {
        server.advanceClock(seconds: 172_801)
        familyStatus = "advanced"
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

    private var mainVault: UnlockedVault? { (container.app?.runtime?.currentState as? AppStateUnlocked)?.vault }
    /// ロック中の主の端末の本人(ロックの前に控えたもの)。
    private var lockedMemberId: String? { harness.lastMainMemberId }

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
                Section("家族リカバリー(相手の端末の代わり)") {
                    Text("family=\(harness.familyStatus)").accessibilityIdentifier("debug.loopback.family.status")
                    Button("父(管理者)を作り、招待を出す") { Task { await harness.createFather() } }
                        .accessibilityIdentifier("debug.loopback.family.father")
                    Text(harness.familyInvite.isEmpty ? "(未発行)" : harness.familyInvite)
                        .font(.caption.monospaced()).lineLimit(2)
                        .accessibilityIdentifier("debug.loopback.family.invite")
                    Button("父が、承認待ちのメンバーを承認する") {
                        Task { await harness.fatherApprovesPending(main: mainVault); container.refreshRecoveryWatch() }
                    }
                    .accessibilityIdentifier("debug.loopback.family.approveMember")
                    Button("別の端末がこの人の復旧を始め、父が承認する") {
                        Task { await harness.startRecovery(ofMember: mainVault?.memberId ?? lockedMemberId); container.refreshRecoveryWatch() }
                    }
                    .accessibilityIdentifier("debug.loopback.family.recoverMain")
                    Button("48 時間進めて、別の端末で完了を試す") {
                        Task { await harness.finishOtherAfter48Hours(); container.refreshRecoveryWatch() }
                    }
                    .accessibilityIdentifier("debug.loopback.family.finishOther")
                    Button("父と子の家を作り、子が父を承認者にする") { Task { await harness.stageFamily() } }
                        .accessibilityIdentifier("debug.loopback.family.stage")
                    Text(harness.familyConnectQr.isEmpty ? "(承認者の QR なし)" : harness.familyConnectQr)
                        .font(.caption.monospaced()).lineLimit(2)
                        .accessibilityIdentifier("debug.loopback.family.connectQr")
                    Button("父が、この端末の始めた復旧を承認する") { Task { await harness.fatherApprovesRecovery(startedBy: container.app?.runtime) } }
                        .accessibilityIdentifier("debug.loopback.family.approvePending")
                    Button("時計を 48 時間進める") { harness.advance48Hours() }
                        .accessibilityIdentifier("debug.loopback.family.advance")
                    Button("父が共有の保管庫にログインを 1 件入れる(主は編集できるメンバー)") { Task { await harness.stageSharedLogin(main: mainVault) } }
                        .accessibilityIdentifier("debug.loopback.family.sharedLogin")
                    Button("オンラインに戻し、父が先に同じアイテムを編集する") { Task { await harness.fatherEditsBeforeMainSyncs() } }
                        .accessibilityIdentifier("debug.loopback.family.fatherEdit")
                    Button("この人を承認者にした「子」が復旧を始める") { Task { await harness.stageMemberNeedingHelp(main: container.app?.runtime) } }
                        .accessibilityIdentifier("debug.loopback.family.needsHelp")
                    Text(harness.familyRecoveryQr.isEmpty ? "(復旧の QR なし)" : harness.familyRecoveryQr)
                        .font(.caption.monospaced()).lineLimit(2)
                        .accessibilityIdentifier("debug.loopback.family.recoveryQr")
                }
            }
            .navigationTitle("Loopback(DEBUG)")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("閉じる") { dismiss() }.accessibilityIdentifier("debug.loopback.close")
                }
            }
            .onAppear {
                harness.refresh()
                if let id = mainVault?.memberId { harness.lastMainMemberId = id }
            }
        }
    }
}
#endif
