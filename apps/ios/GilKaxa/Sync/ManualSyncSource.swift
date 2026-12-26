import Foundation

/// 手で状態を動かせる `SyncStatusSource`。ViewModel のテストと、DEBUG の画面確認(`-gkxDemoItems 1`)に使う。
@MainActor
final class ManualSyncSource: SyncStatusSource {
    private final class Token: SyncWatchToken {
        var onCancel: (() -> Void)?
        func cancel() { onCancel?(); onCancel = nil }
    }

    private(set) var current: SyncState
    private var observers: [ObjectIdentifier: @MainActor (SyncState) -> Void] = [:]
    private(set) var syncNowCount = 0
    /// `syncNow()` が終わったときの状態(nil なら変えない)。
    var stateAfterSync: SyncState?

    init(_ state: SyncState = .idle(lastSyncedAt: Date())) { current = state }

    func emit(_ s: SyncState) {
        current = s
        for o in observers.values { o(s) }
    }

    func watch(_ onChange: @escaping @MainActor (SyncState) -> Void) -> SyncWatchToken {
        let t = Token()
        let key = ObjectIdentifier(t)
        observers[key] = onChange
        t.onCancel = { [weak self] in self?.observers[key] = nil }
        onChange(current)
        return t
    }

    func syncNow() async {
        syncNowCount += 1
        emit(.syncing)
        if let s = stateAfterSync { emit(s) } else { emit(.idle(lastSyncedAt: Date())) }
    }

    var observerCount: Int { observers.count }
}
