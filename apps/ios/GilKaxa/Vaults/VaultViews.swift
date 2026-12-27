import SwiftUI

/// 保管庫の印(色とアイコン)。読み上げない(名前を隣に出す)。
struct VaultIcon: View {
    let vault: VaultModel

    var body: some View {
        Image(systemName: Theme.VaultStyle.symbol(isPersonal: vault.isPersonal, icon: vault.icon))
            .foregroundStyle(Theme.VaultStyle.tint(vaultId: vault.id, isPersonal: vault.isPersonal, color: vault.color))
            .accessibilityHidden(true)
    }
}

/// メンバーの顔(頭文字の丸)。読み上げない(名前を隣に出す)。
struct MemberAvatar: View {
    let member: VaultMemberModel
    @ScaledMetric private var size: CGFloat = 32

    var body: some View {
        Text(String(member.name.prefix(1)))
            .font(.subheadline.weight(.semibold))
            .foregroundStyle(.white)
            .frame(width: size, height: size)
            .background(Theme.VaultStyle.memberTint(memberId: member.memberId), in: Circle())
            .accessibilityHidden(true)
    }
}

// MARK: - 一覧

/// 保管庫の一覧(iOS は一覧の「保管庫」のメニューから、Mac は左のペインの「保管庫を管理」から開く)。
struct VaultListView: View {
    @EnvironmentObject private var container: AppContainer

    var body: some View {
        VaultListContent(model: VaultListViewModel(gateway: VaultsBackend.gateway(for: container), source: ItemsBackend.syncSource(for: container)))
    }
}

struct VaultListContent: View {
    @EnvironmentObject private var router: AppRouter
    @StateObject private var model: VaultListViewModel
    @State private var showCreate = false

    init(model: VaultListViewModel) { _model = StateObject(wrappedValue: model) }

    var body: some View {
        List {
            Section {
                ForEach(model.vaults) { v in
                    Button { router.push(.vaultDetail(id: v.id)) } label: { VaultRow(vault: v) }
                        .buttonStyle(.plain)
                        // DEBUG だけ: 選んだ色とアイコンの ID を要素の値に載せる(XCUITest が反映を確かめる)
                        .modifier(DebugAccessibilityValue(value: "\(v.color ?? "-")/\(v.icon ?? "-")"))
                        .accessibilityIdentifier("vaults.row.\(v.id)")
                }
            } footer: {
                Text("新しいアイテムは、いつも個人の保管庫に保存します。家族に見せるものだけを、共有の保管庫へ移してください。")
            }
            Section {
                Button("共有の保管庫を作成", systemImage: "plus") { showCreate = true }
                    .accessibilityIdentifier("vaults.create")
            }
        }
        .accessibilityIdentifier("vaults.list")
        .navigationTitle("保管庫")
        .navigationBarTitleDisplayMode(.inline)
        .sheet(isPresented: $showCreate) {
            NavigationStack { VaultCreateView(model: model) { _ in showCreate = false } }.macSheetSize()
        }
        .onAppear { model.start() }
        .onDisappear { model.stop() }
    }
}

struct VaultRow: View {
    let vault: VaultModel

    var body: some View {
        HStack(spacing: Theme.Spacing.m) {
            VaultIcon(vault: vault)
            VStack(alignment: .leading, spacing: Theme.Spacing.xs) {
                Text(vault.title).font(.body).foregroundStyle(Theme.Palette.primaryText)
                Text(subtitle).font(.footnote).foregroundStyle(Theme.Palette.secondaryText)
            }
            Spacer(minLength: 0)
            if vault.rotationPending {
                Image(systemName: Theme.VaultStyle.rotationPending).foregroundStyle(Theme.Palette.warning)
                    .imageScale(.small).accessibilityLabel("鍵の作り直し待ち")
            }
            if vault.ownerChanged {
                Image(systemName: Theme.Symbol.securityWarning).foregroundStyle(Theme.Palette.warning)
                    .imageScale(.small).accessibilityLabel("持ち主が変わりました")
            }
        }
        .contentShape(Rectangle())
    }

