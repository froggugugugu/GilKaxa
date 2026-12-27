import SwiftUI

/// 復元の印の解消(最小実装。本格版は T75)。印の付いたアイテムごとに「現在の版のままにする」/「復元前の版を新しい版として送る」を選ぶ。
struct RestoreMarkedListContent: View {
    @StateObject private var model: RestoreResolveViewModel
    @Environment(\.dismiss) private var dismiss
    @State private var keeping: RestoreMarkedModel?

    init(model: RestoreResolveViewModel) { _model = StateObject(wrappedValue: model) }

    var body: some View {
        List {
            ForEach(model.items) { m in
                Section {
                    Text("現在の版: " + (m.current?.name ?? "なし(削除済み)")).font(.subheadline)
                    ForEach(model.versions(for: m.itemId).filter(\.marked)) { p in
                        VStack(alignment: .leading, spacing: Theme.Spacing.xs) {
                            Text("復元前の版 \(p.version.version)").font(.subheadline.weight(.semibold))
                            Text(UpdatedByText.text(author: p.version.authorMember, currentMemberId: model.currentMemberId, at: p.version.updatedAt, pending: false))
                                .font(.footnote).foregroundStyle(Theme.Palette.secondaryText)
                            Button(p.version.deleted ? "削除として保存" : "この版を新しい版として保存") { model.restore(orphanId: p.orphanId) }
                                .font(.subheadline)
                                .frame(minHeight: 44)
                                .accessibilityIdentifier("restore.send.\(p.orphanId)")
                        }
                    }
                    Button("現在の版を残す") { keeping = m }
                        .accessibilityIdentifier("restore.keep.\(m.itemId)")
                } header: { Text(m.current?.name ?? m.itemId) }
            }
        }
        .overlay {
            if model.items.isEmpty {
                ContentUnavailableView("確認が必要なアイテムはありません", systemImage: Theme.Symbol.done)
                    .accessibilityIdentifier("restore.empty")
            }
        }
        .navigationTitle("復元前の版")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar { ToolbarItem(placement: .cancellationAction) { Button("閉じる") { dismiss() } } }
        .confirmationDialog("復元前の版を消しますか?", isPresented: Binding(get: { keeping != nil }, set: { if !$0 { keeping = nil } }), titleVisibility: .visible, presenting: keeping) { m in
            Button("復元前の版を消す", role: .destructive) { model.keepCurrent(itemId: m.itemId); keeping = nil }
                .accessibilityIdentifier("restore.keep.confirm")
            Button("キャンセル", role: .cancel) { keeping = nil }
        } message: { _ in Text("復元前の版は端末から消え、元に戻せません。") }
        .alert("操作できませんでした", isPresented: Binding(get: { model.errorMessage != nil }, set: { if !$0 { model.errorMessage = nil } })) {
            Button("閉じる", role: .cancel) {}
        } message: { Text(model.errorMessage ?? "") }
        .onAppear { model.reload() }
    }
}
