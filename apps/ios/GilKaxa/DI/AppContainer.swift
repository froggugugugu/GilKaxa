import Combine
import Foundation
import GkxApp
import SwiftUI

/// 依存の組み立て(ARCH §11.2)。順序は `BootStage.allCases` のとおり固定:
/// `Platform`(DeviceKeyStore / OsCrypto / HttpEngine)→ `Crypto`(libsodium 初期化)→ `Storage`(LocalDb)
/// → `Sync`(PinnedTls・ApiClient・SyncEngine)→ `App`(ユースケース)。
///
/// 画面(Onboarding / Unlock / Items / Sync / Admin)は `@EnvironmentObject var container: AppContainer` から受け取る。
/// 各段の実体は Kotlin 側の入口 `AppFactory`(`gkx.app.wiring`)を段ごとに呼ぶ(T50)。
/// 起動後の状態は `container.app?.runtime` の `currentState`(`AppStateNotEnrolled` / `AppStateLocked` / `AppStateUnlocked` など)。
/// 変化は `runtime.watchState { ... }` で受け取る(メインスレッドで呼ばれる。返る `Watch` を `cancel()` して止める)。
/// 注意: apps/** から暗号(`gkx.crypto` / sodium)を直接 import しない。暗号は `shared/app` の中でだけ使う(ARCH §3)。
enum BootStage: String, CaseIterable {
    case platform, crypto, storage, sync, app
}

/// 各段を作る関数の束。テストでは差し替えて、順序や失敗時の挙動を確かめる。
struct StageFactory {
    var platform: () throws -> PlatformStage
    var crypto: (PlatformStage) throws -> CryptoStage
    var storage: (PlatformStage, CryptoStage) throws -> StorageStage
    var sync: (PlatformStage, StorageStage) throws -> SyncStage
    var app: (StorageStage, SyncStage) throws -> AppStage

    static var live: StageFactory {
        #if DEBUG
        // XCUITest の起動引数(`-gkxLoopback 1` / `-gkxFreshData 1`)。Release には口ごと無い(DebugLaunch.swift は全体が DEBUG)
        // 組み立ては AppContainer の init(メインスレッド)からだけ呼ばれる
        if let debug = MainActor.assumeIsolated({ DebugLaunch.stageFactory() }) { return debug }
        #endif
        return make(dataDirectory: AppContainer.defaultDataDirectory())
    }

    /// 本番の組み立て。[dataDirectory] に端末の DB(`gilkaxa.db`)と接続情報(`account.json`)を置く。
    static func make(dataDirectory: String) -> StageFactory {
        make(dataDirectory: dataDirectory) { dir in
            AppFactory(dataDirectory: dir, deviceKeys: KeychainDeviceKeyVault(), biometrics: FaceIDBiometricUnlock.shared)
        }
    }

    /// 段の順序は同じで、`AppFactory` の作り方だけを差し替える(DEBUG の Loopback の組み立てが使う)。
    static func make(dataDirectory: String, newFactory: @escaping (String) -> AppFactory) -> StageFactory {
        StageFactory(
            platform: {
                let factory = newFactory(dataDirectory)
                // 設定(`gkx.autoLockSeconds`)を解錠中の無操作の自動ロックに渡す(前面に戻るたびにも渡し直す)
                factory.autoLockAfterMillis = SecuritySettings().sessionAutoLockMillis
                return PlatformStage(factory: factory)
            },
            crypto: { p in
                try p.factory?.prepareCrypto()
                return CryptoStage()
            },
            storage: { p, _ in
                try p.factory?.openStorage()
                return StorageStage(factory: p.factory)
            },
            sync: { _, _ in SyncStage() },
            app: { st, _ in AppStage(runtime: try st.factory?.launch()) }
        )
    }
}

/// 起動の結果。失敗した段を画面に出せるよう、例外を握りつぶさずに保持する。
enum BootState {
    case ready
    case failed(stage: BootStage, message: String)
}

@MainActor
final class AppContainer: ObservableObject, SessionLocker {
    let router: AppRouter
    /// 実際に完了した段の順序(テストと診断用)。
    private(set) var bootLog: [BootStage] = []
    private(set) var bootState: BootState = .ready