    private var subtitle: String {
        if vault.isPersonal { return "あなただけ" }
        let role = vault.isOwner ? "持ち主" : (vault.canEdit ? "編集できる" : "見るだけ")
        return "共有・\(vault.members.count) 人・\(role)"
    }
}

/// 共有の保管庫の作成(名前だけ。メンバーは作ってから足す)。
struct VaultCreateView: View {
    @ObservedObject var model: VaultListViewModel
    let onDone: (String?) -> Void
    @State private var name = ""
    /// 選んだ色とアイコンの ID(nil = 指定なし)。
    @State private var color: String?
    @State private var icon: String?

    var body: some View {
        let colors = model.colorChoices
        let icons = model.iconChoices
        Form {
            Section {
                TextField("名前(例: 家族)", text: $name)
                    .accessibilityIdentifier("vaults.create.name")
            } footer: {
                Text("作った人が持ち主になります。メンバーは、作ったあとに足します。")
            }
            if !colors.isEmpty || !icons.isEmpty {
                Section {
                    VaultLookPreview(name: name, color: color, icon: icon, colors: colors, icons: icons)
                } header: {
                    Text("見本")
                }
            }
            if !colors.isEmpty {
                Section {
                    VaultLookGrid(kind: .color, choices: colors, selection: $color)
                } header: {
                    Text("色")
                }
            }
            if !icons.isEmpty {
                Section {
                    VaultLookGrid(kind: .icon, choices: icons, selection: $icon)
                } header: {
                    Text("アイコン")
                } footer: {
                    Text(VaultLookText.footer).accessibilityIdentifier("vaults.create.look.footer")
                }
            }
        }
        .navigationTitle("共有の保管庫を作成")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .cancellationAction) { Button("キャンセル") { onDone(nil) } }
            ToolbarItem(placement: .confirmationAction) {
                Button("作成") {
                    Task { if let id = await model.create(name: name, color: color, icon: icon) { onDone(id) } }
                }
                .disabled(name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || model.busy)
                .accessibilityIdentifier("vaults.create.confirm")
            }
        }
        .alert("作成できませんでした", isPresented: Binding(get: { model.errorMessage != nil }, set: { if !$0 { model.errorMessage = nil } })) {
            Button("閉じる", role: .cancel) {}
        } message: { Text(model.errorMessage ?? "") }
    }
}

/// 作成の画面の、色とアイコンの文言。
enum VaultLookText {
    static let none = "指定なし"
    static let footer = "選ばなければ、色は自動で決まり、アイコンは共有の印になります。色とアイコンは、作成の後からは変えられません。"

    /// 見本の読み上げ(例: 「見本: 色 赤、アイコン 家」)。
    static func preview(color: String?, icon: String?) -> String {
        "見本: 色 \(color ?? none)、アイコン \(icon ?? none)"
    }
}

/// 選んだ見た目の見本(一覧の行と同じ印と名前)。
private struct VaultLookPreview: View {
    let name: String
    let color: String?
    let icon: String?
    let colors: [Theme.VaultStyle.Choice]
    let icons: [Theme.VaultStyle.Choice]

    var body: some View {
        let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
        HStack(spacing: Theme.Spacing.m) {
            Image(systemName: Theme.VaultStyle.symbol(isPersonal: false, icon: icon))
                // 色を選んでいないときの色は、作った後に保管庫の ID から決まる(ここではまだ分からない)
                .foregroundStyle(Theme.VaultStyle.chosenColor(color) ?? Theme.Palette.secondaryText)
            Text(trimmed.isEmpty ? "(名前)" : trimmed)
                .foregroundStyle(trimmed.isEmpty ? Theme.Palette.secondaryText : Theme.Palette.primaryText)
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(VaultLookText.preview(
            color: colors.first { $0.id == color }?.name, icon: icons.first { $0.id == icon }?.name
        ))
        .accessibilityIdentifier("vaults.create.preview")
    }
}

/// 色かアイコンの選択肢の並び。先頭は「指定なし」。選択中は印(チェック)を重ね、色だけに頼らない。
private struct VaultLookGrid: View {
    enum Kind { case color, icon }

    let kind: Kind
    let choices: [Theme.VaultStyle.Choice]
    @Binding var selection: String?
    @ScaledMetric private var size: CGFloat = 40

