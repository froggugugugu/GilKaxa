import Foundation
import GkxApp

/// 購読の取り消し口。
@MainActor
protocol SyncWatchToken: AnyObject {
    func cancel()
}

/// 同期状態の入口。Kotlin の `UnlockedVault`(`KotlinSyncStatusSource`)と、テスト用の差し替えを同じ形で扱う。
@MainActor
protocol SyncStatusSource: AnyObject {
    var current: SyncState { get }
    /// 変化を受け取る(最初に現在の値が 1 回届く。メインスレッドで呼ばれる)。
    func watch(_ onChange: @escaping @MainActor (SyncState) -> Void) -> SyncWatchToken
    /// 1 回同期する(例外は投げない。結果は `watch` の状態に反映される)。
    func syncNow() async
}

@MainActor
final class KotlinSyncStatusSource: SyncStatusSource {
    private let vault: UnlockedVault

    init(vault: UnlockedVault) { self.vault = vault }

    var current: SyncState { SyncStatusParser.parse(String(describing: vault.currentSyncStatus)) }

    private final class Token: SyncWatchToken {
        let watch: Watch
        init(_ w: Watch) { watch = w }
        func cancel() { watch.cancel() }
    }

    func watch(_ onChange: @escaping @MainActor (SyncState) -> Void) -> SyncWatchToken {
        Token(vault.watchSyncStatus { status in
            let state = SyncStatusParser.parse(String(describing: status))
            // Kotlin 側はメインスレッドで呼ぶ(`Watch` の契約)。
            MainActor.assumeIsolated { onChange(state) }
        })
    }

    func syncNow() async {
        // 例外は SyncStatus に写る。キャンセルだけが NSError になるので無視する。
        _ = try? await vault.syncNow()
    }
}

/// 常時表示のバーと詳細画面の ViewModel。
@MainActor
final class SyncStatusViewModel: ObservableObject {
    @Published private(set) var state: SyncState
    @Published private(set) var rejected: [RejectedChangeModel] = []
    @Published private(set) var restoreMarked: [RestoreMarkedModel] = []
    @Published private(set) var isSyncing = false
    /// 画面に出す操作の失敗。
    @Published var actionError: String?

    private let source: SyncStatusSource
    private let gateway: ItemsGateway
    private var token: SyncWatchToken?

    init(source: SyncStatusSource, gateway: ItemsGateway) {
        self.source = source
        self.gateway = gateway
        self.state = source.current
    }

    var presentation: SyncPresentation { SyncPresentation.make(state) }

    /// 購読を始める(画面が出たとき)。
    func start() {
        guard token == nil else { return }
        token = source.watch { [weak self] s in
            guard let self else { return }
            self.state = s
            self.isSyncing = (s == .syncing)
            self.reloadLists()
        }
    }

    func stop() {
        token?.cancel()
        token = nil
    }

    func reloadLists() {
        rejected = gateway.rejectedChanges()
        restoreMarked = gateway.restoreMarkedItems()
    }

    func syncNow() async {
        guard !isSyncing else { return }
        isSyncing = true
        await source.syncNow()
        isSyncing = false
        reloadLists()
    }

    func retry(_ change: RejectedChangeModel) {
        if !gateway.retryRejected(id: change.id) { actionError = "この変更はすでに処理されています" }
        reloadLists()
    }

    /// 破棄は元に戻せないので、画面で確認してから呼ぶ。
    func discard(_ change: RejectedChangeModel) {
        if !gateway.discardRejected(id: change.id) { actionError = "この変更はすでに処理されています" }
        reloadLists()
    }
}