    private(set) var platform: PlatformStage?
    private(set) var crypto: CryptoStage?
    private(set) var storage: StorageStage?
    private(set) var sync: SyncStage?
    private(set) var app: AppStage?
    /// バックグラウンドから設定時間が過ぎたらロックする(T52)。
    private(set) lazy var autoLock = AutoLockController(locker: self)
    private var stateWatch: Watch?
    /// OS の候補ストアへの登録(自動入力の候補。T110)。解錠中は同期の状態が変わるたびにそろえる。
    private let identities: CredentialIdentitySync
    private var identityWatch: Watch?
    /// 接続の復帰を Kotlin の自動同期に知らせる(`AppRuntime.onNetworkAvailable`)。
    private var network: NetworkMonitor?
    /// 家族リカバリーの見張り(FR-023)。起動時・前面への復帰・状態の変化で読む。ロック中・端末の無効化の後も読み続ける。
    private(set) lazy var recoveryWatch = RecoveryWatchModel(gateway: { [weak self] in self?.recoveryWatchGateway() })

    private func recoveryWatchGateway() -> RecoveryWatchGateway? {
        #if DEBUG
        if ItemsBackend.demoEnabled { return RecoveryBackend.demoWatch }
        #endif
        guard let runtime = app?.runtime, !(runtime.currentState is AppStateNotEnrolled) else { return nil }
        return KotlinRecoveryWatchGateway(runtime: runtime)
    }

    /// 端末に使える経路があるか(同期の「Tailscale を開く」の案内の判定に渡す)。
    var isDeviceOnline: Bool { network?.isOnline ?? true }

    /// 導入の後半の案内(承認者の選択 → 自動入力の有効化。FR-031)。次の段は Kotlin が決める。
    private(set) lazy var setupGuide = SetupGuideCoordinator(enabled: Self.setupGuideEnabled) { [weak self] in self?.setupGuideGateway() }
    private var wasNotEnrolled = false

    private static var setupGuideEnabled: Bool {
        #if DEBUG
        return !DebugLaunch.skipSetupGuide
        #else
        return true
        #endif
    }

    private func setupGuideGateway() -> SetupGuideGateway? {
        guard let vault = unlockedVault else { return nil }
        return KotlinSetupGuideGateway(vault: vault) { [identities] in await identities.isEnabled() }
    }

    /// 導入を終えた直後(未導入 → 解錠中)は案内を出す。それ以外の解錠では読み直すだけ(一覧の入口用)。解錠中でなくなったら消す。
    private func updateSetupGuide(for state: AppState) {
        switch state {
        case is AppStateNotEnrolled:
            wasNotEnrolled = true
            setupGuide.clear()
        case is AppStateUnlocked:
            let justEnrolled = wasNotEnrolled
            wasNotEnrolled = false
            Task { if justEnrolled { await setupGuide.startAfterOnboarding() } else { await setupGuide.refresh() } }
        default:
            setupGuide.clear()
        }
    }

    /// 家族リカバリーの状態を読み直す(失敗しても画面は止めない)。
    func refreshRecoveryWatch() {
        Task { await recoveryWatch.refresh() }
    }

    /// 家族リカバリーで復旧した直後: 新しいキットの保存の画面を出す(保存を確認するまで覆う)。
    func showRecoveredKit(_ kit: KitSaveDriver) {
        recoveryWatch.recoveredKit = RecoveredKitBackend(driver: kit) { [weak self] in self?.recoveryWatch.recoveredKit = nil }
    }

    init(factory: StageFactory = .live, router: AppRouter? = nil, identities: CredentialIdentitySync? = nil) {
        self.router = router ?? AppRouter()
        self.identities = identities ?? CredentialIdentitySync()
        do {
            let p = try factory.platform();             bootLog.append(.platform); platform = p
            let c = try factory.crypto(p);              bootLog.append(.crypto);   crypto = c
            let st = try factory.storage(p, c);         bootLog.append(.storage);  storage = st
            let sy = try factory.sync(p, st);           bootLog.append(.sync);     sync = sy
            let ap = try factory.app(st, sy);           bootLog.append(.app);      app = ap
        } catch {
            let failed = BootStage.allCases[bootLog.count]
            bootState = .failed(stage: failed, message: String(describing: error))
        }
        startRouting()
        startNetworkMonitor()
    }

