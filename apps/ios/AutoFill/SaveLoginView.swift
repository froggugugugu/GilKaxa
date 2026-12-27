#if os(iOS)
import SwiftUI

/// ログインの保存の確認(FR-047)。生体の後に、Kotlin が決めた形(新規・更新・選ぶ)で出す。承認するまで書かない。パスワードは画面に出さない。
struct SaveLoginView: View {
    @ObservedObject var model: SaveLoginViewModel
    let request: SaveLoginRequestModel
    let onSaved: () -> Void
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
        .task { await model.prepare(request) }
    }

    @ViewBuilder private var content: some View {
        switch model.state {
        case .locked:
            ProgressView("\(BiometryWording.name) で解錠しています").accessibilityIdentifier("autofill.unlocking")
        case .retry:
            AutoFillMessageView(
                symbol: BiometryWording.symbol, title: "解錠できませんでした",
                message: "\(BiometryWording.name) が通りませんでした。もう一度試すか、GilKaxa のアプリを開いてパスワードで解錠してください。",
                actionTitle: "再試行", action: { Task { await model.prepare(request) } }
            )
        case .needsApp:
            AutoFillMessageView(
                symbol: "lock.fill", title: "GilKaxa を開いて解錠してください",
                message: "ログインを保存する準備ができていません。GilKaxa のアプリを開いて解錠してから、もう一度お試しください。",
                actionTitle: nil, action: {}
            )
        case .alreadySaved:
            AutoFillMessageView(
                symbol: "checkmark.circle.fill", title: "このログインは保存済みです",
                message: "同じユーザー名とパスワードが、すでに GilKaxa に保存されています。",
                actionTitle: "閉じる", action: onSaved
            )
        case .invalid:
            AutoFillMessageView(
                symbol: "exclamationmark.triangle.fill", title: "このログインは保存できません",
                message: "サイトかパスワードを読み取れませんでした。GilKaxa のアプリから追加してください。",
                actionTitle: "閉じる", action: onCancel
            )
        case .failed:
            AutoFillMessageView(
                symbol: "exclamationmark.triangle.fill", title: "ログインを保存できませんでした",
                message: "保存されていません。GilKaxa のアプリを開いて解錠してから、もう一度お試しください。",
                actionTitle: "閉じる", action: onCancel
            )
        case .confirm(let plan):
            confirm(plan)
        }
    }

    @ViewBuilder private func confirm(_ plan: SaveLoginPlanModel) -> some View {
        Form {
            switch plan {
            case .new(let new):
                Section {
                    summary(name: new.name, username: new.username, url: new.url)
                    if new.sameNameExists { sameNameNote }
                } header: {
                    Text("ログインを保存しますか?")
                } footer: { Text(Self.inboxNote) }
                Section { saveNewButton(title: "保存", prominent: true) }
            case .update(let target):
                Section {
                    summary(name: target.name, username: target.username, url: target.url)
                } header: {
                    Text("パスワードを更新しますか?")
                } footer: { Text("変わるのはパスワードだけです。前のパスワードは履歴に残ります。" + Self.inboxNote) }
                Section { updateButton(target, title: "パスワードを更新", prominent: true) }
            case .choose(let new, let targets):
                Section {
                    ForEach(targets) { target in
                        updateButton(target, title: target.username.isEmpty ? target.name : "\(target.name)(\(target.username))", prominent: false)
                    }
                } header: {
                    Text("どのログインのパスワードを更新しますか?")
                } footer: { Text("変わるのはパスワードだけです。前のパスワードは履歴に残ります。") }
                Section {
                    summary(name: new.name, username: new.username, url: new.url)
                    if new.sameNameExists { sameNameNote }
                    saveNewButton(title: "新しいログインとして保存", prominent: false)
                } header: {
                    Text("または、新しく保存する")
                } footer: { Text(Self.inboxNote) }
            case .alreadySaved, .invalid, .unavailable:
                EmptyView() // ここへは来ない(モデルが別の状態にする)
            }
        }
        .accessibilityIdentifier("autofill.save.confirm")
    }

    private static let inboxNote = "個人保管庫に保存します。次に GilKaxa のアプリを開いて解錠すると、一覧に出て同期されます。"

    private var sameNameNote: some View {
        Text("同じ名前のアイテムがすでにあります。別のアイテムとして保存されます。")
            .font(.footnote).foregroundStyle(.secondary)
            .accessibilityIdentifier("autofill.save.sameName")
    }

    @ViewBuilder private func summary(name: String, username: String, url: String) -> some View {
        LabeledContent("名前", value: name).accessibilityIdentifier("autofill.save.name")
        if !username.isEmpty { LabeledContent("ユーザー名", value: username).accessibilityIdentifier("autofill.save.user") }
        if !url.isEmpty { LabeledContent("サイト", value: url).accessibilityIdentifier("autofill.save.site") }
    }

    @ViewBuilder private func saveNewButton(title: String, prominent: Bool) -> some View {
        let button = Button { if model.saveNew() { onSaved() } } label: { Text(title).frame(maxWidth: .infinity, minHeight: 44) }
            .accessibilityIdentifier("autofill.save.new")
        if prominent { button.buttonStyle(.borderedProminent) } else { button }
    }

    @ViewBuilder private func updateButton(_ target: SaveLoginTargetModel, title: String, prominent: Bool) -> some View {
        let button = Button { if model.update(target) { onSaved() } } label: { Text(title).frame(maxWidth: .infinity, minHeight: 44) }
            .accessibilityIdentifier("autofill.save.update.\(target.recordId)")
        if prominent { button.buttonStyle(.borderedProminent) } else { button }
    }
}
#endif
