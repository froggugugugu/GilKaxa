import SwiftUI

/// T53: 作成・編集。`itemId == nil` は新規。保存先は既定で個人保管庫。
/// 新規は一覧から下のシートで開き、既存の編集は詳細から push で開く(Apple の標準アプリと同じ使い分け。2026-11-29 人間の決定)。
/// どちらも「キャンセル」/「保存」を上に置き、保存していない変更があれば破棄の確認を出す。
struct ItemEditView: View {
    @EnvironmentObject private var container: AppContainer
    let itemId: String?

    var body: some View {
        ItemEditContent(model: ItemEditViewModel(itemId: itemId, gateway: ItemsBackend.gateway(for: container)))
    }
}

struct ItemEditContent: View {
    @EnvironmentObject private var router: AppRouter
    @Environment(\.dismiss) private var dismiss
    @StateObject private var model: ItemEditViewModel
    @State private var confirmDelete = false
    @State private var confirmDiscard = false

    init(model: ItemEditViewModel) { _model = StateObject(wrappedValue: model) }

    var body: some View {
        Form {
            if model.isNew {
                Section {
                    Picker("種類", selection: $model.draft.kind) {
                        ForEach(ItemKind.allCases, id: \.self) { Text($0.title).tag($0) }
                    }
                    .pickerStyle(.segmented)
                    .accessibilityIdentifier("edit.kind")
                }
            }
            Section {
                TextField("名前", text: $model.draft.name).accessibilityIdentifier("edit.name")
                if model.draft.kind == .login {
                    TextField("ユーザー名", text: $model.draft.username)
                        .textInputAutocapitalization(.never).autocorrectionDisabled()
                        .accessibilityIdentifier("edit.username")
                    SecureField("パスワード", text: $model.draft.password).accessibilityIdentifier("edit.password")
                    TextField("URL(任意)", text: $model.draft.url)
                        .textInputAutocapitalization(.never).autocorrectionDisabled()
                        .accessibilityIdentifier("edit.url")
                    TextField("メモ(任意)", text: $model.draft.notes, axis: .vertical).accessibilityIdentifier("edit.notes")
                } else {
                    TextField("本文", text: $model.draft.body, axis: .vertical)
                        .lineLimit(4...12).accessibilityIdentifier("edit.body")
                }
            } footer: {
                Text("保存先: \(model.destinationName)")
            }
            if !model.errors.isEmpty {
                Section {
                    ForEach(Array(model.errors.enumerated()), id: \.offset) { _, e in
                        Label(e.message, systemImage: Theme.Symbol.failure).foregroundStyle(Theme.Palette.danger).font(.footnote)
                    }
                }
                .accessibilityIdentifier("edit.errors")
            }
            if let f = model.failure {
                Section { Text(f).foregroundStyle(Theme.Palette.danger).font(.footnote) }
                    .accessibilityIdentifier("edit.failure")
            }
            if !model.isNew {
                Section {
                    Button("削除", systemImage: "trash", role: .destructive) { confirmDelete = true }
                        .accessibilityIdentifier("edit.delete")
                }
            }
        }
        .navigationTitle(model.isNew ? "新しいアイテム" : "編集")
        .navigationBarTitleDisplayMode(.inline)
        // 戻るの代わりに「キャンセル」を置く(変更を確かめずに戻らせない)
        .navigationBarBackButtonHidden(true)
        .interactiveDismissDisabled(model.hasChanges)
        .toolbar {
            ToolbarItem(placement: .cancellationAction) {
                Button("キャンセル") { if model.hasChanges { confirmDiscard = true } else { dismiss() } }
                    .accessibilityIdentifier("edit.cancel")
            }
            ToolbarItem(placement: .confirmationAction) {
                Button("保存") { if model.save() { dismiss() } }
                    .disabled(!model.canSave)
                    .accessibilityIdentifier("edit.save")
            }
        }
        .confirmationDialog("変更を破棄しますか?", isPresented: $confirmDiscard, titleVisibility: .visible) {
            Button("変更を破棄", role: .destructive) { dismiss() }
                .accessibilityIdentifier("edit.discard.confirm")
            Button("編集を続ける", role: .cancel) {}
        } message: { Text("保存していない変更は失われます。") }
        .confirmationDialog("このアイテムを削除しますか?", isPresented: $confirmDelete, titleVisibility: .visible) {
            Button("削除", role: .destructive) { if model.delete() { router.popToRoot() } }
                .accessibilityIdentifier("edit.delete.confirm")
            Button("キャンセル", role: .cancel) {}
        } message: { Text("削除しても履歴には残ります。") }
        .onAppear { model.load() }
    }
}
