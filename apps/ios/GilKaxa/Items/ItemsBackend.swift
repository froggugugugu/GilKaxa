import Foundation
import GkxApp

extension AppContainer {
    /// 解錠中の部品の束(解錠中でなければ nil)。
    var unlockedVault: UnlockedVault? {
        (app?.runtime?.currentState as? AppStateUnlocked)?.vault
    }
}

/// 画面が使う口の選び方。解錠中は Kotlin の実体、そうでなければ空の口。
/// DEBUG の起動引数 `-gkxDemoItems 1` では、サンプル入りのメモリ上の口に切り替える(解錠なしで画面を確認する。T55 用)。
/// `-gkxDemoSync idle|offline|serverUpdate|awaitingApproval|rejected` で同期状態の初期値を選べる。
@MainActor
enum ItemsBackend {
    /// コピーの口(T52 の `ClipboardGuard` を通す。秘密は自動で消える)。
    static var copier: SecretCopying = GuardedClipboardCopier()

    static func gateway(for container: AppContainer) -> ItemsGateway {
        #if DEBUG
        if demoEnabled { return demo.gateway }
        #endif
        if let vault = container.unlockedVault { return KotlinItemsGateway(vault: vault) }
        return UnavailableItemsGateway()
    }

    static func syncSource(for container: AppContainer) -> SyncStatusSource? {
        #if DEBUG
        if demoEnabled { return demo.sync }
        #endif
        if let vault = container.unlockedVault { return KotlinSyncStatusSource(vault: vault) }
        return nil
    }

    static func syncModel(for container: AppContainer) -> SyncStatusViewModel {
        SyncStatusViewModel(source: syncSource(for: container) ?? ManualSyncSource(.neverSynced), gateway: gateway(for: container)) { [weak container] in
            guard let container, let vault = container.unlockedVault, !vault.isLocked else { return false }
            return vault.connectionHint(deviceOnline: container.isDeviceOnline) == .openTailscale
        }
    }

    #if DEBUG
    static var demoEnabled: Bool { UserDefaults.standard.bool(forKey: "gkxDemoItems") }

    private static let demo = DemoBackend()

    @MainActor
    private final class DemoBackend {
        let gateway = InMemoryItemsGateway(memberId: "me")
        let sync: ManualSyncSource

        init() {
            let day: TimeInterval = 86_400
            gateway.seed(.login(name: "Example", username: "taro", password: "demo-password", url: "https://example.com"), author: "me", updatedAt: Date().addingTimeInterval(-day))
            gateway.seed(.secureNote(name: "Wi-Fi", body: "ルーターの裏のパスワード"), author: "other-member", updatedAt: Date().addingTimeInterval(-3 * day))
            let mode = UserDefaults.standard.string(forKey: "gkxDemoSync") ?? "idle"
            switch mode {
            case "offline": sync = ManualSyncSource(.offline(reason: "network"))
            case "serverUpdate": sync = ManualSyncSource(.updateRequired(serverIsTooOld: true, serverProto: 1, minProto: 1))
            case "awaitingApproval": sync = ManualSyncSource(.awaitingApproval)
            case "rejected":
                gateway.rejected = [RejectedChangeModel(id: 1, kind: .put, itemId: "item-1", reason: "viewer_cannot_write", attempts: 1, createdAt: Date())]
                sync = ManualSyncSource(.incomplete(lastSyncedAt: Date(), rejected: 1, deferred: 0))
            default: sync = ManualSyncSource(.idle(lastSyncedAt: Date()))
            }
        }
    }
    #endif
}
