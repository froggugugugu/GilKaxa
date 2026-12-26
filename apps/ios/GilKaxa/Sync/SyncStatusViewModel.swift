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

extension SyncState {
    /// Kotlin の平坦な形(`SyncStatusInfo`)から。知らない種類・欠けた値は `.failed` にする(誤って「同期済み」と出さない)。
    init(kotlin i: SyncStatusInfo) {
        let last = i.lastSyncedAtMillis.map { Date(timeIntervalSince1970: TimeInterval($0.int64Value) / 1000) }
        switch i.kind {
        case .neverSynced: self = .neverSynced
        case .syncing: self = .syncing
        case .idle: self = last.map { .idle(lastSyncedAt: $0) } ?? .failed(message: "missing_last_synced")
        case .incomplete:
            self = last.map { .incomplete(lastSyncedAt: $0, rejected: Int(i.rejected), deferred: Int(i.deferred)) } ?? .failed(message: "missing_last_synced")
        case .awaitingApproval: self = .awaitingApproval
        case .memberDisabled: self = .memberDisabled
        case .offline: self = .offline(reason: i.detail ?? "")
        case .updateRequired:
            self = .updateRequired(serverIsTooOld: i.updateTarget == .server, serverProto: Int(i.serverProto), minProto: Int(i.minProto))
        case .tlsPinMismatch: self = .tlsPinMismatch
        case .authFailed: self = .authFailed(code: i.detail ?? "")
        case .deviceRevoked: self = .deviceRevoked
        case .rollbackSuspected:
            // 理由の既定は HEAD_SEQ_REGRESS(Kotlin 側の既定値と同じ)
            self = .rollbackSuspected(kind: i.rollbackReason.flatMap(RollbackKind.init(rawValue:)) ?? .headSeqRegress, reason: i.detail ?? "")
        case .restorePending: self = .restorePending
        case .failed: self = .failed(message: i.detail ?? "")
        default: self = .failed(message: "unknown_status")
        }
    }
}

@MainActor
final class KotlinSyncStatusSource: SyncStatusSource {
    private let vault: UnlockedVault

    init(vault: UnlockedVault) { self.vault = vault }

    var current: SyncState { SyncState(kotlin: vault.currentSyncStatus) }

    private final class Token: SyncWatchToken {
        let watch: Watch
        init(_ w: Watch) { watch = w }
        func cancel() { watch.cancel() }
    }

    func watch(_ onChange: @escaping @MainActor (SyncState) -> Void) -> SyncWatchToken {
        Token(vault.watchSyncStatus { status in
            let state = SyncState(kotlin: status)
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

    /// 「Tailscale を開く」を出すか。判定は Kotlin(`UnlockedVault.connectionHint`)。状態が変わるたびに聞き直す。
    @Published private(set) var showsTailscaleHint = false

    private let source: SyncStatusSource
    private let gateway: ItemsGateway
    private let tailscaleHint: () -> Bool
    private var token: SyncWatchToken?

    init(source: SyncStatusSource, gateway: ItemsGateway, tailscaleHint: @escaping () -> Bool = { false }) {
        self.source = source
        self.gateway = gateway
        self.tailscaleHint = tailscaleHint
        self.state = source.current
        self.showsTailscaleHint = tailscaleHint()
    }

    var presentation: SyncPresentation { SyncPresentation.make(state) }

    /// 購読を始める(画面が出たとき)。
    func start() {
        guard token == nil else { return }
        token = source.watch { [weak self] s in
            guard let self else { return }
            self.state = s
            self.isSyncing = (s == .syncing)
            self.showsTailscaleHint = self.tailscaleHint()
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
