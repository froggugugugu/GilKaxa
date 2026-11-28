import SwiftUI

/// 管理者の「復元の宣言」(T75)。確認コードをサーバーの `gilkaxad restore` の出力と見比べて入力し、
/// 確認項目をすべてチェックしてから宣言する。どちらかが欠けると宣言のボタンは押せない。
struct RestoreDeclarationView: View {
    @StateObject private var model: RestoreDeclarationViewModel
    @FocusState private var codeFocused: Bool

    init(gateway: AdminGateway) {
        _model = StateObject(wrappedValue: RestoreDeclarationViewModel(gateway: gateway))
    }

    var body: some View {
        Group {
            switch model.phase {
            case .idle, .loading:
                ProgressView("確認コードを計算しています").frame(maxWidth: .infinity, maxHeight: .infinity)
            case .unavailable(let e):
                unavailable(e)
            case .ready:
                if let draft = model.draft { form(draft) }
            case .declared(let outcome):
                done(outcome)
            }
        }
        .background(Theme.Palette.groupedBackground)
        .navigationTitle("復元の宣言")
        .navigationBarTitleDisplayMode(.inline)
        .task { if model.phase == .idle { await model.prepare() } }
    }

    // MARK: 準備できなかった

    private func unavailable(_ e: AdminFailure) -> some View {
        VStack(spacing: Theme.Spacing.m) {
            Image(systemName: e.isSecurityWarning ? "exclamationmark.octagon.fill" : "info.circle")
                .font(.system(size: 48))
                .foregroundStyle(e.isSecurityWarning ? Theme.Palette.danger : Theme.Palette.secondaryText)
                .accessibilityHidden(true)
            Text(e.message).multilineTextAlignment(.center)
                .accessibilityIdentifier(AdminID.restoreUnavailable)
            Button("もう一度確認する") { Task { await model.prepare() } }
                .buttonStyle(.bordered)
                .accessibilityIdentifier(AdminID.restoreRetry)
        }
        .padding(Theme.Spacing.m)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }

    // MARK: 宣言のフォーム

    private func form(_ draft: RestoreDraftInfo) -> some View {
        List {
            Section {
                Text("サーバーが復元されました。あなたが復元しましたか。")
                    .font(.headline)
                Text("自分で復元した覚えがないときは、宣言しないでください。手順書の「調べる」手順に進みます。")
                    .font(.footnote).foregroundStyle(Theme.Palette.secondaryText)
            }

            Section {
                ConfirmCodeDisplay(code: draft.confirmCode)
                    .listRowBackground(Color.clear)
            } header: {
                Text("1. 確認コード")
            } footer: {
                Text("サーバーで `gilkaxad restore` を実行したときの出力の「確認コード」と、1 文字ずつ見比べてください。大文字・小文字とハイフンの違いは無視されます。")
            }

            Section {
                TextField("サーバーの出力の確認コードを入力", text: Binding(get: { model.codeInput }, set: { model.setCodeInput($0) }))
                    .font(.system(.title3, design: .monospaced))
                    .textInputAutocapitalization(.characters)
                    .autocorrectionDisabled()
                    .keyboardType(.asciiCapable)
                    .focused($codeFocused)
                    .submitLabel(.done)
                    .accessibilityIdentifier(AdminID.restoreCodeInput)
            } header: {
                Text("サーバーの出力の確認コード")
            } footer: {
                Text("画面の確認コードを写さず、サーバーの出力を見て入力してください。")
            }

            Section("失われる範囲") {
                lossRow(draft.loss)
                if draft.alreadyDeclared {
                    Label("この復元の宣言はすでに登録されています。もう一度宣言すると置き換えます。", systemImage: "info.circle")
                        .font(.footnote)
                }
            }

            Section {
                ForEach(draft.checklist) { item in
                    Toggle(isOn: Binding(get: { model.checkedItemIds.contains(item.id) }, set: { model.setChecked(item.id, $0) })) {
                        VStack(alignment: .leading, spacing: Theme.Spacing.xs) {
                            Text(item.title).font(.headline)
                            Text(item.detail).font(.footnote).foregroundStyle(Theme.Palette.secondaryText)
                        }
                    }
                    .toggleStyle(CheckboxToggleStyle())
                    .accessibilityIdentifier(AdminID.restoreCheck(item.id))
                }
            } header: {
                Text("2. 確認項目(\(draft.checklist.count) 件)")
            } footer: {
                Text("復元で巻き戻る管理操作です。アプリは自動ではやり直しません。読んだら、すべてにチェックしてください。")
            }

            if let e = model.error {
                Section {
                    Label(e.message, systemImage: e.isSecurityWarning ? "exclamationmark.octagon.fill" : "exclamationmark.triangle")
                        .foregroundStyle(Theme.Palette.danger)
                        .accessibilityIdentifier(AdminID.restoreError)
                }
            }

            Section {
                Button {
                    codeFocused = false
                    Task { await model.declare() }
                } label: {
                    HStack {
                        Spacer()
                        if model.busy { ProgressView() } else { Text("復元を宣言する").bold() }
                        Spacer()
                    }
                }
                .disabled(!model.canDeclare)
                .accessibilityIdentifier(AdminID.restoreDeclare)
            } footer: {
                Text(declareHint)
            }
        }
        .scrollDismissesKeyboard(.interactively)
    }