    /// 接続が戻ったら Kotlin 側に知らせる(解錠中なら自動で同期する。判断は Kotlin の `AutoSync`)。
    private func startNetworkMonitor() {
        guard app?.runtime != nil else { return }
        let monitor = NetworkMonitor { [weak self] in self?.networkDidBecomeAvailable() }
        monitor.start()
        network = monitor
        #if DEBUG
        // Loopback の「オンラインに戻す」は経路の変化を伴わないので、ここへ直接知らせる(DebugLaunch.swift)
        DebugLaunch.loopback?.onOnline = { [weak self] in self?.networkDidBecomeAvailable() }
        #endif
    }

    func networkDidBecomeAvailable() {
        app?.runtime?.onNetworkAvailable()
    }

    /// 共有の状態(`AppRuntime.watchState`)を画面の状態(`AppRouter.phase`)に写す。最初に現在の値が届く。
    /// コールバックはメインスレッドで呼ばれる(shared/app の `callbackDispatcher`)。
    private func startRouting() {
        guard let runtime = app?.runtime else { return }
        router.apply(runtime.currentState) // 最初の描画から正しい画面にする
        stateWatch = runtime.watchState { [weak self] state in
            MainActor.assumeIsolated {
                self?.router.apply(state)
                self?.syncCredentialIdentities(for: state)
                self?.updateSetupGuide(for: state)
                self?.refreshRecoveryWatch()
            }
        }
    }

    /// OS の候補ストアを保管庫の中身にそろえる。
    /// 解錠中: 同期の状態が変わるたび(編集・同期・取り込みの後)にそろえる。ロック中: そのまま残す(選ぶと拡張が生体を求める)。
    /// 未導入・端末鍵が無い: 全部消す。端末が無効化されたとき(解錠中に同期が `deviceRevoked` になったとき)も消す。
    private func syncCredentialIdentities(for state: AppState) {
        identityWatch?.cancel()
        identityWatch = nil
        switch state {
        case let unlocked as AppStateUnlocked:
            let vault = unlocked.vault
            identityWatch = vault.watchSyncStatus { [weak self, weak vault] info in
                MainActor.assumeIsolated {
                    guard let self, let vault, !vault.isLocked else { return }
                    self.recoveryWatch.refreshFamily() // 家族の復旧の知らせ(同期の応答から)
                    if SyncState(kotlin: info) == .deviceRevoked { self.identities.clear() } else { self.identities.update(vault.credentialIdentities, passkeys: vault.passkeyCredentialIdentities) }
                }
            }
        case is AppStateNotEnrolled, is AppStateDeviceKeyMissing:
            identities.clear()
        default:
            break
        }
    }

    /// 解錠中なら鍵をゼロ化してロックする(復号済みのデータは `UnlockedSession` が破棄する)。何度呼んでもよい。
    func lockSession() {
        guard let unlocked = app?.runtime?.currentState as? AppStateUnlocked else { return }
        unlocked.vault.lock()
        router.lock() // 状態の通知を待たず、復号済みの画面を即座に外す
    }

    /// 前面・背面の切り替え。前面に戻るときは、設定時間が過ぎていればロックしてから覆いを外す。
    func sceneDidChange(_ phase: ScenePhase) {
        switch phase {
        case .background: autoLock.didEnterBackground()
        case .active:
            if !autoLock.didBecomeActive() { didComeToForeground() } else { refreshRecoveryWatch() } // ロックしたときも見張りは読む
        default: break
        }
    }

    /// 前面に来た(ロックしなかったとき)。設定を渡し直し、解錠中なら同期する(ロック中・自動ロックの期限切れなら Kotlin 側が何もしない)。
    func didComeToForeground() {
        applyAutoLockSetting()
        app?.runtime?.onForeground()
        refreshRecoveryWatch()
        if unlockedVault != nil { Task { await setupGuide.refresh() } }
    }

