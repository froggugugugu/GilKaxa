import SwiftUI

/// T53: 閲覧(誰がいつ更新したかを表示する。FR-006)。
struct ItemDetailView: View {
    @EnvironmentObject private var container: AppContainer
    let itemId: String

    var body: some View {
        ItemDetailContent(model: ItemDetailViewModel(itemId: itemId, gateway: ItemsBackend.gateway(for: container), copier: ItemsBackend.copier))
    }
}

struct ItemDetailContent: View {
    @EnvironmentObject private var router: AppRouter
    @Environment(\.openURL) private var openURL
    @StateObject private var model: ItemDetailViewModel
    @State private var confirmDelete = false
    @State private var showHistory = false
    @State private var showRestore = false

    init(model: ItemDetailViewModel) { _model = StateObject(wrappedValue: model) }

    var body: some View {
        Group {
            if let d = model.detail {
                content(d)
            } else if model.loaded {
                ContentUnavailableView("アイテムが見つかりません", systemImage: "questionmark.folder")
                    .accessibilityIdentifier("detail.notFound")
            } else {
                ProgressView()
            }
        }
        .navigationTitle(model.detail?.summary.name ?? "詳細")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            // パスキーは編集できない(秘密鍵は画面に来ない。名前を変えるより、サイトで登録し直す)
            if let d = model.detail, d.summary.kind != .passkey {
                ToolbarItem(placement: .topBarTrailing) {
                    Button("編集") { router.push(.itemEdit(id: model.itemId)) }
                        .accessibilityIdentifier("detail.edit")
                }
            }
        }
        .alert("操作できませんでした", isPresented: Binding(get: { model.errorMessage != nil }, set: { if !$0 { model.errorMessage = nil } })) {
            Button("閉じる", role: .cancel) {}
        } message: { Text(model.errorMessage ?? "") }
        .confirmationDialog("このアイテムを削除しますか?", isPresented: $confirmDelete, titleVisibility: .visible) {
            Button("削除", role: .destructive) {
                if model.delete() { router.closeDetail() }
            }
            .accessibilityIdentifier("detail.delete.confirm")
            Button("キャンセル", role: .cancel) {}
        } message: {
            Text(model.detail?.summary.kind == .passkey
                ? "削除しても履歴には残ります。サイトの設定でも、このパスキーを削除してください。"
                : "削除しても履歴には残ります。")
        }
        .sheet(isPresented: $showHistory) {
            NavigationStack { ItemHistoryView(model: model) }.macSheetSize()
        }
        .sheet(isPresented: $showRestore, onDismiss: { model.reload() }) {
            NavigationStack { RestoreMarkedListContent(model: RestoreResolveViewModel(gateway: model.gatewayForRestore)) }.macSheetSize()
        }
        .onAppear { model.reload() }
    }

    @ViewBuilder
    private func content(_ d: ItemDetailModel) -> some View {
        List {
            if d.summary.integrityWarning {
                Section {
                    Label("これより新しい版は検証に失敗したため使っていません。改ざんやすり替えの疑いがあります。表示しているのは、検証に通った直近の版です。", systemImage: Theme.Symbol.securityWarning)
                        .foregroundStyle(Theme.Palette.danger).font(.footnote)
                        .accessibilityIdentifier("detail.integrityWarning")
                }
            }
            if d.summary.restoreMarked {
                Section {
                    Button { showRestore = true } label: {
                        Label("サーバーの復元前の版が残っています。選んでください", systemImage: "clock.arrow.circlepath")
                    }
                    .accessibilityIdentifier("detail.restoreMarked")
                }
            }
            if let issue = d.summary.issue, d.draft == nil {
                Section {
                    Label(issue.message, systemImage: Theme.Symbol.failure)
                        .font(.footnote).foregroundStyle(Theme.Palette.warning)
                        .accessibilityElement(children: .combine)
                        .accessibilityIdentifier("detail.issue")
                }
            }
            Section {
                LabeledContent("名前", value: d.summary.name).accessibilityIdentifier("detail.name")
                LabeledContent("種類", value: d.summary.kind.title)
                ForEach(model.fields) { f in
                    FieldRow(field: f, copied: model.copiedField == f.field) { model.copy(f) }
                }
                if model.totpCode(at: Date()) != nil {
                    // 1 秒ごとに描き直す(コードと残り秒数は Kotlin が時刻から計算する)
                    TimelineView(.periodic(from: .now, by: 1)) { context in
                        if let c = model.totpCode(at: context.date) {
                            TotpRow(code: c, copied: model.copiedTotp) { model.copyTotp(at: Date()) }
                        }
                    }
                }
            } footer: {
                if let t = model.updatedByText {
                    Text(t).accessibilityIdentifier("detail.updatedBy")
                }
            }
            if let url = model.websiteURL {
                Section {
                    Button("ウェブサイトを開く", systemImage: Theme.Symbol.openWebsite) { openURL(url) }
                        .accessibilityHint(url.host() ?? "")
                        .accessibilityIdentifier("detail.openWebsite")
                }
            }
            ItemVaultSection(summary: d.summary) { router.closeDetail() }
            ItemTagsSection(itemId: d.summary.itemId, gateway: model.gatewayForRestore) { model.reload() }
            if model.fields.contains(where: \.isSecret) {
                Section {
                    Button(model.revealSecrets ? "秘密を伏せる" : "秘密を表示する",
                           systemImage: model.revealSecrets ? "eye.slash" : "eye") { model.toggleReveal() }
                        .accessibilityIdentifier("detail.reveal")
                }
            }
            Section {
                Button("履歴を見る", systemImage: "clock") { model.loadHistory(); showHistory = true }
                    .accessibilityIdentifier("detail.history")
                Button("削除", systemImage: "trash", role: .destructive) { confirmDelete = true }
                    .accessibilityIdentifier("detail.delete")
            }
        }
    }
}