    var body: some View {
        LazyVGrid(columns: [GridItem(.adaptive(minimum: size + Theme.Spacing.s), spacing: Theme.Spacing.s)], spacing: Theme.Spacing.s) {
            cell(id: nil, name: VaultLookText.none)
            ForEach(choices) { c in cell(id: c.id, name: c.name) }
        }
        .padding(.vertical, Theme.Spacing.xs)
    }

    private func cell(id: String?, name: String) -> some View {
        let selected = selection == id
        return Button { selection = id } label: {
            swatch(id: id)
                .frame(width: size, height: size)
                .overlay(alignment: .bottomTrailing) {
                    if selected {
                        Image(systemName: "checkmark.circle.fill")
                            .symbolRenderingMode(.palette)
                            .foregroundStyle(.white, Theme.Palette.accent)
                            .imageScale(.small)
                    }
                }
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(name)
        .accessibilityValue(selected ? "選択中" : "")
        .accessibilityAddTraits(selected ? .isSelected : [])
        .accessibilityIdentifier("vaults.create.\(kind == .color ? "color" : "icon").\(id ?? "none")")
    }

    @ViewBuilder
    private func swatch(id: String?) -> some View {
        switch kind {
        case .color:
            if let c = Theme.VaultStyle.chosenColor(id) {
                Circle().fill(c).padding(Theme.Spacing.xs)
            } else {
                Image(systemName: "circle.slash").font(.title2).foregroundStyle(Theme.Palette.secondaryText)
            }
        case .icon:
            if let s = Theme.VaultStyle.chosenSymbol(id) {
                Image(systemName: s).font(.title3).foregroundStyle(Theme.Palette.primaryText)
            } else {
                Image(systemName: "circle.slash").font(.title2).foregroundStyle(Theme.Palette.secondaryText)
            }
        }
    }
}

// MARK: - 保管庫 1 つ

struct VaultDetailView: View {
    @EnvironmentObject private var container: AppContainer
    let vaultId: String

    var body: some View {
        VaultDetailContent(model: VaultDetailViewModel(vaultId: vaultId, gateway: VaultsBackend.gateway(for: container)))
    }
}

struct VaultDetailContent: View {
    @EnvironmentObject private var router: AppRouter
    @StateObject private var model: VaultDetailViewModel
    @State private var showAdd = false
    @State private var removing: VaultMemberModel?
    @State private var confirmLeave = false

    init(model: VaultDetailViewModel) { _model = StateObject(wrappedValue: model) }

    var body: some View {
        Group {
            if let v = model.vault {
                content(v)
            } else if model.loaded {
                ContentUnavailableView("保管庫が見つかりません", systemImage: "questionmark.folder")
                    .accessibilityIdentifier("vault.notFound")
            } else {
                ProgressView()
            }
        }
        .navigationTitle(model.vault?.title ?? "保管庫")
        .toolbar {
            // 題の横に保管庫の印(色とアイコン)を出す
            if let v = model.vault {
                ToolbarItem(placement: .principal) {
                    HStack(spacing: Theme.Spacing.s) {
                        VaultIcon(vault: v)
                        Text(v.title).font(.headline)
                    }
                    .accessibilityElement(children: .ignore)
                    .accessibilityLabel(v.title)
                    .accessibilityAddTraits(.isHeader)
                    .accessibilityIdentifier("vault.title")
                }
            }
        }
        .navigationBarTitleDisplayMode(.inline)
        .disabled(model.busy)
        .alert("操作できませんでした", isPresented: Binding(get: { model.errorMessage != nil }, set: { if !$0 { model.errorMessage = nil } })) {
            Button("閉じる", role: .cancel) {}
        } message: { Text(model.errorMessage ?? "") }
        .confirmationDialog(
            "\(removing?.name ?? "")を保管庫から外しますか?",
            isPresented: Binding(get: { removing != nil }, set: { if !$0 { removing = nil } }), titleVisibility: .visible, presenting: removing
        ) { m in
            Button("外す", role: .destructive) { Task { await model.remove(memberId: m.memberId) } }
                .accessibilityIdentifier("vault.member.remove.confirm")
            Button("キャンセル", role: .cancel) {}
        } message: { _ in
            Text("外したあと、保管庫の鍵を作り直します。すでに見た人は控えているかもしれません。この保管庫のパスワードの変更をおすすめします。")
        }
        .confirmationDialog("この保管庫を抜けますか?", isPresented: $confirmLeave, titleVisibility: .visible) {
            Button("抜ける", role: .destructive) {
                Task { if await model.leave() { router.closeDetail() } }
            }
            .accessibilityIdentifier("vault.leave.confirm")
            Button("キャンセル", role: .cancel) {}
        } message: {
            Text("この端末から、この保管庫のアイテムが消えます。もう一度入るには、持ち主に足してもらいます。")
        }
        .sheet(isPresented: $showAdd, onDismiss: { model.reload() }) {
            NavigationStack { VaultAddMemberView(model: model) { showAdd = false } }.macSheetSize()
        }
        .onAppear { model.reload() }
    }

