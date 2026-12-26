import SwiftUI

// ゴミ箱(FR-025)と衝突(FR-024)の画面。

/// ゴミ箱の残りの日数の文。端末の時計で数える(30 日は端末の表示の規則。版の順序の判定には使わない)。
enum TrashText {
    static func remaining(expiresAt: Date, now: Date = Date()) -> String {
        let seconds = expiresAt.timeIntervalSince(now)
        if seconds <= 0 { return "まもなくゴミ箱から消えます" }
        if seconds < 86_400 { return "今日中にゴミ箱から消えます" }
        return "あと \(Int((seconds / 86_400).rounded(.up))) 日でゴミ箱から消えます"
    }

    static func deleted(by member: String, currentMemberId: String, at date: Date, pending: Bool) -> String {
        let f = DateFormatter()
        f.locale = Locale(identifier: "ja_JP")
        f.dateStyle = .medium
        f.timeStyle = .short
        let who = member == currentMemberId ? "あなた" : "メンバー \(member.prefix(8))"
        return "\(who)が \(f.string(from: date)) に削除" + (pending ? "(未送信)" : "")
    }
}

@MainActor
final class TrashViewModel: ObservableObject {
    @Published private(set) var items: [TrashedItemModel] = []
    @Published private(set) var loaded = false
    @Published var errorMessage: String?
    /// 戻したアイテムの名前(知らせに出す)。
    @Published var restoredName: String?

    private let gateway: ItemCareGateway
    private let now: () -> Date

    init(gateway: ItemCareGateway, now: @escaping () -> Date = Date.init) {
        self.gateway = gateway
        self.now = now
    }

    func reload() {
        items = gateway.trash()
        loaded = true
    }

    func deletedText(_ t: TrashedItemModel) -> String {
        TrashText.deleted(by: t.deletedBy, currentMemberId: gateway.currentMemberId, at: t.deletedAt, pending: t.isPending)
    }

    func remainingText(_ t: TrashedItemModel) -> String { TrashText.remaining(expiresAt: t.expiresAt, now: now()) }

    func restore(_ t: TrashedItemModel) {
        do {
            try gateway.restoreFromTrash(vaultId: t.vaultId, itemId: t.itemId)
            restoredName = t.name
        } catch let e as ItemsGatewayError {
            errorMessage = e.message
        } catch {
            errorMessage = "戻せませんでした"
        }
        reload()
    }
}

struct TrashView: View {
    @EnvironmentObject private var container: AppContainer

    var body: some View { TrashContent(model: TrashViewModel(gateway: ItemCareBackend.gateway(for: container))) }
}

struct TrashContent: View {
    @StateObject private var model: TrashViewModel

    init(model: TrashViewModel) { _model = StateObject(wrappedValue: model) }

    var body: some View {
        List {
            if let name = model.restoredName {
                Section {
                    Label("「\(name)」を元の保管庫へ戻しました", systemImage: Theme.Symbol.done)
                        .font(.footnote)
                        .accessibilityElement(children: .combine)
                        .accessibilityIdentifier("trash.restored")
                }
            }
            Section {
                ForEach(model.items) { t in
                    VStack(alignment: .leading, spacing: Theme.Spacing.xs) {
                        Label(t.name, systemImage: t.kind.symbol).font(.body)
                        Text(model.deletedText(t)).font(.footnote).foregroundStyle(Theme.Palette.secondaryText)
                        Text(model.remainingText(t)).font(.footnote).foregroundStyle(Theme.Palette.secondaryText)
                            .accessibilityIdentifier("trash.remaining.\(t.itemId)")
                        if t.canRestore {
                            Button("元の保管庫へ戻す", systemImage: "arrow.uturn.backward") { model.restore(t) }
                                .buttonStyle(.borderless)
                                .frame(minHeight: 44)
                                .accessibilityIdentifier("trash.restore.\(t.itemId)")
                        } else {
                            // 削除の版しか端末に無い: 戻すものが無いので、ボタンを出さない
                            Text("この端末には削除の前の内容が残っていないため、戻せません。")
                                .font(.footnote).foregroundStyle(Theme.Palette.warning)
                                .accessibilityIdentifier("trash.cannotRestore.\(t.itemId)")
                        }
                    }
                }
            } footer: {
                if !model.items.isEmpty { Text("削除したアイテムは、30 日のあいだここから戻せます。") }
            }
        }
        .overlay {
            if model.loaded && model.items.isEmpty {
                ContentUnavailableView {
                    Label("ゴミ箱は空です", systemImage: "trash")
                } description: {
                    Text("削除したアイテムは、30 日のあいだここから戻せます。")
                }
                .accessibilityIdentifier("trash.empty")
            }
        }
        .accessibilityIdentifier("trash.list")
        .navigationTitle("ゴミ箱")
        .navigationBarTitleDisplayMode(.inline)
        .alert("戻せませんでした", isPresented: Binding(get: { model.errorMessage != nil }, set: { if !$0 { model.errorMessage = nil } })) {
            Button("閉じる", role: .cancel) {}
        } message: { Text(model.errorMessage ?? "") }
        .onAppear { model.reload() }
    }
}

// MARK: - 衝突

@MainActor
final class ConflictsViewModel: ObservableObject {
    @Published private(set) var conflicts: [ItemConflictModel] = []
    @Published private(set) var loaded = false
    @Published var errorMessage: String?

    private let gateway: ItemCareGateway

    init(gateway: ItemCareGateway) { self.gateway = gateway }

    func reload() {
        conflicts = gateway.conflicts()
        loaded = true
    }