private struct FieldRow: View {
    let field: ItemFieldModel
    let copied: Bool
    let onCopy: () -> Void

    var body: some View {
        HStack {
            VStack(alignment: .leading, spacing: Theme.Spacing.xs) {
                Text(field.field.title).font(.footnote).foregroundStyle(Theme.Palette.secondaryText)
                Text(field.displayText)
                    .font(field.isSecret ? .body.monospaced() : .body)
                    .foregroundStyle(Theme.Palette.primaryText)
                    .textSelection(.disabled)
                    .accessibilityIdentifier("detail.field.\(field.field.rawValue)")
            }
            Spacer(minLength: 0)
            Button(action: onCopy) {
                Image(systemName: copied ? "checkmark" : "doc.on.doc")
                    .frame(minWidth: 44, minHeight: 44)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.borderless)
            .accessibilityLabel("\(field.field.title)をコピー")
            .accessibilityIdentifier("detail.copy.\(field.field.rawValue)")
        }
    }
}

/// ワンタイムコードの行。コードと、切り替わるまでの残り秒数を出す。
private struct TotpRow: View {
    let code: TotpCodeModel
    let copied: Bool
    let onCopy: () -> Void

    var body: some View {
        HStack {
            VStack(alignment: .leading, spacing: Theme.Spacing.xs) {
                Text("ワンタイムコード").font(.footnote).foregroundStyle(Theme.Palette.secondaryText)
                Text(code.displayText)
                    .font(.title3.monospacedDigit().weight(.semibold))
                    .foregroundStyle(Theme.Palette.primaryText)
                    .textSelection(.disabled)
                    .accessibilityLabel(code.code.map(String.init).joined(separator: " "))
                    .accessibilityIdentifier("detail.totp.code")
            }
            Spacer(minLength: 0)
            Text("あと \(code.secondsRemaining) 秒")
                .font(.footnote.monospacedDigit())
                .foregroundStyle(code.secondsRemaining <= 5 ? Theme.Palette.warning : Theme.Palette.secondaryText)
                .accessibilityIdentifier("detail.totp.remaining")
            Button(action: onCopy) {
                Image(systemName: copied ? "checkmark" : "doc.on.doc")
                    .frame(minWidth: 44, minHeight: 44)
                    .contentShape(Rectangle())
            }
            .buttonStyle(.borderless)
            .accessibilityLabel("ワンタイムコードをコピー")
            .accessibilityIdentifier("detail.copy.totp")
        }
    }
}

/// 履歴(上書きされた版の取り出し。FR-008)。
struct ItemHistoryView: View {
    @ObservedObject var model: ItemDetailViewModel
    @Environment(\.dismiss) private var dismiss
    @State private var restoring: ItemVersionModel?

    var body: some View {
        List {
            ForEach(model.history) { v in
                VStack(alignment: .leading, spacing: Theme.Spacing.s) {
                    HStack {
                        // 行の識別子は見出しに付ける(行の入れ物に付けると、中のボタンの識別子が見えなくなる)
                        Text("版 \(v.version)").font(.subheadline.weight(.semibold))
                            .accessibilityIdentifier("history.row.\(v.version)")
                        if v.deleted { Text("削除").font(.caption).foregroundStyle(Theme.Palette.danger) }
                        if v.resealed { Text("鍵の作り直し(内容は同じ)").font(.caption).foregroundStyle(Theme.Palette.secondaryText) }
                        Spacer()
                    }
                    Text(model.updatedByText(for: v)).font(.footnote).foregroundStyle(Theme.Palette.secondaryText)
                    if let issue = v.issue {
                        Text(issue.message).font(.footnote).foregroundStyle(Theme.Palette.warning)
                    }
                    if let d = v.draft {
                        ForEach(ItemDisplayFormatter.fields(d, revealSecrets: false)) { f in
                            Text("\(f.field.title): \(f.displayText)").font(.footnote)
                        }
                    }
                    if v.draft != nil, !v.resealed, v.id != model.history.first?.id {
                        Button("この版を新しい版として保存") { restoring = v }
                            .font(.subheadline)
                            .frame(minHeight: 44)
                            .accessibilityIdentifier("history.restore.\(v.version)")
                    }
                }
            }
        }
        .navigationTitle("履歴")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar { ToolbarItem(placement: .cancellationAction) { Button("閉じる") { dismiss() } } }
        .alert("この版を新しい版として保存しますか?", isPresented: Binding(get: { restoring != nil }, set: { if !$0 { restoring = nil } }), presenting: restoring) { v in
            Button("保存") { _ = model.restore(v); restoring = nil }
                .accessibilityIdentifier("history.restore.confirm")
            Button("キャンセル", role: .cancel) { restoring = nil }
        } message: { _ in
            Text("いまの内容も履歴に残ります。")
        }
    }
}
