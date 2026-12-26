import SwiftUI

// タグ(FR-026)。タグの正規形・木・検索は Kotlin(`TagPath` / `ItemSearchIndex`)が決め、ここは写して出すだけ。

/// タグの木の 1 つの節(Kotlin の `TagNode` の写し)。`path` は正規形(例 `銀行/メイン`)、`count` はそのタグかその下のタグが付いたアイテムの数。
struct TagNodeModel: Identifiable, Equatable {
    let path: String
    let name: String
    let depth: Int
    let count: Int
    var children: [TagNodeModel] = []
    var id: String { path }

    /// 木を、上から順の 1 列に並べる(字下げは `depth`)。
    static func flatten(_ nodes: [TagNodeModel]) -> [TagNodeModel] {
        nodes.flatMap { [$0] + flatten($0.children) }
    }
}

/// タグの付け替え。入力はそのまま Kotlin へ渡し、正規形へそろえるのは Kotlin(保存の後に読み直した値を出す)。
@MainActor
final class TagEditViewModel: ObservableObject {
    @Published private(set) var tags: [String]
    @Published var input = ""
    @Published var errorMessage: String?

    let itemId: String
    private let gateway: ItemsGateway
    private let original: [String]
    private let known: [String]

    init(itemId: String, gateway: ItemsGateway) {
        self.itemId = itemId
        self.gateway = gateway
        original = gateway.tags(itemId: itemId)
        tags = original
        known = gateway.allTags()
    }

    var hasChanges: Bool { tags != original || !pendingInput.isEmpty }
    private var pendingInput: String { input.trimmingCharacters(in: .whitespacesAndNewlines) }

    /// 入力の候補: すでに使われているタグのうち、入力を含み、まだ付けていないもの(最大 6 件)。
    var suggestions: [String] {
        let q = pendingInput
        return Array(known.filter { !tags.contains($0) && (q.isEmpty || $0.localizedCaseInsensitiveContains(q)) }.prefix(6))
    }

    func add(_ tag: String? = nil) {
        let t = (tag ?? input).trimmingCharacters(in: .whitespacesAndNewlines)
        input = ""
        guard !t.isEmpty, !tags.contains(t) else { return }
        tags.append(t)
    }

    func remove(_ tag: String) { tags.removeAll { $0 == tag } }

    /// 保存する。入力欄に残っている文字もタグとして足す。
    func save() -> Bool {
        if !pendingInput.isEmpty { add() }
        do {
            try gateway.setTags(itemId: itemId, tags: tags)
            return true
        } catch let e as ItemsGatewayError {
            errorMessage = e == .failed ? "このタグは保存できません。「/」で区切った短い名前にしてください。" : e.message
        } catch {
            errorMessage = "保存できませんでした"
        }
        return false
    }
}

struct TagEditView: View {
    @StateObject private var model: TagEditViewModel
    @Environment(\.dismiss) private var dismiss

    init(model: TagEditViewModel) { _model = StateObject(wrappedValue: model) }

    var body: some View {
        Form {
            Section {
                ForEach(model.tags, id: \.self) { tag in
                    HStack {
                        Label(tag, systemImage: "tag")
                        Spacer(minLength: 0)
                        Button("外す", systemImage: "minus.circle") { model.remove(tag) }
                            .labelStyle(.iconOnly)
                            .buttonStyle(.borderless)
                            .accessibilityLabel("\(tag) を外す")
                            .accessibilityIdentifier("tags.remove.\(tag)")
                    }
                }
                HStack {
                    TextField("タグを追加(例: 銀行/メイン)", text: $model.input)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                        .onSubmit { model.add() }
                        .accessibilityIdentifier("tags.input")
                    Button("追加") { model.add() }
                        .buttonStyle(.borderless)
                        .disabled(model.input.trimmingCharacters(in: .whitespaces).isEmpty)
                        .accessibilityIdentifier("tags.add")
                }
            } footer: {
                Text("「/」で区切ると、タグを階層にできます(例: 銀行/メイン)。タグはアイテムの中身と一緒に暗号化されます。")
            }
            if !model.suggestions.isEmpty {
                Section("使っているタグ") {
                    ForEach(model.suggestions, id: \.self) { tag in
                        Button { model.add(tag) } label: { Label(tag, systemImage: "tag") }
                            .accessibilityIdentifier("tags.suggestion.\(tag)")
                    }
                }
            }
        }
        .navigationTitle("タグ")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .cancellationAction) { Button("キャンセル") { dismiss() }.accessibilityIdentifier("tags.cancel") }
            ToolbarItem(placement: .confirmationAction) {
                Button("保存") { if model.save() { dismiss() } }
                    .disabled(!model.hasChanges)
                    .accessibilityIdentifier("tags.save")
            }
        }
        .alert("保存できませんでした", isPresented: Binding(get: { model.errorMessage != nil }, set: { if !$0 { model.errorMessage = nil } })) {
            Button("閉じる", role: .cancel) {}
        } message: { Text(model.errorMessage ?? "") }
    }
}

/// 詳細の「タグ」の節。どの種類のアイテムでも(パスキーも)付け替えられる。
struct ItemTagsSection: View {
    let itemId: String
    let gateway: ItemsGateway
    /// 付け替えた後に呼ぶ(詳細を読み直す)。
    let onChanged: () -> Void
    @State private var tags: [String] = []
    @State private var editing = false

    var body: some View {
        Section("タグ") {
            if tags.isEmpty {
                Text("タグなし").foregroundStyle(Theme.Palette.secondaryText)
                    .accessibilityIdentifier("detail.tags.none")
            } else {
                ForEach(tags, id: \.self) { tag in
                    Label(tag, systemImage: "tag").accessibilityIdentifier("detail.tag.\(tag)")
                }
            }
            // sheet は行に付ける(Section に付けると出ない)
            Button("タグを編集", systemImage: "tag") { editing = true }
                .accessibilityIdentifier("detail.tags.edit")
                .onAppear { tags = gateway.tags(itemId: itemId) }
                .sheet(isPresented: $editing, onDismiss: { tags = gateway.tags(itemId: itemId); onChanged() }) {
                    NavigationStack { TagEditView(model: TagEditViewModel(itemId: itemId, gateway: gateway)) }.macSheetSize()
                }
        }
    }
}

/// タグの木(Mac の左のペイン用)。同期の状態が変わるたびに読み直す。
@MainActor
final class TagTreeViewModel: ObservableObject {
    @Published private(set) var tree: [TagNodeModel] = []

    private let gateway: ItemsGateway
    private let source: SyncStatusSource?
    private var token: SyncWatchToken?

    init(gateway: ItemsGateway, source: SyncStatusSource? = nil) {
        self.gateway = gateway
        self.source = source
    }

    func reload() {
        let now = gateway.tagTree()
        if now != tree { tree = now }
    }

    func start() {
        reload()
        guard token == nil, let source else { return }
        token = source.watch { [weak self] _ in self?.reload() }
    }

    func stop() {
        token?.cancel()
        token = nil
    }
}