    @ViewBuilder
    private func content(_ v: VaultModel) -> some View {
        List {
            if let notice = model.ownerChangeNotice {
                Section {
                    Label(notice, systemImage: Theme.Symbol.securityWarning)
                        .font(.footnote).foregroundStyle(Theme.Palette.warning)
                        .accessibilityElement(children: .combine)
                        .accessibilityIdentifier("vault.ownerChanged")
                    Button("確認しました") { model.acknowledgeOwnerChange() }
                        .accessibilityIdentifier("vault.ownerChanged.acknowledge")
                }
            }
            if let notice = model.rotationNotice {
                Section {
                    Label(notice, systemImage: Theme.VaultStyle.rotationPending)
                        .font(.footnote).foregroundStyle(Theme.Palette.warning)
                        .accessibilityElement(children: .combine)
                        .accessibilityIdentifier("vault.rotationPending")
                    if v.isOwner {
                        Button("今すぐ作り直す") { Task { await model.rotateNow() } }
                            .accessibilityIdentifier("vault.rotate")
                    }
                }
            }
            if let r = model.review {
                Section {
                    NavigationLink(value: MainRoute.vaultPasswordReview(vaultId: r.vaultId)) {
                        Label("\(PasswordReviewText.title)(\(r.items.count) 件)", systemImage: Theme.Symbol.securityWarning)
                    }
                    .accessibilityIdentifier("vault.passwordReview")
                } footer: {
                    Text("メンバーが外れたあと、前からあったログインのパスワードの変更をおすすめします。")
                }
            }
            if v.isPersonal {
                Section {
                    LabeledContent("種類", value: "個人")
                } footer: {
                    Text("あなただけが見られる保管庫です。管理者にも見えません。新しいアイテムは、いつもここに保存します。")
                }
            } else {
                Section {
                    ForEach(v.members) { m in memberRow(m, in: v) }
                } header: {
                    Text("メンバー(\(v.members.count) 人)").accessibilityIdentifier("vault.members")
                } footer: {
                    Text(v.isOwner ? "メンバーを押すと、権限を変えたり、外したりできます。" : "メンバーを変えられるのは、持ち主だけです。")
                }
                if v.isOwner {
                    Section {
                        Button("メンバーを追加", systemImage: "person.badge.plus") { showAdd = true }
                            .disabled(model.candidates.isEmpty)
                            .accessibilityIdentifier("vault.addMember")
                    } footer: {
                        if model.candidates.isEmpty { Text("足せる家族がいません(全員がメンバーか、まだ承認されていません)。") }
                    }
                } else {
                    Section {
                        Button("この保管庫を抜ける", systemImage: "rectangle.portrait.and.arrow.right", role: .destructive) { confirmLeave = true }
                            .accessibilityIdentifier("vault.leave")
                    }
                }
            }
        }
    }

