import SwiftUI

// 家族の削除と、持ち主の居ない共有の保管庫への持ち主の指名(FR-022)。管理者だけ。
// 削除できる相手・指名できる相手は Kotlin が決めた値(`FamilyMemberInfo.canRemove`・`OwnerlessVaultInfo.candidates`)をそのまま使う。

@MainActor
final class FamilyAdminViewModel: ObservableObject {
    @Published private(set) var members: [FamilyMemberInfo] = []
    @Published private(set) var ownerless: [OwnerlessVaultInfo] = []
    /// 一覧を読めなかった(家族の節に出す)。
    @Published private(set) var loadError: AdminFailure?
    /// 持ち主の居ない保管庫を確かめられなかった(削除の直後・読み直しの失敗)。
    @Published private(set) var ownerlessUnknown = false
    @Published private(set) var busy = false
    /// 削除・指名の失敗。
    @Published var actionError: AdminFailure?
    /// 削除の確認を出している相手。
    @Published var removeCandidate: FamilyMemberInfo?
    /// いま削除した人の名前(結果の 1 行)。
    @Published private(set) var removedName: String?
    /// 持ち主を選んでいる保管庫。
    @Published var appointing: OwnerlessVaultInfo?

    private let gateway: AdminGateway

    init(gateway: AdminGateway) { self.gateway = gateway }

    func reload() async {
        switch await gateway.familyMembers() {
        case .success(let list): members = list; loadError = nil
        case .failure(let e): members = []; loadError = e
        }
        await reloadOwnerless()
    }

    private func reloadOwnerless() async {
        switch await gateway.ownerlessVaults() {
        case .success(let list): ownerless = list; ownerlessUnknown = false
        case .failure: ownerlessUnknown = true
        }
    }

    /// 削除の確認を出す(削除できる相手だけ)。
    func requestRemove(_ member: FamilyMemberInfo) {
        guard member.canRemove, !busy else { return }
        removeCandidate = member
    }

    /// 確認の後の削除。取り消せない。
    func confirmRemove(_ member: FamilyMemberInfo) async {
        removeCandidate = nil
        guard member.canRemove, !busy else { return }
        busy = true
        defer { busy = false }
        switch await gateway.removeFromFamily(memberId: member.id) {
        case .success(let done):
            removedName = done.memberName
            ownerless = done.ownerlessVaults
            ownerlessUnknown = done.ownerlessUnknown
            if case .success(let list) = await gateway.familyMembers() { members = list }
        case .failure(let e):
            actionError = e
        }
    }

    /// 持ち主を指名する(候補は Kotlin が決めた一覧の人だけ)。
    func appoint(_ candidate: OwnerCandidateInfo, to vault: OwnerlessVaultInfo) async {
        guard vault.candidates.contains(candidate), !busy else { return }
        busy = true
        defer { busy = false }
        switch await gateway.appointVaultOwner(vaultId: vault.id, memberId: candidate.id) {
        case .success:
            appointing = nil
            await reloadOwnerless()
        case .failure(let e):
            appointing = nil
            actionError = e
        }
    }
}

/// 管理の画面の「家族」と「持ち主の居ない保管庫」の節(List の中に置く)。
struct FamilyAdminSections: View {
    @ObservedObject var model: FamilyAdminViewModel

    var body: some View {
        if !model.ownerless.isEmpty || model.ownerlessUnknown { ownerlessSection }
        familySection
    }

    private var familySection: some View {
        Section {
            if let e = model.loadError {
                Label(e.message, systemImage: Theme.Symbol.failure).foregroundStyle(Theme.Palette.danger)
                    .accessibilityElement(children: .combine)
                    .accessibilityIdentifier(AdminID.familyError)
            }
            if let name = model.removedName {
                Label("「\(name)」を家族から削除しました。", systemImage: Theme.Symbol.done)
                    .accessibilityElement(children: .combine)
                    .accessibilityIdentifier(AdminID.familyRemoved)
                Text("この人が共有の保管庫に入っていたなら、その保管庫のパスワードの変更をおすすめします。アイテムの一覧の上に出る「\(PasswordReviewText.title)」から確かめてください。")
                    .font(.footnote).foregroundStyle(Theme.Palette.secondaryText)
                    .accessibilityIdentifier(AdminID.familyRemovedHint)
            }
            ForEach(model.members) { m in
                HStack(alignment: .firstTextBaseline) {
                    VStack(alignment: .leading, spacing: Theme.Spacing.xs) {
                        Text(m.displayName).font(.headline)
                        Text(m.statusText).font(.footnote).foregroundStyle(Theme.Palette.secondaryText)
                            .accessibilityIdentifier(AdminID.familyStatus(m.id))
                    }
                    Spacer(minLength: Theme.Spacing.s)
                    if m.canRemove {
                        // 確認は、押したボタンに付ける(Section に付けた dialog は出ない)
                        Button("家族から削除", role: .destructive) { model.requestRemove(m) }
                            .buttonStyle(.bordered)
                            .disabled(model.busy)
                            .accessibilityIdentifier(AdminID.familyRemove(m.id))
                            .confirmationDialog(
                                "「\(m.displayName)」を家族から削除しますか?",
                                isPresented: Binding(get: { model.removeCandidate?.id == m.id }, set: { if !$0 { model.removeCandidate = nil } }),
                                titleVisibility: .visible
                            ) {
                                Button("「\(m.displayName)」を削除", role: .destructive) { Task { await model.confirmRemove(m) } }
                                    .accessibilityIdentifier(AdminID.familyRemoveConfirm)
                                Button("キャンセル", role: .cancel) {}
                            } message: {
                                Text(m.removalMessage)
                            }
                    }
                }
                .accessibilityElement(children: .contain)
                .accessibilityIdentifier(AdminID.familyRow(m.id))
            }
        } header: {
            Text("家族").accessibilityIdentifier(AdminID.familySection)
        } footer: {
            Text("家族から削除すると、その人のすべての端末は同期できなくなり、共有の保管庫から外れます。取り消せません。管理者は削除できません。")
        }
        .alert("操作できませんでした", isPresented: Binding(get: { model.actionError != nil }, set: { if !$0 { model.actionError = nil } })) {
            Button("閉じる", role: .cancel) {}
        } message: { Text(model.actionError?.message ?? "") }
    }

