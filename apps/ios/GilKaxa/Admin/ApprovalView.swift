import SwiftUI

/// メンバーの承認。対象の公開鍵の指紋(単語列)を出し、「本人の画面と同じ単語か」を管理者が確かめてから承認する。
struct ApprovalView: View {
    @StateObject var model: ApprovalViewModel
    let onFinished: () -> Void
    @Environment(\.dismiss) private var dismiss

    init(model: ApprovalViewModel, onFinished: @escaping () -> Void) {
        _model = StateObject(wrappedValue: model)
        self.onFinished = onFinished
    }

    var body: some View {
        List {
            Section {
                Text("\(model.member.displayName) さんの端末にも、同じ単語の列が出ています。本人と会って(または通話で)、1 語ずつ読み合わせてください。").font(.body)
            }
            Section("公開鍵の指紋(\(model.member.fingerprintWords.count) 語)") {
                WordGrid(words: model.member.fingerprintWords)
                    .accessibilityElement(children: .ignore)
                    .accessibilityLabel(model.member.fingerprintWords.joined(separator: "、"))
                    .accessibilityIdentifier(AdminID.approvalWords)
            }
            if let e = model.error {
                Section {
                    Label(e.message, systemImage: e.isSecurityWarning ? Theme.Symbol.securityWarning : Theme.Symbol.failure)
                        .foregroundStyle(Theme.Palette.danger)
                        .accessibilityIdentifier(e.isSecurityWarning ? AdminID.approvalWarning : AdminID.approvalError)
                    if model.stale {
                        Button("戻って一覧を更新する") { onFinished(); dismiss() }
                    }
                }
            }
            if model.approved {
                Section {
                    Label("承認しました", systemImage: Theme.Symbol.verified).font(.headline)
                        .accessibilityIdentifier(AdminID.approvalDone)
                    Button("一覧に戻る") { onFinished(); dismiss() }
                }
            } else {
                Section {
                    Toggle("本人の画面と同じ単語です", isOn: $model.confirmedMatch)
                        .disabled(model.stale || model.busy)
                        .accessibilityIdentifier(AdminID.approvalMatch)
                    Button {
                        Task { await model.approve() }
                    } label: {
                        HStack {
                            Spacer()
                            if model.busy { ProgressView() } else { Text("このメンバーを承認する").bold() }
                            Spacer()
                        }
                    }
                    .accessibilityLabel("このメンバーを承認する")
                    .disabled(!model.canApprove)
                    .accessibilityIdentifier(AdminID.approvalApprove)
                } footer: {
                    Text("1 語でも違うときは承認しないでください。公開鍵がすり替えられている可能性があります。")
                }
            }
        }
        .navigationTitle("メンバーの承認")
        .navigationBarTitleDisplayMode(.inline)
    }
}

/// 単語列を読みやすく並べる(2 列。大きな文字サイズでは 1 語ずつ折り返す)。
private struct WordGrid: View {
    let words: [String]

    var body: some View {
        LazyVGrid(columns: [GridItem(.adaptive(minimum: 110), spacing: Theme.Spacing.s)], alignment: .leading, spacing: Theme.Spacing.s) {
            ForEach(Array(words.enumerated()), id: \.offset) { i, w in
                HStack(spacing: Theme.Spacing.xs) {
                    Text("\(i + 1)").font(.caption2).foregroundStyle(Theme.Palette.secondaryText)
                    Text(w).font(.system(.title3, design: .monospaced).bold())
                }
            }
        }
        .padding(.vertical, Theme.Spacing.xs)
    }
}
