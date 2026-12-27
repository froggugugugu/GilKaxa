import SwiftUI

/// T54: 家族と端末 / 招待 / 承認 / 無効化 / 復元の宣言。管理者のみに表示する(`vault.admin` が null でないとき)。
struct AdminView: View {
    @EnvironmentObject private var container: AppContainer
    /// 出す区分(Mac の 3 ペインの左の選択。nil はすべて = iOS の管理の画面)。
    var pane: AdminPane?

    var body: some View {
        if let gateway = AdminAccess.gateway(for: container) {
            AdminHomeView(gateway: gateway, pane: pane)
        } else {
            ContentUnavailableView(
                "管理者だけが使えます",
                systemImage: "lock.shield",
                description: Text("この画面は管理者の端末にだけ表示されます。")
            )
            .accessibilityIdentifier(AdminID.notAdmin)
            .navigationTitle("管理")
        }
    }
}

/// 管理の画面の区分(Mac の 3 ペインの左に並べる)。
enum AdminPane: String, CaseIterable, Hashable {
    /// 承認待ち・家族と端末・直近の復旧・招待。
    case family
    /// セルフチェックの結果・復元の宣言。
    case server

    var title: String {
        switch self {
        case .family: return "家族と端末"
        case .server: return "サーバーの状態"
        }
    }

    var symbol: String {
        switch self {
        case .family: return "person.2"
        case .server: return "server.rack"
        }
    }
}

/// 管理者向けのホーム。承認待ちを先頭に強調し、端末の一覧・招待・復元の宣言へ進める。
struct AdminHomeView: View {
    let gateway: AdminGateway
    @StateObject private var model: AdminViewModel
    @StateObject private var family: FamilyAdminViewModel

    private let pane: AdminPane?

    init(gateway: AdminGateway, pane: AdminPane? = nil) {
        self.gateway = gateway
        self.pane = pane
        _model = StateObject(wrappedValue: AdminViewModel(gateway: gateway))
        _family = StateObject(wrappedValue: FamilyAdminViewModel(gateway: gateway))
    }