    private var ownerlessSection: some View {
        Section {
            if model.ownerlessUnknown {
                Text("持ち主の居ない保管庫を確かめられませんでした。再読み込みしてください。")
                    .font(.footnote).foregroundStyle(Theme.Palette.warning)
                    .accessibilityIdentifier(AdminID.ownerlessUnknown)
            }
            ForEach(model.ownerless) { v in
                Button { model.appointing = v } label: {
                    VStack(alignment: .leading, spacing: Theme.Spacing.xs) {
                        Text(v.title).font(.headline).foregroundStyle(Theme.Palette.primaryText)
                        Text(v.membersText).font(.footnote).foregroundStyle(Theme.Palette.secondaryText)
                    }
                    .accessibilityElement(children: .combine)
                }
                .disabled(v.candidates.isEmpty || model.busy)
                .accessibilityIdentifier(AdminID.ownerlessRow(v.id))
                // 選ぶ画面は sheet(行の中に Menu を置かない)。行のボタンに付ける
                .sheet(isPresented: Binding(get: { model.appointing?.id == v.id }, set: { if !$0 { model.appointing = nil } })) {
                    OwnerAppointView(vault: v, busy: model.busy, onAppoint: { c in Task { await model.appoint(c, to: v) } }, onCancel: { model.appointing = nil })
                }
            }
        } header: {
            Label("持ち主の居ない保管庫", systemImage: Theme.Symbol.securityWarning)
                .accessibilityElement(children: .combine)
                .accessibilityIdentifier(AdminID.ownerlessSection)
        } footer: {
            Text("持ち主が家族から削除された保管庫です。持ち主が居ないあいだは、メンバーの変更と鍵の作り直しができません。メンバーの中から新しい持ち主を指名してください。")
        }
    }
}

/// 新しい持ち主を選ぶ画面。選んだ人の名前を出して確かめてから指名する。
struct OwnerAppointView: View {
    let vault: OwnerlessVaultInfo
    let busy: Bool
    let onAppoint: (OwnerCandidateInfo) -> Void
    let onCancel: () -> Void
    @State private var selected: OwnerCandidateInfo?

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    ForEach(vault.candidates) { c in
                        Button { selected = c } label: {
                            HStack {
                                Text(c.title).foregroundStyle(Theme.Palette.primaryText)
                                Spacer()
                                if selected == c { Image(systemName: "checkmark").foregroundStyle(Theme.Palette.accent).accessibilityHidden(true) }
                            }
                        }
                        .accessibilityIdentifier(AdminID.ownerlessCandidate(c.id))
                        .accessibilityAddTraits(selected == c ? .isSelected : [])
                    }
                } header: {
                    Text("「\(vault.title)」の新しい持ち主").textCase(nil)
                } footer: {
                    Text("その保管庫を開いたことのある人を選んでください。開いたことのない人は、鍵を作り直せません。持ち主は、メンバーの追加と除外、鍵の作り直しができます。指名された人の端末が、次の同期で鍵を作り直します。")
                        .accessibilityIdentifier(AdminID.ownerlessHint)
                }
                Section {
                    Button { if let selected { onAppoint(selected) } } label: {
                        Text(selected.map { "「\($0.displayName)」を持ち主にする" } ?? "持ち主にする").frame(maxWidth: .infinity, minHeight: 44)
                    }
                    .buttonStyle(.borderedProminent)
                    .disabled(selected == nil || busy)
                    .listRowBackground(Color.clear)
                    .listRowInsets(EdgeInsets())
                    .accessibilityIdentifier(AdminID.ownerlessConfirm)
                }
            }
            .navigationTitle("持ち主の指名")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("キャンセル", action: onCancel) } }
        }
        .macSheetSize()
    }
}
