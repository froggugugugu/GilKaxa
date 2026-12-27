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
                        ForEach(ItemKind.creatable, id: \.self) { Text($0.title).tag($0) }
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
                } else if model.draft.kind == .creditCard {
                    TextField("カード番号", text: $model.draft.cardNumber)
                        // textContentType(.creditCardNumber) は付けない(iOS が自分の自動入力へカードの保存を勧めるため)
                        .keyboardType(.numbersAndPunctuation).autocorrectionDisabled()
                        .accessibilityIdentifier("edit.cardNumber")
                    TextField("有効期限(月/年。任意)", text: $model.draft.cardExpiry)
                        .keyboardType(.numbersAndPunctuation).autocorrectionDisabled()
                        .accessibilityIdentifier("edit.cardExpiry")
                    TextField("名義(任意)", text: $model.draft.cardHolder)
                        .textInputAutocapitalization(.characters).autocorrectionDisabled()
                        .accessibilityIdentifier("edit.cardHolder")
                    // 伏せ字の欄(SecureField)にしない。iOS がログインのパスワードとみなし、保存のあとに
                    // 「パスワードを保存しますか?」を出して iOS のパスワードアプリへ写そうとするため(textContentType では止まらない)。
                    // 編集中はカード番号も見えているので、伏せるのは詳細画面だけにする
                    TextField("セキュリティコード(任意)", text: $model.draft.cardCode)
                        .keyboardType(.numbersAndPunctuation).autocorrectionDisabled()
                        .accessibilityIdentifier("edit.cardCode")
                    TextField("メモ(任意)", text: $model.draft.notes, axis: .vertical).accessibilityIdentifier("edit.notes")
                } else {
                    TextField("本文", text: $model.draft.body, axis: .vertical)
                        .lineLimit(4...12).accessibilityIdentifier("edit.body")
                }
            } footer: {
                VStack(alignment: .leading, spacing: Theme.Spacing.xs) {
                    if model.draft.cardNumberLooksMistyped {
                        Label("カード番号に入力の誤りがあるかもしれません。確かめてください(このまま保存もできます)", systemImage: Theme.Symbol.failure)
                            .foregroundStyle(Theme.Palette.warning)
                            .accessibilityElement(children: .ignore)
                            .accessibilityLabel("カード番号に入力の誤りがあるかもしれません。確かめてください(このまま保存もできます)")
                            .accessibilityIdentifier("edit.cardNumberWarning")
                    }
                    Text("保存先: \(model.destinationName)")
                }
            }
            if model.draft.kind == .login {
                Section {
                    TextField("設定キー、または otpauth:// の文字列", text: $model.draft.totp, axis: .vertical)
                        .textInputAutocapitalization(.never).autocorrectionDisabled()
                        .accessibilityIdentifier("edit.totp")
                } header: {
                    Text("ワンタイムコード(任意)")
                } footer: {
                    Text("サイトの 2 段階認証の設定で表示される設定キー(英数字)を入れると、ここでコードを作れます。")
                }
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
            Button("削除", role: .destructive) { if model.delete() { router.closeAfterDelete() } }
                .accessibilityIdentifier("edit.delete.confirm")
            Button("キャンセル", role: .cancel) {}
        } message: { Text("削除しても履歴には残ります。") }
        .onAppear { model.load() }
    }
}