    var body: some View {
        List {
            if case .failed(let e) = model.loadState {
                Section {
                    Label(e.message, systemImage: Theme.Symbol.failure)
                        .foregroundStyle(Theme.Palette.danger)
                        .accessibilityElement(children: .combine)
                        .accessibilityIdentifier(AdminID.loadError)
                    Button("再読み込み", systemImage: Theme.Symbol.reload) { Task { await model.reload() } }
                }
            }
            if shows(.server) { healthWarningSection }
            if shows(.family) {
            pendingSection
            devicesSection
            recoverySection
            Section("家族を招待") {
                NavigationLink {
                    InviteView(model: model)
                } label: {
                    Label("メンバーを招待(QR)", systemImage: "qrcode")
                }
                .accessibilityIdentifier(AdminID.inviteLink)
            }
            // 行は最後に足す(途中に足すと、既存の行が画面の外へ出て XCUITest が見つけられなくなる)
            FamilyAdminSections(model: family)
            }
            if shows(.server) {
            Section {
                NavigationLink {
                    RestoreDeclarationView(gateway: gateway)
                } label: {
                    Label("復元の宣言", systemImage: "externaldrive.badge.checkmark")
                }
                .accessibilityIdentifier(AdminID.restoreLink)
            } header: {
                Text("サーバーの復元")
            } footer: {
                Text("サーバーをバックアップから復元したあとに、管理者が 1 回だけ行います。")
            }
            healthOkSection
            }
        }
        .navigationTitle(pane?.title ?? "管理")
        .navigationBarTitleDisplayMode(.inline)
        .accessibilityIdentifier(AdminID.root)
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                Button("再読み込み", systemImage: Theme.Symbol.reload) { Task { await model.reload(); await family.reload() } }
                    .disabled(model.loadState == .loading)
                    .accessibilityIdentifier(AdminID.refresh)
            }
        }
        .overlay { if model.loadState == .loading && model.devices.isEmpty && model.pending.isEmpty { ProgressView() } }
        .task { await model.reload(); await family.reload() }
        .refreshable { await model.reload(); await family.reload() }
        // 家族を削除したら、端末の一覧(無効になった端末)も読み直す
        .onChange(of: family.removedName) { _, _ in Task { await model.reload() } }
        .confirmationDialog(
            revokeTitle,
            isPresented: Binding(get: { model.revokeCandidate != nil }, set: { if !$0 { model.cancelRevoke() } }),
            titleVisibility: .visible,
            presenting: model.revokeCandidate
        ) { device in
            Button("無効化", role: .destructive) { Task { await model.confirmRevoke(device) } }
                .accessibilityIdentifier(AdminID.revokeConfirm)
            Button("キャンセル", role: .cancel) {}
                .accessibilityIdentifier(AdminID.revokeCancel)
        } message: { device in
            Text("「\(device.name)」はサーバーとの同期を止められ、以後の変更が届かなくなります。元に戻すには端末を登録し直します。")
        }
        .alert(
            "無効化できませんでした",
            isPresented: Binding(get: { model.revokeError != nil }, set: { if !$0 { model.dismissRevokeError() } }),
            presenting: model.revokeError
        ) { _ in
            Button("閉じる", role: .cancel) {}
        } message: { e in
            Text(e.message)
        }
        .sheet(item: $model.guidance.asIdentifiable) { wrapper in
            RevocationGuidanceView(info: wrapper.info) { model.guidance = nil }
        }
    }

    private var revokeTitle: String {
        model.revokeCandidate.map { "「\($0.name)」を無効化しますか?" } ?? "端末を無効化しますか?"
    }

    /// この区分を出すか(区分の指定が無ければすべて出す)。
    private func shows(_ target: AdminPane) -> Bool { pane == nil || pane == target }

    @ViewBuilder private var pendingSection: some View {
        if !model.pending.isEmpty {
            Section {
                ForEach(model.pending) { m in
                    NavigationLink {
                        ApprovalView(model: ApprovalViewModel(member: m, gateway: gateway)) {
                            Task { await model.reload(); await family.reload() }
                        }
                    } label: {
                        HStack(spacing: Theme.Spacing.s) {
                            Image(systemName: "person.badge.clock")
                                .foregroundStyle(Theme.Palette.accent)
                                .accessibilityHidden(true)
                            VStack(alignment: .leading, spacing: Theme.Spacing.xs) {
                                Text(m.displayName).font(.headline)
                                Text("承認待ち。本人と指紋を確かめてください").font(.footnote)
                                    .foregroundStyle(Theme.Palette.secondaryText)
                            }
                        }
                    }
                    .listRowBackground(Theme.Palette.accent.opacity(0.12))
                    .accessibilityIdentifier(AdminID.pendingRow(m.id))
                }
            } header: {
                Label("承認待ち \(model.pending.count) 人", systemImage: "person.badge.clock.fill")
                    .foregroundStyle(Theme.Palette.accent)
                    .accessibilityIdentifier(AdminID.pendingSection)
            }
        }
    }

    /// サーバーのセルフチェックの警告(FR-028 #3)。異常があるときだけ、画面の先頭に項目・状態・直し方を出す。
    @ViewBuilder private var healthWarningSection: some View {
        if let h = model.health, !h.problems.isEmpty {
            Section {
                ForEach(Array(h.problems.enumerated()), id: \.offset) { i, p in
                    VStack(alignment: .leading, spacing: Theme.Spacing.xs) {
                        Text(p.title).font(.headline).foregroundStyle(Theme.Palette.primaryText)
                        Text(p.message).foregroundStyle(Theme.Palette.primaryText)
                        if let fix = p.fix {
                            Text("直し方: \(fix)").font(.footnote).foregroundStyle(Theme.Palette.secondaryText)
                        }
                    }
                    .listRowBackground(Theme.Palette.warning.opacity(0.12))
                    .accessibilityElement(children: .combine)
                    .accessibilityIdentifier(AdminID.healthProblem(i))
                }
            } header: {
                // 識別子は見出しに付ける(Section 全体に付けると中の行の識別子を上書きする)。アイコン付きの Label は combine してから
                Label("サーバーの異常 \(h.problems.count) 件", systemImage: Theme.Symbol.failure)
                    .foregroundStyle(Theme.Palette.warning)
                    .accessibilityElement(children: .combine)
                    .accessibilityIdentifier(AdminID.healthWarning)
            } footer: {
                Text(healthCheckedText(h))
            }
        }
    }

    /// すべて正常なら、最後に確かめた時刻だけを出す。結果の無いサーバーでは何も出さない。
    @ViewBuilder private var healthOkSection: some View {
        if let h = model.health, h.problems.isEmpty {
            Section("サーバーの状態") {
                Text(healthCheckedText(h))
                    .foregroundStyle(Theme.Palette.secondaryText)
                    .accessibilityIdentifier(AdminID.healthChecked)
            }
        }
    }

    private func healthCheckedText(_ h: ServerHealthInfo) -> String {
        "最後の確認: " + h.checkedAt.formatted(date: .abbreviated, time: .shortened)
    }

    /// 直近の復旧(パスワード忘却からの復旧。FR-009)。承認は要らないので、管理者はここで知る。
    private var recoverySection: some View {
        Section {
            if let e = model.recoveryError {
                Label("直近の復旧を読めませんでした: \(e.message)", systemImage: Theme.Symbol.failure)
                    .foregroundStyle(Theme.Palette.danger)
                    .accessibilityElement(children: .combine)
                    .accessibilityIdentifier(AdminID.recoveryError)
            } else if model.recoveries.isEmpty {
                Text("復旧の記録はありません").foregroundStyle(Theme.Palette.secondaryText)
            }
            ForEach(Array(model.recoveries.enumerated()), id: \.offset) { _, r in
                VStack(alignment: .leading, spacing: Theme.Spacing.xs) {
                    Text("\(r.memberDisplayName ?? "不明なメンバー")が復旧しました").foregroundStyle(Theme.Palette.primaryText)
                    Text(recoveryDetail(r)).font(.footnote).foregroundStyle(Theme.Palette.secondaryText)
                }
                .accessibilityElement(children: .combine)
                .accessibilityIdentifier(AdminID.recoveryRow)
            }
        } header: {
            // 識別子は見出しに付ける(Section 全体に付けると中の行の識別子を上書きする)
            Text("直近の復旧").accessibilityIdentifier(AdminID.recoverySection)
        } footer: {
            Text("パスワードを忘れたメンバーがリカバリーキットで復旧すると、ここに出ます。本人が行っていない復旧なら、キットが漏れた可能性があります。その端末を無効化し、キットの作り直しを頼んでください。")
        }
    }

    private func recoveryDetail(_ r: RecoveryRecordInfo) -> String {
        let when = r.at.map { $0.formatted(date: .abbreviated, time: .shortened) } ?? "日時不明"
        return "\(when)・端末: \(r.deviceName ?? "不明")"
    }

    private var devicesSection: some View {
        Section {
            if model.devices.isEmpty && model.loadState == .loaded {
                Text("端末はありません").foregroundStyle(Theme.Palette.secondaryText)
            }
            ForEach(model.devices) { d in
                DeviceRow(device: d, revoking: model.revokingDeviceId == d.id) { model.requestRevoke(d) }
            }
        } header: {
            Text("家族と端末").accessibilityIdentifier(AdminID.deviceSection)
        } footer: {
            Text("端末を無効化すると、その端末の同期は止まります。端末の中の暗号化データは消せません。")
        }
    }
}