    private var declareHint: String {
        var missing: [String] = []
        if !model.codeComplete { missing.append("確認コード(16 文字)の入力") }
        if !model.allChecked { missing.append("確認項目のチェック") }
        return missing.isEmpty ? "宣言すると、管理者の署名で登録され、この端末も1回同期します。" : "あと必要なもの: " + missing.joined(separator: "、")
    }

    @ViewBuilder private func lossRow(_ loss: RestoreLossInfo) -> some View {
        switch loss.sameLineage {
        case .some(true):
            if let n = loss.changesAfterRestorePoint {
                Text("復元点より後にこの端末が見ていた変更: \(n) 件(この端末の位置 \(loss.localCursor) / 復元点 \(loss.headSeq))")
            }
        case .some(false):
            Text("この端末が居たのとは別の系統のバックアップに戻されました。サーバーの内容を取り直します(復元点 \(loss.headSeq))。")
        case .none:
            Text("この端末の位置を比べられません(復元点 \(loss.headSeq))。")
        }
    }
}

/// 確認コードを大きく出す。4 文字ずつ 2 行 × 2 組(読み間違いを減らす。大きな文字サイズでも折り返さない)。
private struct ConfirmCodeDisplay: View {
    let code: String

    private var groups: [String] { code.split(separator: "-").map(String.init) }

    var body: some View {
        let g = groups
        VStack(spacing: Theme.Spacing.s) {
            if g.count == 4 {
                HStack(spacing: Theme.Spacing.m) { cell(g[0]); cell(g[1]) }
                HStack(spacing: Theme.Spacing.m) { cell(g[2]); cell(g[3]) }
            } else {
                cell(code)
            }
        }
        .frame(maxWidth: .infinity)
        .padding(.vertical, Theme.Spacing.m)
        .background(Theme.Palette.surface, in: RoundedRectangle(cornerRadius: 12))
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("確認コード " + code.filter { $0 != "-" }.map(String.init).joined(separator: " "))
        .accessibilityIdentifier(AdminID.restoreCode)
    }

    private func cell(_ s: String) -> some View {
        Text(s)
            .font(.system(size: 34, weight: .bold, design: .monospaced))
            .minimumScaleFactor(0.5)
            .lineLimit(1)
            .foregroundStyle(Theme.Palette.primaryText)
    }
}

/// 確認項目用のチェックボックス表示。
private struct CheckboxToggleStyle: ToggleStyle {
    func makeBody(configuration: Configuration) -> some View {
        Button {
            configuration.isOn.toggle()
        } label: {
            HStack(alignment: .top, spacing: Theme.Spacing.m) {
                Image(systemName: configuration.isOn ? "checkmark.square.fill" : "square")
                    .font(.title3)
                    .foregroundStyle(configuration.isOn ? Theme.Palette.accent : Theme.Palette.secondaryText)
                configuration.label
                Spacer(minLength: 0)
            }
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(.isToggle)
        .accessibilityValue(configuration.isOn ? "チェック済み" : "未チェック")
    }
}

private extension RestoreDeclarationView {
    func done(_ outcome: RestoreOutcome) -> some View {
        VStack(spacing: Theme.Spacing.m) {
            Image(systemName: "checkmark.seal.fill").font(.system(size: 56)).foregroundStyle(Theme.Palette.accent)
                .accessibilityHidden(true)
            Text("復元を宣言しました").font(.title2.bold())
                .accessibilityIdentifier(AdminID.restoreDone)
            Text("宣言時刻: " + outcome.declaredAt.formatted(date: .abbreviated, time: .standard))
                .font(.footnote).foregroundStyle(Theme.Palette.secondaryText)
            Text(outcome.syncedThisDevice ? "この端末も同期して、宣言を受け入れました。" : "この端末の同期は、次の同期で行われます。")
            Text("家族の端末は、次の同期で自動的に宣言を受け入れて同期を再開します。確認項目で読んだ管理操作(端末の無効化など)のやり直しを忘れずに行ってください。")
                .font(.footnote).foregroundStyle(Theme.Palette.secondaryText)
        }
        .multilineTextAlignment(.center)
        .padding(Theme.Spacing.m)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }
}
