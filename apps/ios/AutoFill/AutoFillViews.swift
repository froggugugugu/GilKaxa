import SwiftUI

// 拡張の画面(T111)。色はシステムの意味のある色だけを使う(本体の Theme は拡張から見えない)。文言は docs/ui-glossary.md に合わせる。

struct AutoFillRootView: View {
    @ObservedObject var model: AutoFillViewModel
    let sites: [String]
    /// QuickType バーの候補から来たときの識別子(一覧から来たときは nil)。
    let recordId: String?
    let onFill: (AutoFillValue) -> Void
    let onCancel: () -> Void

    var body: some View {
        NavigationStack {
            content
                .navigationTitle("GilKaxa")
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .cancellationAction) {
                        Button("キャンセル", action: onCancel).accessibilityIdentifier("autofill.cancel")
                    }
                }
        }
        .task { await start() }
    }

    private func start() async {
        if let recordId {
            // 選ばれた 1 件が見つかればそのまま入力する。見つからなければ(削除された候補など)一覧を見せる
            if let value = await model.provide(recordId: recordId, sites: sites) { onFill(value) }
        } else {
            await model.unlock(sites: sites)
        }
    }

    @ViewBuilder private var content: some View {
        switch model.state {
        case .locked:
            ProgressView("Face ID で解錠しています").accessibilityIdentifier("autofill.unlocking")
        case .retry:
            AutoFillMessageView(
                symbol: "faceid", title: "解錠できませんでした",
                message: "Face ID が通りませんでした。もう一度試すか、GilKaxa のアプリを開いてパスワードで解錠してください。",
                actionTitle: "再試行", action: { Task { await start() } }
            )
        case .needsApp:
            AutoFillMessageView(
                symbol: "lock.fill", title: "GilKaxa を開いて解錠してください",
                message: "自動入力の準備ができていません。GilKaxa のアプリを開いて解錠してから、もう一度お試しください。",
                actionTitle: nil, action: {}
            )
        case .list:
            list
        }
    }

    private var list: some View {
        List {
            if model.filtered.isEmpty {
                Text(model.candidates.isEmpty ? "ログインがありません" : "一致するログインがありません")
                    .foregroundStyle(.secondary)
                    .accessibilityIdentifier("autofill.empty")
            }
            if !model.matching.isEmpty {
                Section("このサイトのログイン") { rows(model.matching) }
            }
            if !model.others.isEmpty {
                Section(model.matching.isEmpty ? "すべてのログイン" : "そのほかのログイン") { rows(model.others) }
            }
            Section {} footer: {
                Text(model.syncNote).accessibilityIdentifier("autofill.syncNote")
            }
        }
        .searchable(text: $model.query, placement: .navigationBarDrawer(displayMode: .always), prompt: "名前・ユーザー名・URL")
    }

    private func rows(_ items: [AutoFillCandidateModel]) -> some View {
        ForEach(items) { c in
            Button {
                if let value = model.select(c) { onFill(value) }
            } label: {
                VStack(alignment: .leading, spacing: 4) {
                    Text(c.name).font(.body).foregroundStyle(.primary)
                    Text(c.username.isEmpty ? c.url : c.username).font(.footnote).foregroundStyle(.secondary)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .contentShape(Rectangle())
            }
            .accessibilityIdentifier("autofill.row.\(c.itemId)")
        }
    }
}

struct AutoFillMessageView: View {
    let symbol: String
    let title: String
    let message: String
    let actionTitle: String?
    let action: () -> Void

    var body: some View {
        VStack(spacing: 16) {
            Image(systemName: symbol).font(.largeTitle).foregroundStyle(.secondary).accessibilityHidden(true)
            Text(title).font(.headline).multilineTextAlignment(.center)
            Text(message).font(.subheadline).foregroundStyle(.secondary).multilineTextAlignment(.center)
            if let actionTitle {
                Button(actionTitle, action: action).buttonStyle(.borderedProminent).accessibilityIdentifier("autofill.retry")
            }
        }
        .padding(24)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }
}

/// 設定アプリで GilKaxa を自動入力に選んだ直後の案内。
struct AutoFillConfiguredView: View {
    let onDone: () -> Void

    var body: some View {
        NavigationStack {
            AutoFillMessageView(
                symbol: "checkmark.circle.fill", title: "自動入力を使えます",
                message: "ログイン画面でキーボードの上の候補を選ぶと、Face ID の後に入力されます。候補は、GilKaxa のアプリを開いて解錠すると更新されます。",
                actionTitle: "閉じる", action: onDone
            )
            .navigationTitle("GilKaxa")
            .navigationBarTitleDisplayMode(.inline)
        }
    }
}
