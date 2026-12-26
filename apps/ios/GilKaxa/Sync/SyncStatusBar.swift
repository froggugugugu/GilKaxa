import SwiftUI

extension SyncTone {
    var color: Color {
        switch self {
        case .ok: return Theme.Palette.success
        case .info: return Theme.Palette.secondaryText
        case .warning: return Theme.Palette.warning
        case .error: return Theme.Palette.danger
        }
    }
}

/// 同期状態の常時表示バー。MainView の下部に常に出る(FR-007)。タップで詳細(`SyncStatusDetailView`)へ。
struct SyncStatusBar: View {
    @EnvironmentObject private var container: AppContainer

    var body: some View {
        SyncStatusBarContent(model: ItemsBackend.syncModel(for: container))
    }
}

struct SyncStatusBarContent: View {
    @EnvironmentObject private var router: AppRouter
    @StateObject private var model: SyncStatusViewModel

    init(model: SyncStatusViewModel) { _model = StateObject(wrappedValue: model) }

    var body: some View {
        let p = model.presentation
        Button {
            if router.path.last != .syncStatus { router.push(.syncStatus) }
        } label: {
            HStack(spacing: Theme.Spacing.s) {
                Image(systemName: p.symbol).foregroundStyle(p.tone.color)
                Text(p.barText)
                    .font(.caption)
                    .foregroundStyle(Theme.Palette.primaryText)
                    .accessibilityIdentifier("sync.bar.label")
                if model.rejected.count > 0 || !model.restoreMarked.isEmpty {
                    Image(systemName: Theme.Symbol.failure).foregroundStyle(Theme.Palette.warning).imageScale(.small)
                }
                Spacer(minLength: 0)
                Image(systemName: "chevron.right").imageScale(.small).foregroundStyle(Theme.Palette.secondaryText)
            }
            .padding(.horizontal, Theme.Spacing.m)
            .padding(.vertical, Theme.Spacing.s)
            .frame(maxWidth: .infinity)
            .background(.bar)
        }
        .buttonStyle(.plain)
        .accessibilityElement(children: .combine)
        .accessibilityLabel("同期の状態: \(p.barText)" + (model.rejected.count > 0 || !model.restoreMarked.isEmpty ? "。確認が必要な変更があります" : ""))
        .accessibilityHint("タップで詳細を開く")
        .accessibilityIdentifier("sync.bar")
        .onAppear { model.start(); model.reloadLists() }
        .onDisappear { model.stop() }
    }
}

/// バーから開く詳細(状態ごとの説明・「サーバーの更新が必要」(FR-013)・送れなかった変更の再送 / 破棄・復元の印)。
struct SyncStatusDetailView: View {
    @EnvironmentObject private var container: AppContainer

    var body: some View {
        SyncStatusDetailContent(
            model: ItemsBackend.syncModel(for: container), gateway: ItemsBackend.gateway(for: container),
            isAdmin: AdminAccess.isAdmin(container)
        )
            .navigationTitle("同期")
            .navigationBarTitleDisplayMode(.inline)
    }
}

struct SyncStatusDetailContent: View {
    @EnvironmentObject private var router: AppRouter
    @StateObject private var model: SyncStatusViewModel
    private let gateway: ItemsGateway
    /// 管理者なら、復元の確認待ち(`RestorePending`)のときに宣言の画面(管理画面)へのリンクを出す。
    private let isAdmin: Bool
    @State private var discarding: RejectedChangeModel?
    @State private var showRestore = false
    @State private var tailscaleFailed = false

    init(model: SyncStatusViewModel, gateway: ItemsGateway, isAdmin: Bool = false) {
        _model = StateObject(wrappedValue: model)
        self.gateway = gateway
        self.isAdmin = isAdmin
    }

    /// 復元の宣言へのリンクを出すか(復元の確認待ち、かつ管理者)。
    static func showsRestoreDeclarationLink(state: SyncState, isAdmin: Bool) -> Bool { isAdmin && state == .restorePending }