    func updatedText(_ side: ConflictSideModel) -> String {
        UpdatedByText.text(author: side.summary.authorMember, currentMemberId: gateway.currentMemberId, at: side.summary.updatedAt, pending: side.summary.isPending)
    }

    /// 2 つの内容で値が違う項目の名前(秘密の値そのものは出さない)。片方を開けなければ nil。
    static func differingFields(_ a: ConflictSideModel?, _ b: ConflictSideModel) -> [String]? {
        guard let da = a?.draft, let db = b.draft else { return nil }
        let fa = ItemDisplayFormatter.fields(da, revealSecrets: true)
        let fb = ItemDisplayFormatter.fields(db, revealSecrets: true)
        var titles: [String] = []
        if da.name != db.name { titles.append("名前") }
        for id in Array(Set(fa.map(\.id) + fb.map(\.id))).sorted() {
            let x = fa.first { $0.id == id }
            let y = fb.first { $0.id == id }
            if x?.rawValue != y?.rawValue, let title = (x ?? y)?.field.title { titles.append(title) }
        }
        return titles
    }

    func differenceText(_ conflict: ItemConflictModel, _ copy: ConflictSideModel) -> String? {
        guard conflict.original != nil else { return "元のアイテムは、削除されたか開けません。" }
        guard let titles = Self.differingFields(conflict.original, copy) else { return nil }
        return titles.isEmpty ? "内容は同じです。" : "違う項目: " + titles.joined(separator: "・")
    }

    func resolve(_ conflict: ItemConflictModel, copy: ConflictSideModel, choice: ConflictChoiceModel) {
        do {
            try gateway.resolveConflict(vaultId: conflict.vaultId, copyItemId: copy.id, choice: choice)
        } catch let e as ItemsGatewayError {
            errorMessage = e.message
        } catch {
            errorMessage = "選択を保存できませんでした"
        }
        reload()
    }
}

struct ConflictsView: View {
    @EnvironmentObject private var container: AppContainer

    var body: some View { ConflictsContent(model: ConflictsViewModel(gateway: ItemCareBackend.gateway(for: container))) }
}

struct ConflictsContent: View {
    @StateObject private var model: ConflictsViewModel

    init(model: ConflictsViewModel) { _model = StateObject(wrappedValue: model) }

    var body: some View {
        List {
            ForEach(model.conflicts) { c in
                ForEach(c.copies) { copy in
                    Section {
                        if let o = c.original { side(o, title: "先に保存された編集", id: "conflict.original.\(copy.id)") }
                        side(copy, title: "あとから届いた編集(写し)", id: "conflict.copy.\(copy.id)")
                        if let diff = model.differenceText(c, copy) {
                            Text(diff).font(.footnote).foregroundStyle(Theme.Palette.warning)
                                .accessibilityIdentifier("conflict.diff.\(copy.id)")
                        }
                        if c.original != nil {
                            Button("先に保存された編集を残す") { model.resolve(c, copy: copy, choice: .keepOriginal) }
                                .accessibilityIdentifier("conflict.keepOriginal.\(copy.id)")
                            Button("あとから届いた編集を残す") { model.resolve(c, copy: copy, choice: .keepCopy) }
                                .accessibilityIdentifier("conflict.keepCopy.\(copy.id)")
                        }
                        Button("両方を別々のアイテムとして残す") { model.resolve(c, copy: copy, choice: .keepBoth) }
                            .accessibilityIdentifier("conflict.keepBoth.\(copy.id)")
                    } header: {
                        Text(copy.summary.name)
                    } footer: {
                        Text("選ばなかったほうも、履歴に残ります。選んだ結果は、同期でほかの端末にも届きます。")
                    }
                }
            }
        }
        .overlay {
            if model.loaded && model.conflicts.isEmpty {
                ContentUnavailableView {
                    Label("選ぶものはありません", systemImage: Theme.Symbol.done)
                } description: {
                    Text("同じアイテムを 2 台で別々に編集すると、ここでどちらを残すかを選べます。")
                }
                .accessibilityIdentifier("conflicts.empty")
            }
        }
        .accessibilityIdentifier("conflicts.list")
        .navigationTitle("編集の衝突")
        .navigationBarTitleDisplayMode(.inline)
        .alert("操作できませんでした", isPresented: Binding(get: { model.errorMessage != nil }, set: { if !$0 { model.errorMessage = nil } })) {
            Button("閉じる", role: .cancel) {}
        } message: { Text(model.errorMessage ?? "") }
        .onAppear { model.reload() }
    }

    private func side(_ s: ConflictSideModel, title: String, id: String) -> some View {
        VStack(alignment: .leading, spacing: Theme.Spacing.xs) {
            Text(title).font(.subheadline.weight(.semibold))
            Text(model.updatedText(s)).font(.footnote).foregroundStyle(Theme.Palette.secondaryText)
            if let d = s.draft {
                // 秘密の値は伏せる(違いは下の「違う項目」で知らせる。中身は詳細の画面で見る)
                ForEach(ItemDisplayFormatter.fields(d, revealSecrets: false)) { f in
                    Text("\(f.field.title): \(f.displayText)").font(.footnote)
                }
            } else if let issue = s.summary.issue {
                Text(issue.message).font(.footnote).foregroundStyle(Theme.Palette.warning)
            }
        }
        .accessibilityElement(children: .combine)
        .accessibilityIdentifier(id)
    }
}

/// 一覧の上の入口(選択を待っている衝突があるときだけ)。
struct ConflictsEntry: View {
    let count: Int

    var body: some View {
        Label("編集の衝突が \(count) 件あります。どちらを残すか選んでください", systemImage: Theme.Symbol.failure)
            .foregroundStyle(Theme.Palette.warning)
            .accessibilityElement(children: .combine)
    }
}