    @ViewBuilder
    private func memberRow(_ m: VaultMemberModel, in v: VaultModel) -> some View {
        let row = HStack(spacing: Theme.Spacing.m) {
            MemberAvatar(member: m)
            VStack(alignment: .leading, spacing: Theme.Spacing.xs) {
                Text(m.name).font(.body).foregroundStyle(Theme.Palette.primaryText)
                if !m.active {
                    Text("名簿にいません(家族から削除されたか、まだ確かめられていません)")
                        .font(.footnote).foregroundStyle(Theme.Palette.warning)
                }
            }
            Spacer(minLength: 0)
            Text(m.roleText).font(.footnote).foregroundStyle(Theme.Palette.secondaryText)
        }
        .contentShape(Rectangle())
        .accessibilityElement(children: .combine)

        if v.isOwner, !m.isOwner {
            Menu {
                Button(m.canEdit ? "見るだけにする" : "編集できるようにする") {
                    Task { await model.setCanEdit(!m.canEdit, memberId: m.memberId) }
                }
                .accessibilityIdentifier("vault.member.role")
                Button("保管庫から外す", role: .destructive) { removing = m }
                    .accessibilityIdentifier("vault.member.remove")
            } label: { row }
                .buttonStyle(.plain)
                .accessibilityIdentifier("vault.member.\(m.memberId)")
        } else {
            row.accessibilityIdentifier("vault.member.\(m.memberId)")
        }
    }
}

/// メンバーの追加(持ち主だけ)。相手と権限を選び、何人目に見えるようになるかを確かめてから足す。
struct VaultAddMemberView: View {
    @ObservedObject var model: VaultDetailViewModel
    let onDone: () -> Void
    @State private var selected: String?
    @State private var canEdit = false

    var body: some View {
        Form {
            Section("追加する人") {
                Picker("追加する人", selection: $selected) {
                    ForEach(model.candidates) { c in
                        Text(c.displayName).tag(c.memberId as String?)
                    }
                }
                .pickerStyle(.inline)
                .labelsHidden()
                .accessibilityIdentifier("vault.add.candidates")
            }
            Section {
                Toggle("編集できるようにする", isOn: $canEdit)
                    .accessibilityIdentifier("vault.add.canEdit")
            } footer: {
                Text("追加すると、この保管庫のすべてのアイテムが、その人に見えるようになります。オフにすると、見るだけになります。")
            }
        }
        .navigationTitle("メンバーを追加")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .cancellationAction) { Button("キャンセル") { onDone() } }
            ToolbarItem(placement: .confirmationAction) {
                Button("追加") {
                    guard let id = selected else { return }
                    Task { if await model.add(memberId: id, canEdit: canEdit) { onDone() } }
                }
                .disabled(selected == nil || model.busy)
                .accessibilityIdentifier("vault.add.confirm")
            }
        }
        .alert("追加できませんでした", isPresented: Binding(get: { model.errorMessage != nil }, set: { if !$0 { model.errorMessage = nil } })) {
            Button("閉じる", role: .cancel) {}
        } message: { Text(model.errorMessage ?? "") }
    }
}

// MARK: - アイテムの保管庫(詳細画面の節)

/// アイテムの詳細の「保管庫」の節。どの保管庫にあるかを出し、別の保管庫へ移す入口を置く(移す前に必ず確認を出す。FR-021)。
struct ItemVaultSection: View {
    @EnvironmentObject private var container: AppContainer
    let summary: ItemSummary
    /// 移し終えたとき(元のアイテムは削除になるので、詳細を閉じる)。
    let onMoved: () -> Void

    var body: some View {
        ItemVaultSectionContent(
            model: ItemMoveViewModel(itemId: summary.itemId, vaultId: summary.vaultId, kind: summary.kind, gateway: VaultsBackend.gateway(for: container)),
            onMoved: onMoved
        )
    }
}

struct ItemVaultSectionContent: View {
    @StateObject private var model: ItemMoveViewModel
    @State private var showMove = false
    private let onMoved: () -> Void

    init(model: ItemMoveViewModel, onMoved: @escaping () -> Void) {
        _model = StateObject(wrappedValue: model)
        self.onMoved = onMoved
    }