    var body: some View {
        let p = model.presentation
        List {
            Section {
                HStack(alignment: .top, spacing: Theme.Spacing.m) {
                    Image(systemName: p.symbol).font(.title2).foregroundStyle(p.tone.color)
                    VStack(alignment: .leading, spacing: Theme.Spacing.xs) {
                        Text(p.title).font(.headline).accessibilityIdentifier("sync.detail.title")
                        Text(p.message).font(.subheadline).foregroundStyle(Theme.Palette.secondaryText)
                            .accessibilityIdentifier("sync.detail.message")
                    }
                }
                if case .rollbackSuspected(_, let reason) = model.state, !reason.isEmpty {
                    LabeledContent("詳細", value: reason).font(.footnote).accessibilityIdentifier("sync.detail.reason")
                }
                if Self.showsRestoreDeclarationLink(state: model.state, isAdmin: isAdmin) {
                    Button {
                        router.push(.admin)
                    } label: {
                        Label("復元の宣言へ進む", systemImage: Theme.Symbol.verified)
                    }
                    .accessibilityIdentifier("sync.restoreDeclaration")
                }
                if model.showsTailscaleHint {
                    Text("Tailscale の接続が切れているかもしれません。Tailscale を開いて接続をオンにしてから、もう一度同期してください。")
                        .font(.footnote).foregroundStyle(Theme.Palette.secondaryText)
                        .accessibilityIdentifier("sync.tailscale.note")
                    Button {
                        TailscaleApp.open { opened in tailscaleFailed = !opened }
                    } label: {
                        Label("Tailscale を開く", systemImage: "arrow.up.forward.app")
                    }
                    .accessibilityIdentifier("sync.tailscale.open")
                    if tailscaleFailed {
                        Text("Tailscale を開けませんでした。Tailscale のアプリを自分で開いてください。入っていなければ、App Store から入れられます。")
                            .font(.footnote).foregroundStyle(Theme.Palette.warning)
                            .accessibilityIdentifier("sync.tailscale.failed")
                        Button {
                            TailscaleApp.openStore()
                        } label: {
                            Label("App Store で Tailscale を開く", systemImage: "arrow.down.app")
                        }
                        .accessibilityIdentifier("sync.tailscale.store")
                    }
                }
                if p.canSyncNow {
                    Button {
                        Task { await model.syncNow() }
                    } label: {
                        if model.isSyncing { ProgressView() } else { Label("今すぐ同期", systemImage: "arrow.triangle.2.circlepath") }
                    }
                    .disabled(model.isSyncing)
                    .accessibilityLabel("今すぐ同期")
                    .accessibilityIdentifier("sync.syncNow")
                }
            }

            if !model.rejected.isEmpty {
                Section {
                    ForEach(model.rejected) { change in
                        VStack(alignment: .leading, spacing: Theme.Spacing.s) {
                            Text(change.kind == .delete ? "削除の変更" : "追加・編集の変更").font(.subheadline.weight(.semibold))
                            Text(change.reasonText).font(.footnote).foregroundStyle(Theme.Palette.secondaryText)
                            HStack {
                                Button("再送", systemImage: Theme.Symbol.reload) { model.retry(change) }
                                    .accessibilityIdentifier("sync.retry.\(change.id)")
                                Button("破棄", systemImage: "trash", role: .destructive) { discarding = change }
                                    .accessibilityIdentifier("sync.discard.\(change.id)")
                            }
                            .buttonStyle(.bordered)
                            .controlSize(.regular)
                        }
                        .accessibilityIdentifier("sync.rejected.row.\(change.id)")
                    }
                } header: {
                    Text("送信できなかった変更")
                } footer: {
                    Text("再送は次の同期で送り直します。破棄すると、その変更は端末からも消え、元に戻せません。")
                }
            }

            if !model.restoreMarked.isEmpty {
                Section {
                    Button { showRestore = true } label: {
                        Label("復元前の版を確認(\(model.restoreMarked.count) 件)", systemImage: "clock.arrow.circlepath")
                    }
                    .accessibilityIdentifier("sync.restoreMarked")
                } footer: {
                    Text("サーバーの復元のあと、先に書かれた内容と復元前の内容が食い違ったアイテムがあります。どちらを残すか選んでください。")
                }
            }

            Section {
                Label("オフラインでも使えます。変更はこの端末に保存され、つながったときに送られます。", systemImage: "iphone")
                    .font(.footnote).foregroundStyle(Theme.Palette.secondaryText)
                    .accessibilityIdentifier("sync.offlineNote")
            }
        }
        .confirmationDialog("変更を破棄しますか?", isPresented: Binding(get: { discarding != nil }, set: { if !$0 { discarding = nil } }), titleVisibility: .visible, presenting: discarding) { change in
            Button("破棄", role: .destructive) { model.discard(change); discarding = nil }
                .accessibilityIdentifier("sync.discard.confirm")
            Button("キャンセル", role: .cancel) { discarding = nil }
        } message: { _ in
            Text("この変更は端末から削除され、元に戻せません。")
        }
        .alert("操作できませんでした", isPresented: Binding(get: { model.actionError != nil }, set: { if !$0 { model.actionError = nil } })) {
            Button("閉じる", role: .cancel) {}
        } message: { Text(model.actionError ?? "") }
        .sheet(isPresented: $showRestore, onDismiss: { model.reloadLists() }) {
            NavigationStack { RestoreMarkedListContent(model: RestoreResolveViewModel(gateway: gateway)) }
        }
        .onAppear { model.start(); model.reloadLists() }
        .onDisappear { model.stop() }
        .accessibilityIdentifier("sync.detail")
    }
}
