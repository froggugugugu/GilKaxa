import Foundation

/// 巻き戻しの疑いの理由(`RestoreRejectReason` の写し。値は `RestoreRejectReason.wire`)。
enum RollbackKind: String, Equatable, CaseIterable {
    case headSeqRegress = "head_seq_regress"
    case serverIdMismatch = "server_id_mismatch"
    case restoreIdMismatch = "restore_id_mismatch"
    case badSignature = "bad_signature"
    case declarationReplayed = "declaration_replayed"
    case declaredAtInFuture = "declared_at_in_future"
    case olderThanDeclared = "older_than_declared"
}

/// 同期の状態(Kotlin の `SyncStatusInfo` の写し。変換は `SyncStatusViewModel.swift` の `SyncState(kotlin:)`)。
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
    /// この端末が管理者に無効化された(401 `device_revoked`)。自動の同期は止まり、再試行しても直らない。
    case deviceRevoked
    case rollbackSuspected(kind: RollbackKind, reason: String)
    case restorePending
    case failed(message: String)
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
            return .init(tone: .ok, symbol: Theme.Symbol.done, barText: "同期済み", title: "同期済み",
                         message: "最後の同期: \(time(last))。送れていない変更はありません。", canSyncNow: true)
        case .incomplete(let last, let rejected, let deferred):
            var parts: [String] = []
            if rejected > 0 { parts.append("サーバーに拒否された変更が \(rejected) 件(再送か破棄を選べます)") }
            if deferred > 0 { parts.append("次回に回した変更が \(deferred) 件") }
            return .init(tone: .warning, symbol: Theme.Symbol.failure, barText: "一部が未送信", title: "一部の変更が送れていません",
                         message: "最後の同期: \(time(last))。" + parts.joined(separator: "、") + "。", canSyncNow: true)
        case .offline:
            return .init(tone: .warning, symbol: "wifi.slash", barText: "オフライン — オフラインでも使えます", title: "オフライン",
                         message: "サーバーに接続できません。オフラインでも使えます。閲覧も編集もこの端末で続けられ、接続が戻ると変更が自動で送られます。", canSyncNow: true)
        case .awaitingApproval:
            return .init(tone: .warning, symbol: "hourglass", barText: "承認待ち", title: "管理者の承認を待っています",
                         message: "この端末はまだ承認されていません。変更はこの端末に残り、承認後の同期で送られます。管理者に承認を依頼してください。", canSyncNow: true)
        case .memberDisabled:
            return .init(tone: .error, symbol: Theme.Symbol.memberDisabled, barText: "メンバーが無効です", title: "このメンバーは無効にされています",
                         message: "管理者があなた(このメンバー)を無効にしました。変更は端末に残りますが、再び有効になるまで同期されません。", canSyncNow: true)
        case .updateRequired(let serverIsTooOld, let serverProto, let minProto):
            if serverIsTooOld {
                return .init(tone: .error, symbol: Theme.Symbol.failure, barText: "サーバーの更新が必要", title: "サーバーの更新が必要です",
                             message: "このアプリはサーバーより新しい通信規約を使っています(サーバー: \(serverProto))。サーバーを更新してください。同期は止まっていますが、端末内の閲覧・編集は続けられます。", canSyncNow: true)
            }
            return .init(tone: .error, symbol: Theme.Symbol.failure, barText: "アプリの更新が必要", title: "アプリの更新が必要です",
                         message: "サーバーはこのアプリより新しい通信規約(\(minProto) 以上)を求めています。アプリを更新してください。同期は止まっていますが、端末内の閲覧・編集は続けられます。", canSyncNow: true)
        case .tlsPinMismatch:
            return .init(tone: .error, symbol: "lock.trianglebadge.exclamationmark", barText: "接続先の指紋が一致しません", title: "接続先の指紋が一致しません",
                         message: "サーバーの証明書の指紋が、導入時に固定したものと違うため、通信を止めました。なりすましの可能性があります。管理者に確認してください(自動では再試行しません)。", canSyncNow: false)
        case .authFailed(let code):
            return .init(tone: .error, symbol: "person.badge.key", barText: "認証に失敗しました", title: "認証に失敗しました",
                         message: "サーバーがこの端末の署名を受け付けませんでした(\(code))。端末の時刻が大きくずれていないか確認し、直らなければ管理者に連絡してください。", canSyncNow: true)
        case .deviceRevoked:
            return .init(tone: .error, symbol: Theme.Symbol.deviceRevoked, barText: "この端末は無効化されました", title: "この端末は無効化されました",
                         message: "この端末は管理者によって無効化されました。管理者に連絡して、再度招待を受けてください。端末に保存した内容は閲覧できますが、変更はサーバーに送られません。", canSyncNow: false)
        case .rollbackSuspected(let kind, _):
            return .init(tone: .error, symbol: "arrow.uturn.backward.circle", barText: "巻き戻しの疑い", title: "サーバーの巻き戻しの疑い",
                         message: rollbackMessage(kind) + " 同期は止めています(何も適用・送信していません)。端末内の閲覧・編集は続けられます。", canSyncNow: false)
        case .restorePending:
            return .init(tone: .warning, symbol: "clock.arrow.circlepath", barText: "復元の確認待ち", title: "サーバーの復元の確認待ち",
                         message: "サーバーが復元されたようです。管理者の復元の宣言が登録されるまで同期を止めています。閲覧・編集は続けられ、変更はこの端末に溜まります。", canSyncNow: true)
        case .failed:
            return .init(tone: .error, symbol: Theme.Symbol.failure, barText: "同期に失敗しました", title: "同期に失敗しました",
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