    var body: some View {
        Section {
            // この行は常に出す(読み込みのきっかけと、移す先を選ぶ画面を、この行に付けるため)
            HStack(spacing: Theme.Spacing.s) {
                Text("保管庫")
                Spacer(minLength: 0)
                if let v = model.current {
                    VaultIcon(vault: v)
                    Text(v.title).foregroundStyle(Theme.Palette.secondaryText)
                }
            }
            .accessibilityElement(children: .ignore)
            .accessibilityLabel("保管庫: \(model.current?.title ?? "")")
            .accessibilityIdentifier("detail.vault")
            .onAppear { model.reload() }
            .sheet(isPresented: $showMove) {
                NavigationStack {
                    ItemMoveView(model: model) { moved in
                        showMove = false
                        if moved { onMoved() }
                    }
                }
                .macSheetSize()
            }
            if !model.destinations.isEmpty {
                Button("別の保管庫へ移す", systemImage: "arrow.right.square") { showMove = true }
                    .accessibilityIdentifier("detail.move")
            }
        } footer: {
            if let v = model.current, !v.isPersonal, !v.others.isEmpty {
                Text("この保管庫のメンバー(\(v.others.map(\.name).joined(separator: "、")))にも見えています。")
            }
        }
    }
}

/// 移す前の確認(FR-021)。見えるようになる人を、顔と名前で 1 人ずつ出す。承認するまで移さない。
struct MoveConfirmView: View {
    let confirmation: MoveConfirmation
    let onConfirm: () -> Void
    let onCancel: () -> Void

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    Text(confirmation.title).font(.headline)
                        .accessibilityAddTraits(.isHeader)
                        .accessibilityIdentifier("move.confirm.title")
                }
                if let audience = confirmation.audience {
                    Section {
                        ForEach(confirmation.visibleTo) { m in
                            HStack(spacing: Theme.Spacing.m) {
                                MemberAvatar(member: m)
                                Text(m.name)
                            }
                            .accessibilityElement(children: .combine)
                            .accessibilityIdentifier("move.confirm.member.\(m.memberId)")
                        }
                    } header: {
                        Text(audience).textCase(nil).accessibilityIdentifier("move.confirm.audience")
                    }
                }
                Section {
                    ForEach(confirmation.notes, id: \.self) { note in
                        Text(note).font(.footnote).foregroundStyle(Theme.Palette.secondaryText)
                    }
                }
                Section {
                    Button(action: onConfirm) { Text("移す").frame(maxWidth: .infinity, minHeight: 44) }
                        .buttonStyle(.borderedProminent)
                        .listRowBackground(Color.clear)
                        .listRowInsets(EdgeInsets())
                        .accessibilityIdentifier("move.confirm")
                }
            }
            .navigationTitle("移す前の確認")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("キャンセル", action: onCancel).accessibilityIdentifier("move.cancel")
                }
            }
        }
        .macSheetSize()
    }
}

/// 移す先の保管庫を選ぶ画面。選ぶと確認を出し、承認したときだけ移す(FR-021)。
struct ItemMoveView: View {
    @ObservedObject var model: ItemMoveViewModel
    /// 閉じるとき(移したなら true)。
    let onDone: (Bool) -> Void
    @State private var pending: VaultModel?

    var body: some View {
        List {
            Section {
                ForEach(model.destinations) { d in
                    Button { pending = d } label: { VaultRow(vault: d) }
                        .buttonStyle(.plain)
                        .accessibilityIdentifier("move.to.\(d.id)")
                }
            } footer: {
                Text("移すと、元の保管庫からは削除されます。")
            }
        }
        .navigationTitle("移す先の保管庫")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar { ToolbarItem(placement: .cancellationAction) { Button("キャンセル") { onDone(false) } } }
        // 確認は、見えるようになる人の顔と名前を並べた画面で出す(FR-021。文字だけの alert にしない)
        .sheet(item: $pending) { d in
            if let c = model.confirmation(to: d) {
                MoveConfirmView(
                    confirmation: c,
                    onConfirm: {
                        pending = nil
                        if model.move(to: d) != nil { onDone(true) }
                    },
                    onCancel: { pending = nil }
                )
            }
        }
        .alert("移せませんでした", isPresented: Binding(get: { model.errorMessage != nil }, set: { if !$0 { model.errorMessage = nil } })) {
            Button("閉じる", role: .cancel) {}
        } message: { Text(model.errorMessage ?? "") }
    }
}