    #if os(macOS)
    /// Mac のロックのきっかけ(ADR-022 (d))。画面が出たときに 1 度だけ始める。背面化(`sceneDidChange`)は Mac では使わない。
    private(set) lazy var macLock = MacLockMonitor(locker: self, onForeground: { [weak self] in self?.didComeToForeground() })

    func startMacLockMonitor() { macLock.start() }
    #endif

    /// 設定の自動ロックの時間を Kotlin(解錠中のセッション・次の解錠)に渡す。
    func applyAutoLockSetting(_ settings: SecuritySettings = SecuritySettings()) {
        platform?.factory?.autoLockAfterMillis = settings.sessionAutoLockMillis
    }

    /// M1 のデータの置き場所(本体のサンドボックスの Application Support/GilKaxa)。
    nonisolated static func legacyDataDirectory() -> URL {
        #if DEBUG && os(macOS)
        // Mac の単体テストは利用者の Mac の上で動く。テストのホストでは、実データの置き場ではなく一時ディレクトリを使う
        if DebugLaunch.isHostingTests {
            return URL(fileURLWithPath: NSTemporaryDirectory()).appendingPathComponent("gkx-mactest-\(ProcessInfo.processInfo.processIdentifier)", isDirectory: true)
        }
        #endif
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? URL(fileURLWithPath: NSTemporaryDirectory())
        return base.appendingPathComponent("GilKaxa", isDirectory: true)
    }

    /// 本番のデータの置き場所。自動入力拡張と共有する App Group のコンテナ(ADR-018)。
    /// M1 のデータが本体のサンドボックスに残っていれば、DB を開く前に移す。App Group が使えない・移せないときは、
    /// 旧い場所を使い続ける(データは失わない。拡張からは読めない)。
    nonisolated static func defaultDataDirectory() -> String {
        dataDirectory(legacy: legacyDataDirectory(), shared: SharedContainer.directory())
    }

    nonisolated static func dataDirectory(legacy: URL, shared: URL?, fileManager: FileManager = .default) -> String {
        guard let shared else { return legacy.path }
        if case .failed = DataDirectoryMigration.migrate(from: legacy, to: shared, fileManager: fileManager) { return legacy.path }
        return shared.path
    }
}

// MARK: - 各段(実体は shared/app の入口 `AppFactory`。T50)

/// L0: 端末鍵(iOS は Keychain の仮実装。Secure Enclave は T32)・HTTP エンジン(SPKI 固定)。`AppFactory` の生成。
struct PlatformStage {
    var factory: AppFactory? = nil
}
/// L1: libsodium の初期化(shared/crypto の cinterop。静的リンク済み)。`AppFactory.prepareCrypto()`。
struct CryptoStage {}
/// L3: ローカル DB(`shared/storage` の LocalDb)。`AppFactory.openStorage()`。
struct StorageStage {
    var factory: AppFactory? = nil
}
/// L3: PinnedTls・ApiClient・SyncEngine。解錠のたびに Kotlin 側で組み立てる(解錠中の鍵で送り直しの計画をするため)ので、
/// ここでは何も作らない。解錠後は `UnlockedVault.sync` / `syncNow()` / `watchSyncStatus`。AutoFill 拡張では起動しない(閲覧のみ)。
struct SyncStage {}

/// L4: ユースケースの入口。`shared/app` の型を Swift から呼ぶ。
struct AppStage {
    /// 起動後の状態の持ち主(導入 / 解錠 / 解錠中の部品)。骨格のテスト用に nil も許す。
    var runtime: AppRuntime? = nil

    /// 今の状態(`AppStateNotEnrolled` / `AppStateLocked` / `AppStateUnlocked` / `AppStateDeviceKeyMissing` / `AppStateClosed`)。
    var state: AppState? { runtime?.currentState }

    /// 招待 QR の文字列を厳格に解析する(`gkx.app.onboarding.InviteQrParser`)。不正なら理由を返す。
    func inviteQrError(for text: String) -> InviteQrError? {
        (InviteQrParser.shared.parse(text: text) as? InviteQrResultInvalid)?.reason
    }
}