private struct DeviceRow: View {
    let device: DeviceInfo
    let revoking: Bool
    let onRevoke: () -> Void

    var body: some View {
        HStack(alignment: .firstTextBaseline) {
            VStack(alignment: .leading, spacing: Theme.Spacing.xs) {
                HStack(spacing: Theme.Spacing.s) {
                    Text(device.name).font(.headline)
                    if device.isThisDevice { Text("この端末").font(.caption.bold()).foregroundStyle(Theme.Palette.accent) }
                }
                Text(subtitle).font(.footnote).foregroundStyle(Theme.Palette.secondaryText)
                if !device.active {
                    Label("無効化済み", systemImage: Theme.Symbol.deviceRevoked).font(.footnote).foregroundStyle(Theme.Palette.danger)
                }
            }
            Spacer(minLength: Theme.Spacing.s)
            if revoking {
                ProgressView().accessibilityLabel("無効化しています")
            } else if device.active && !device.isThisDevice {
                // 自分の端末は無効化させない(押すと自分が締め出される。HIG 点検 2026-11-29)
                Button("無効化", role: .destructive, action: onRevoke)
                    .buttonStyle(.bordered)
                    .accessibilityIdentifier(AdminID.deviceRevoke(device.id))
            }
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(AdminID.deviceRow(device.id))
    }

    private var subtitle: String {
        var parts: [String] = []
        if let name = device.memberDisplayName { parts.append(name + (device.memberRole == "admin" ? "(管理者)" : "")) }
        if let seen = device.lastSeen {
            parts.append("最終 " + seen.formatted(date: .abbreviated, time: .shortened))
        }
        return parts.joined(separator: " ・ ")
    }
}

/// `sheet(item:)` 用の薄い包み。
struct GuidanceBox: Identifiable {
    let info: RevocationInfo
    var id: String { info.deviceName + info.passwordChangePrompt }
}

extension Binding where Value == RevocationInfo? {
    var asIdentifiable: Binding<GuidanceBox?> {
        Binding<GuidanceBox?>(
            get: { wrappedValue.map(GuidanceBox.init) },
            set: { wrappedValue = $0?.info }
        )
    }
}
