import SwiftUI

// 拡張の画面(T111)。色はシステムの意味のある色だけを使う(本体の Theme は拡張から見えない)。文言は docs/ui-glossary.md に合わせる。

struct AutoFillRootView: View {
    @ObservedObject var model: AutoFillViewModel
    let sites: [String]
    /// QuickType バーの候補から来たときの識別子(一覧から来たときは nil)。
    let recordId: String?
    /// 何を求められているか(パスワードか、ワンタイムコードか)。
    var kind: AutoFillKind = .password
    /// サイトがパスキーを求めているときの依頼(求めていなければ nil)。
    var passkey: PasskeyRequest?
    let onFill: (AutoFillOutput) -> Void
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
        if kind == .passkey, let passkey {
            // パスキーの候補から来た: 見つかればそのまま署名して返す。見つからなければそのサイトのパスキーの一覧を見せる
            if let value = await model.providePasskey(recordId: recordId, request: passkey) { onFill(value) }
        } else if let recordId {
            // 選ばれた 1 件が見つかればそのまま入力する。見つからなければ(削除された候補など)一覧を見せる
            if let value = await model.provide(recordId: recordId, sites: sites, kind: kind) { onFill(value) }
        } else {
            await model.unlock(sites: sites, kind: kind, passkey: passkey)
        }
    }

    @ViewBuilder private var content: some View {
        switch model.state {
        case .locked:
            ProgressView("\(BiometryWording.name) で解錠しています").accessibilityIdentifier("autofill.unlocking")
        case .retry:
            AutoFillMessageView(
                symbol: BiometryWording.symbol, title: "解錠できませんでした",
                message: "\(BiometryWording.name) が通りませんでした。もう一度試すか、GilKaxa のアプリを開いてパスワードで解錠してください。",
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
        case .confirmRegistration, .refused:
            EmptyView() // 登録の画面(PasskeyRegistrationView)だけが使う
        }
    }

    private var list: some View {
        List {
            if !model.filteredPasskeys.isEmpty {
                Section("このサイトのパスキー") { passkeyRows(model.filteredPasskeys) }
            }
            if kind == .passkey {
                if model.filteredPasskeys.isEmpty {
                    Text(model.passkeys.isEmpty ? "このサイトのパスキーがありません" : "一致するパスキーがありません")
                        .foregroundStyle(.secondary)
                        .accessibilityIdentifier("autofill.empty")
                }
            } else if model.filtered.isEmpty {
                Text(model.candidates.isEmpty ? (kind == .oneTimeCode ? "ワンタイムコードを設定したログインがありません" : "ログインがありません") : "一致するログインがありません")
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
            #if DEBUG
            if SpikeS4.isActive { SpikeS4Section(model: model) }
            #endif
        }
        #if os(macOS)
        .searchable(text: $model.query, prompt: "名前・ユーザー名・URL")
        #else
        .searchable(text: $model.query, placement: .navigationBarDrawer(displayMode: .always), prompt: "名前・ユーザー名・URL")
        #endif
    }

    private func passkeyRows(_ items: [PasskeyCandidateModel]) -> some View {
        ForEach(items) { c in
            Button {
                if let value = model.select(passkey: c) { onFill(value) }
            } label: {
                HStack(spacing: 12) {
                    Image(systemName: "person.badge.key.fill").foregroundStyle(.secondary).accessibilityHidden(true)
                    VStack(alignment: .leading, spacing: 4) {
                        Text(c.name).font(.body).foregroundStyle(.primary)
                        Text(c.username.isEmpty ? c.relyingParty : c.username).font(.footnote).foregroundStyle(.secondary)
                    }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .contentShape(Rectangle())
            }
            .accessibilityElement(children: .combine)
            .accessibilityIdentifier("autofill.passkey.\(c.recordId)")
        }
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

/// パスキーの登録(FR-017): 生体 → 保存の確認 → 承認されたら作る。断るときは理由を出す。
struct PasskeyRegistrationView: View {
    @ObservedObject var model: AutoFillViewModel
    let request: PasskeyRegistrationRequest
    let onDone: (AutoFillOutput) -> Void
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
        .task { await model.prepareRegistration(request) }
    }

    @ViewBuilder private var content: some View {
        switch model.state {
        case .locked, .list:
            ProgressView("\(BiometryWording.name) で解錠しています").accessibilityIdentifier("autofill.unlocking")
        case .retry:
            AutoFillMessageView(
                symbol: BiometryWording.symbol, title: "解錠できませんでした",
                message: "\(BiometryWording.name) が通りませんでした。もう一度試すか、GilKaxa のアプリを開いてパスワードで解錠してください。",
                actionTitle: "再試行", action: { Task { await model.prepareRegistration(request) } }
            )
        case .needsApp:
            AutoFillMessageView(
                symbol: "lock.fill", title: "GilKaxa を開いて解錠してください",
                message: "パスキーを保存する準備ができていません。GilKaxa のアプリを開いて解錠してから、もう一度お試しください。",
                actionTitle: nil, action: {}
            )
        case .confirmRegistration:
            confirm
        case .refused(.alreadyRegistered):
            AutoFillMessageView(
                symbol: "person.badge.key.fill", title: "このサイトのパスキーは保存済みです",
                message: "\(request.relyingParty) のパスキーは、すでに GilKaxa に保存されています。新しく作りません。",
                actionTitle: "閉じる", action: onCancel
            )
        case .refused(.unsupportedAlgorithm):
            AutoFillMessageView(
                symbol: "exclamationmark.triangle.fill", title: "このサイトのパスキーは保存できません",
                message: "\(request.relyingParty) が求める方式に、GilKaxa は対応していません。",
                actionTitle: "閉じる", action: onCancel
            )
        case .refused(.failed):
            AutoFillMessageView(
                symbol: "exclamationmark.triangle.fill", title: "パスキーを保存できませんでした",
                message: "パスキーは作られていません。GilKaxa のアプリを開いて解錠してから、もう一度お試しください。",
                actionTitle: "閉じる", action: onCancel
            )
        }
    }

    private var confirm: some View {
        VStack(spacing: 16) {
            Image(systemName: "person.badge.key.fill").font(.largeTitle).foregroundStyle(.secondary).accessibilityHidden(true)
            Text("パスキーを保存しますか?").font(.headline).multilineTextAlignment(.center)
            VStack(spacing: 4) {
                Text(request.relyingParty).font(.body).accessibilityIdentifier("autofill.passkey.site")
                if !request.userName.isEmpty {
                    Text(request.userName).font(.subheadline).foregroundStyle(.secondary).accessibilityIdentifier("autofill.passkey.user")
                }
            }
            Text("個人保管庫に保存します。次に GilKaxa のアプリを開いて解錠すると、一覧に出て同期されます。")
                .font(.subheadline).foregroundStyle(.secondary).multilineTextAlignment(.center)
            Button("保存") {
                if let value = model.confirmRegistration() { onDone(value) }
            }
            .buttonStyle(.borderedProminent)
            .accessibilityIdentifier("autofill.passkey.save")
        }
        .padding(24)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }
}

/// 設定アプリで GilKaxa を自動入力に選んだ直後の案内。
struct AutoFillConfiguredView: View {
    let onDone: () -> Void

    #if os(macOS)
    private static let message = "ログイン画面で候補を選ぶと、Touch ID の後に入力されます。候補は、GilKaxa のアプリを開いて解錠すると更新されます。"
    #else
    private static let message = "ログイン画面でキーボードの上の候補を選ぶと、Face ID の後に入力されます。候補は、GilKaxa のアプリを開いて解錠すると更新されます。"
    #endif

    var body: some View {
        NavigationStack {
            AutoFillMessageView(
                symbol: "checkmark.circle.fill", title: "自動入力を使えます",
                message: Self.message,
                actionTitle: "閉じる", action: onDone
            )
            .navigationTitle("GilKaxa")
            .navigationBarTitleDisplayMode(.inline)
        }
    }
}

#if DEBUG
/// S-4 の計測値(`docs/spikes/S-4.md`)。計測用の置き場があるあいだだけ一覧の下に出す。件数・時間・メモリだけで、秘密は出ない。
private struct SpikeS4Section: View {
    @ObservedObject var model: AutoFillViewModel
    @State private var rows: [(String, String)] = []

    var body: some View {
        Section {
            ForEach(rows, id: \.0) { row in
                VStack(alignment: .leading, spacing: 2) {
                    Text(row.0).font(.caption).foregroundStyle(.secondary)
                    Text(row.1).font(.footnote.monospacedDigit())
                }
            }
            Button("測り直す(検索を含む)") { measure() }
        } header: {
            Text("S-4 計測(合成のログイン)")
        } footer: {
            Text("計測用の合成データを表示しています。GilKaxa のアプリを普通に開くと、実データに戻ります。")
        }
        .task { measure() }
    }

    /// 検索の絞り込み(全件に対する 1 回)の時間を足して、表示を更新する。
    private func measure() {
        let recorder = SpikeS4.Recorder.shared
        let before = model.query
        model.query = "site 1999 hanako"
        let hits = recorder.time("検索の絞り込み(全件に 1 回)") { model.filtered.count }
        model.query = before
        recorder.set("検索の一致", "\(hits) 件")
        recorder.memory("検索の後")
        rows = recorder.snapshot
    }
}
#endif
