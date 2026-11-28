import Foundation

/// 巻き戻しの疑いの理由(`RestoreRejectReason` の写し)。
enum RollbackKind: String, Equatable, CaseIterable {
    case headSeqRegress = "HEAD_SEQ_REGRESS"
    case serverIdMismatch = "SERVER_ID_MISMATCH"
    case restoreIdMismatch = "RESTORE_ID_MISMATCH"
    case badSignature = "BAD_SIGNATURE"
    case declarationReplayed = "DECLARATION_REPLAYED"
    case declaredAtInFuture = "DECLARED_AT_IN_FUTURE"
    case olderThanDeclared = "OLDER_THAN_DECLARED"
}

/// 同期の状態(`gkx.sync.SyncStatus` の写し。Kotlin の各 case は Swift に出ないので `SyncStatusParser` が写す)。
enum SyncState: Equatable {
    case neverSynced
    case syncing
    case idle(lastSyncedAt: Date)
    case incomplete(lastSyncedAt: Date, rejected: Int, deferred: Int)
    case offline(reason: String)
    case awaitingApproval
    case memberDisabled
    /// `serverIsTooOld == true` が「サーバーの更新が必要」(FR-013)、false が「アプリの更新が必要」。
    case updateRequired(serverIsTooOld: Bool, serverProto: Int, minProto: Int)
    case tlsPinMismatch
    case authFailed(code: String)
    case rollbackSuspected(kind: RollbackKind, reason: String)
    case restorePending
    case failed(message: String)
}

/// Kotlin の `SyncStatus` の文字列表現(`toString()`)から写す暫定の読み取り(case を Swift から見分ける口が無いため)。
/// 例: `Idle(lastSyncedAtMillis=1700000000000)` / `NeverSynced` / `UpdateRequired(kind=SERVER, serverProto=3, minProto=1)`。
/// 読めない形は `.failed` にする(誤って「同期済み」と出さない)。
enum SyncStatusParser {
    static func parse(_ text: String) -> SyncState {
        let name: String
        let args: String
        if let open = text.firstIndex(of: "("), text.hasSuffix(")") {
            name = String(text[..<open])
            args = String(text[text.index(after: open)..<text.index(before: text.endIndex)])
        } else {
            name = text
            args = ""
        }
        func int(_ key: String) -> Int? { value(key, in: args).flatMap { Int($0) } }
        func date(_ key: String) -> Date? {
            value(key, in: args).flatMap { Int64($0) }.map { Date(timeIntervalSince1970: TimeInterval($0) / 1000) }
        }
        switch name {
        case "NeverSynced": return .neverSynced
        case "Syncing": return .syncing
        case "AwaitingApproval": return .awaitingApproval
        case "MemberDisabled": return .memberDisabled
        case "TlsPinMismatch": return .tlsPinMismatch
        case "RestorePending": return .restorePending
        case "Idle":
            if let d = date("lastSyncedAtMillis") { return .idle(lastSyncedAt: d) }
        case "Incomplete":
            if let d = date("lastSyncedAtMillis"), let r = int("rejected"), let df = int("deferred") {
                return .incomplete(lastSyncedAt: d, rejected: r, deferred: df)
            }
        case "Offline":
            return .offline(reason: value("reason", in: args, last: true) ?? "")
        case "UpdateRequired":
            if let kind = value("kind", in: args), let sp = int("serverProto"), let mp = int("minProto") {
                return .updateRequired(serverIsTooOld: kind == "SERVER", serverProto: sp, minProto: mp)
            }
        case "AuthFailed":
            return .authFailed(code: value("code", in: args, last: true) ?? "")
        case "RollbackSuspected":
            // reason は自由な文字列(カンマを含みうる)なので、末尾の `, kind=` を区切りにする。
            let kindText = args.range(of: ", kind=", options: .backwards).map { String(args[$0.upperBound...]) }
            let reasonText: String = {
                guard let r = args.range(of: ", kind=", options: .backwards) else { return value("reason", in: args, last: true) ?? "" }
                let head = String(args[..<r.lowerBound])
                return head.hasPrefix("reason=") ? String(head.dropFirst("reason=".count)) : head
            }()
            // kind の既定は HEAD_SEQ_REGRESS(Kotlin 側の既定値と同じ)。
            return .rollbackSuspected(kind: kindText.flatMap(RollbackKind.init(rawValue:)) ?? .headSeqRegress, reason: reasonText)
        case "Failed":
            return .failed(message: value("message", in: args, last: true) ?? "")
        default: break
        }
        return .failed(message: "unknown_status")
    }

