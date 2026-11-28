import Combine
import Foundation
import GkxApp

/// 依存の組み立て(ARCH §11.2)。順序は `BootStage.allCases` のとおり固定:
/// `Platform`(DeviceKeyStore / OsCrypto / HttpEngine)→ `Crypto`(libsodium 初期化)→ `Storage`(LocalDb)
/// → `Sync`(PinnedTls・ApiClient・SyncEngine)→ `App`(ユースケース)。
///
/// 画面(Onboarding / Unlock / Items / Sync / Admin)は `@EnvironmentObject var container: AppContainer` から受け取る。
/// 各段の実体は、`shared/app` が組み立て用の入口(Kotlin 側のファクトリ)を公開した時点で `StageFactory` の
/// `live` を差し替えて入れる。画面側のコードは変えなくてよい。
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

    static let live = StageFactory(
        platform: { PlatformStage() },
        crypto: { _ in CryptoStage() },
        storage: { _, _ in StorageStage() },
        sync: { _, _ in SyncStage() },
        app: { _, _ in AppStage() }
    )
}

/// 起動の結果。失敗した段を画面に出せるよう、例外を握りつぶさずに保持する。
enum BootState {
    case ready
    case failed(stage: BootStage, message: String)
}

@MainActor
final class AppContainer: ObservableObject {
    let router: AppRouter
    /// 実際に完了した段の順序(テストと診断用)。
    private(set) var bootLog: [BootStage] = []
    private(set) var bootState: BootState = .ready

    private(set) var platform: PlatformStage?
    private(set) var crypto: CryptoStage?
    private(set) var storage: StorageStage?
    private(set) var sync: SyncStage?
    private(set) var app: AppStage?

    init(factory: StageFactory = .live, router: AppRouter? = nil) {
        self.router = router ?? AppRouter()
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
    }
}

// MARK: - 各段(M1 の骨格。実体は shared/app の組み立て入口に合わせて埋める)

/// L0: 端末鍵・OS 暗号・HTTP エンジン。
struct PlatformStage {}
/// L1: libsodium の初期化(shared/crypto の cinterop。静的リンク済み)。
struct CryptoStage {}
/// L3: ローカル DB(`shared/storage` の LocalDb)。
struct StorageStage {}
/// L3: PinnedTls・ApiClient・SyncEngine。AutoFill 拡張では起動しない(閲覧のみ)。
struct SyncStage {}

/// L4: ユースケースの入口。`shared/app` の型を Swift から呼ぶ。
struct AppStage {
    /// 招待 QR の文字列を厳格に解析する(`gkx.app.onboarding.InviteQrParser`)。不正なら理由を返す。
    func inviteQrError(for text: String) -> InviteQrError? {
        (InviteQrParser.shared.parse(text: text) as? InviteQrResultInvalid)?.reason
    }
}
