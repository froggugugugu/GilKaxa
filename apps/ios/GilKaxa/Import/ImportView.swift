import SwiftUI

/// 取り込みの確認画面(FR-027)。「N 件を個人保管庫へ取り込む」と、まとめた件数・取り込まないものと理由を見せる。
struct ImportView: View {
    @StateObject private var model: ImportViewModel
    @Environment(\.dismiss) private var dismiss

    init(model: ImportViewModel) { _model = StateObject(wrappedValue: model) }

    var body: some View {
        NavigationStack {
            content
                .navigationTitle("取り込み")
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .cancellationAction) {
                        Button(closeTitle) { dismiss() }.accessibilityIdentifier("import.cancel")
                    }
                    if case .confirm(let p) = model.state, p.importCount > 0 {
                        ToolbarItem(placement: .confirmationAction) {
                            Button("取り込む") { model.approve() }.accessibilityIdentifier("import.approve")
                        }
                    }
                }
        }
        .task { await model.start() }
        .interactiveDismissDisabled()
    }

    private var closeTitle: String {
        if case .confirm = model.state { return "キャンセル" }
        return "閉じる"
    }

    @ViewBuilder private var content: some View {
        switch model.state {
        case .loading:
            ProgressView("取り込み元から受け取っています").accessibilityIdentifier("import.loading")
        case .confirm(let p):
            List {
                Section {
                    Text(p.importCount > 0 ? "\(p.importCount) 件を個人保管庫へ取り込みます" : "新しく取り込むものはありません")
                        .font(.headline)
                        .accessibilityIdentifier("import.summary")
                } footer: {
                    Text(p.sourceName.isEmpty ? "受け取った件数: \(p.inputCount)" : "取り込み元: \(p.sourceName)(受け取った件数: \(p.inputCount))")
                }
                if p.hasNotes { notes(p) }
                #if DEBUG
                if !model.diagnostics.isEmpty {
                    Section("受け取ったデータの形(確認用)") {
                        ForEach(Array(model.diagnostics.enumerated()), id: \.offset) { _, line in
                            Text(line).font(.footnote.monospaced())
                        }
                    }
                    .accessibilityIdentifier("import.diagnostics")
                }
                #endif
            }
        case .done(let count):
            ContentUnavailableView {
                Label("\(count) 件を取り込みました", systemImage: Theme.Symbol.done)
            } description: {
                Text("取り込んだアイテムは個人保管庫にあります。ほかの端末へは同期で届きます。")
            }
            .accessibilityIdentifier("import.done")
        case .failed(let message):
            ContentUnavailableView {
                Label("取り込めませんでした", systemImage: Theme.Symbol.failure)
            } description: {
                Text(message)
            }
            .accessibilityIdentifier("import.failed")
        }
    }

    @ViewBuilder private func notes(_ p: ImportPreview) -> some View {
        if p.mergedCount > 0 || p.alreadyPresentCount > 0 {
            Section("重複") {
                if p.mergedCount > 0 {
                    row("同じサイト・同じユーザー名を 1 件にまとめました", "\(p.mergedCount) 件", id: "import.merged")
                    if p.mergedWithDifferentPasswords > 0 {
                        warning("パスワードが違うものが \(p.mergedWithDifferentPasswords) 組ありました。新しい方を残します。古い方が要るなら、取り込み元で確かめてください。")
                    }
                }
                if p.alreadyPresentCount > 0 {
                    row("すでに保管庫にあるので取り込みません", "\(p.alreadyPresentCount) 件", id: "import.alreadyPresent")
                    if p.alreadyPresentWithDifferentPasswords > 0 {
                        warning("そのうち \(p.alreadyPresentWithDifferentPasswords) 件は、保管庫とパスワードが違います。保管庫の値は変えません。")
                    }
                }
            }
        }
        if !p.passkeyLabels.isEmpty {
            Section {
                ForEach(Array(p.passkeyLabels.enumerated()), id: \.offset) { _, label in Text(label) }
            } header: {
                Text("パスキー(\(p.passkeyLabels.count) 件)は取り込みません")
            } footer: {
                Text("パスキーは、それぞれのサイトの設定で GilKaxa に登録し直してください。")
            }
            .accessibilityIdentifier("import.passkeys")
        }
        if p.unsupportedCount > 0 || !p.invalidLabels.isEmpty || p.emptyCount > 0 {
            Section("取り込まないもの") {
                if p.unsupportedCount > 0 {
                    row("対応していない種類(\(p.unsupportedKinds.joined(separator: "、")))", "\(p.unsupportedCount) 件", id: "import.unsupported")
                }
                if !p.invalidLabels.isEmpty {
                    row("値を読めなかったもの", "\(p.invalidLabels.count) 件", id: "import.invalid")
                    ForEach(Array(p.invalidLabels.prefix(20).enumerated()), id: \.offset) { _, label in
                        Text(label).font(.footnote).foregroundStyle(Theme.Palette.secondaryText)
                    }
                }
                if p.emptyCount > 0 { row("中身が空のもの", "\(p.emptyCount) 件", id: "import.empty") }
            }
        }
    }

    private func row(_ title: String, _ value: String, id: String) -> some View {
        LabeledContent(title, value: value).accessibilityIdentifier(id)
    }

    private func warning(_ text: String) -> some View {
        Label(text, systemImage: Theme.Symbol.failure)
            .font(.footnote)
            .foregroundStyle(Theme.Palette.warning)
            .accessibilityElement(children: .ignore)
            .accessibilityLabel(text)
    }
}