    /// `key=value` の value(次の `, 英字=` まで)。`last` なら残り全部(自由な文字列用)。
    private static func value(_ key: String, in args: String, last: Bool = false) -> String? {
        guard let r = args.range(of: key + "=") else { return nil }
        let rest = String(args[r.upperBound...])
        if last { return rest }
        if let comma = rest.range(of: ", ") { return String(rest[..<comma.lowerBound]) }
        return rest
    }
}

// MARK: - 表示(文言)

enum SyncTone: Equatable {
    /// 正常。
    case ok
    /// 進行中・待ち。
    case info
    /// 注意(オフライン・一部未送信・待ち)。
    case warning
    /// 止まっている・要対応。
    case error
}

/// 状態ごとの文言。バーは `barText`、詳細画面は `title` と `message`。
struct SyncPresentation: Equatable {
    let tone: SyncTone
    let symbol: String
    let barText: String
    let title: String
    let message: String
    /// 「今すぐ同期」を出すか(自動の再試行で直らない状態や同期中は出さない)。
    let canSyncNow: Bool

    static func make(_ s: SyncState, now: Date = Date(), calendar: Calendar = .current) -> SyncPresentation {
        func time(_ d: Date) -> String {
            let f = DateFormatter()
            f.locale = Locale(identifier: "ja_JP")
            f.timeZone = calendar.timeZone
            f.dateStyle = .medium
            f.timeStyle = .short
            return f.string(from: d)
        }
        switch s {
        case .neverSynced:
            return .init(tone: .info, symbol: "arrow.triangle.2.circlepath", barText: "未同期", title: "まだ同期していません",
                         message: "サーバーとの同期はこれからです。同期が終わるまでも、この端末に保存した内容は使えます。", canSyncNow: true)
        case .syncing:
            return .init(tone: .info, symbol: "arrow.triangle.2.circlepath", barText: "同期中…", title: "同期しています",
                         message: "サーバーと変更をやり取りしています。", canSyncNow: false)
        case .idle(let last):
            return .init(tone: .ok, symbol: "checkmark.circle", barText: "同期済み", title: "同期済み",
                         message: "最後の同期: \(time(last))。送れていない変更はありません。", canSyncNow: true)
        case .incomplete(let last, let rejected, let deferred):
            var parts: [String] = []
            if rejected > 0 { parts.append("サーバーに拒否された変更が \(rejected) 件(再送か破棄を選べます)") }
            if deferred > 0 { parts.append("次回に回した変更が \(deferred) 件") }
            return .init(tone: .warning, symbol: "exclamationmark.triangle", barText: "一部が未送信", title: "一部の変更が送れていません",
                         message: "最後の同期: \(time(last))。" + parts.joined(separator: "、") + "。", canSyncNow: true)
        case .offline:
            return .init(tone: .warning, symbol: "wifi.slash", barText: "オフライン — オフラインでも使えます", title: "オフライン",
                         message: "サーバーに接続できません。オフラインでも使えます。閲覧も編集もこの端末で続けられ、接続が戻ると変更が自動で送られます。", canSyncNow: true)
        case .awaitingApproval:
            return .init(tone: .warning, symbol: "hourglass", barText: "承認待ち", title: "管理者の承認を待っています",
                         message: "この端末はまだ承認されていません。変更はこの端末に残り、承認後の同期で送られます。管理者に承認を依頼してください。", canSyncNow: true)
        case .memberDisabled:
            return .init(tone: .error, symbol: "person.fill.xmark", barText: "無効化されています", title: "この端末は無効化されています",
                         message: "管理者がこの端末(メンバー)を無効にしました。変更は端末に残りますが、再び有効になるまで同期されません。", canSyncNow: true)
        case .updateRequired(let serverIsTooOld, let serverProto, let minProto):
            if serverIsTooOld {
                return .init(tone: .error, symbol: "exclamationmark.octagon", barText: "サーバーの更新が必要", title: "サーバーの更新が必要です",
                             message: "このアプリはサーバーより新しい通信規約を使っています(サーバー: \(serverProto))。サーバーを更新してください。同期は止まっていますが、端末内の閲覧・編集は続けられます。", canSyncNow: true)
            }
            return .init(tone: .error, symbol: "exclamationmark.octagon", barText: "アプリの更新が必要", title: "アプリの更新が必要です",
                         message: "サーバーはこのアプリより新しい通信規約(\(minProto) 以上)を求めています。アプリを更新してください。同期は止まっていますが、端末内の閲覧・編集は続けられます。", canSyncNow: true)
        case .tlsPinMismatch:
            return .init(tone: .error, symbol: "lock.trianglebadge.exclamationmark", barText: "接続先の指紋が一致しません", title: "接続先の指紋が一致しません",
                         message: "サーバーの証明書の指紋が、導入時に固定したものと違うため、通信を止めました。なりすましの可能性があります。管理者に確認してください(自動では再試行しません)。", canSyncNow: false)
        case .authFailed(let code):
            return .init(tone: .error, symbol: "key.slash", barText: "認証に失敗しました", title: "認証に失敗しました",
                         message: "サーバーがこの端末の署名を受け付けませんでした(\(code))。端末の時刻が大きくずれていないか確認し、直らなければ管理者に連絡してください。", canSyncNow: true)
        case .rollbackSuspected(let kind, _):
            return .init(tone: .error, symbol: "arrow.uturn.backward.circle", barText: "巻き戻しの疑い", title: "サーバーの巻き戻しの疑い",
                         message: rollbackMessage(kind) + " 同期は止めています(何も適用・送信していません)。端末内の閲覧・編集は続けられます。", canSyncNow: false)
        case .restorePending:
            return .init(tone: .warning, symbol: "clock.arrow.circlepath", barText: "復元の確認待ち", title: "サーバーの復元の確認待ち",
                         message: "サーバーが復元されたようです。管理者の復元の宣言が登録されるまで同期を止めています。閲覧・編集は続けられ、変更はこの端末に溜まります。", canSyncNow: true)
        case .failed:
            return .init(tone: .error, symbol: "xmark.octagon", barText: "同期に失敗しました", title: "同期に失敗しました",
                         message: "予期しないエラーで同期できませんでした。しばらくしてからやり直し、直らなければ管理者に連絡してください。", canSyncNow: true)
        }
    }

    static func rollbackMessage(_ kind: RollbackKind) -> String {
        switch kind {
        case .headSeqRegress: return "サーバーの記録が、この端末の知っている位置より前に戻っています。管理者の宣言のない巻き戻しです。"
        case .serverIdMismatch: return "復元の宣言が、この端末が導入時に固定したサーバーのものではありません。"
        case .restoreIdMismatch: return "復元の宣言が、いまのサーバーの復元と一致しません。"
        case .badSignature: return "復元の宣言の署名が正しくありません。"
        case .declarationReplayed: return "復元の宣言が、すでに使われたものの再利用です。"
        case .declaredAtInFuture: return "復元の宣言の時刻が未来になっています。"
        case .olderThanDeclared: return "サーバーの状態が、宣言された復元点より古くなっています。"
        }
    }
}
