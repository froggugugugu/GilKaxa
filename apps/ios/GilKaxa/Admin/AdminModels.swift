import Foundation

/// 管理画面が扱う値(Swift の値型)。Kotlin の型(`GkxApp`)は `AdminGateway` の実装の中でだけ触り、
/// ViewModel と画面はこの値型だけを見る(テストでは `AdminGateway` を差し替える)。

/// 管理操作の失敗。Kotlin の `AdminError` を画面の文言に対応づけられる形にしたもの。
enum AdminFailure: Error, Equatable {
    case notAdmin
    case adminKeyUnavailable
    case lastActiveDevice
    case notFound
    case notPending
    case fingerprintMismatch
    case notRestored
    case restoreMismatch
    case confirmCodeMismatch
    case serverIdMismatch
    /// 管理者は家族から削除できない。
    case cannotRemoveAdmin
    case invalidInput(String)
    /// 通信の失敗・サーバーの異常など。詳細は画面に出さない。
    case communication
    /// 想定外(Kotlin の例外など)。
    case unexpected

    /// 画面に出す文言(秘密を含まない)。
    var message: String {
        switch self {
        case .notAdmin:
            return "この操作は管理者だけができます。"
        case .adminKeyUnavailable:
            return "この端末には管理者の署名鍵がありません。管理者の新端末登録(リカバリーキット)で復元してから操作してください。"
        case .lastActiveDevice:
            return "これはあなたに残った最後の有効な端末なので、無効化できません。無効化すると、あなたがどの端末からも使えなくなります。先に別の端末を登録してください。"
        case .notFound:
            return "対象が見つかりませんでした。一覧を更新してください。"
        case .notPending:
            return "このメンバーはすでに承認済み(または無効)です。一覧を更新してください。"
        case .fingerprintMismatch:
            return "警告: 画面に表示していた公開鍵の指紋と、サーバーが今返している公開鍵の指紋が違います。公開鍵がすり替えられた可能性があります。承認しませんでした。本人に会って確かめ直すまで承認しないでください。"
        case .notRestored:
            return "このサーバーは復元されていません。宣言するものがありません。"
        case .restoreMismatch:
            return "確認コードを計算した後に、サーバーの復元の状態が変わりました。署名せずに止めました。サーバーが差し替えられた可能性があります。手順書の「調べる」手順を確認し、画面を開き直して確認コードを見比べ直してください。"
        case .confirmCodeMismatch:
            return "入力した確認コードが、この端末が計算した確認コードと一致しません。サーバーの `gilkaxad restore` の出力と画面の確認コードを 1 文字ずつ見比べてください。自分が復元していないのに画面が出ている場合は、宣言せずに手順書で調べてください。"
        case .cannotRemoveAdmin:
            return "管理者は家族から削除できません。"
        case .serverIdMismatch:
            return "接続しているサーバーが、この端末が登録したサーバーと違います。宣言しませんでした。"
        case .invalidInput(let field):
            return field == "checklist" ? "確認項目をすべて読み、チェックしてください。" : "入力の形が正しくありません(\(field))。"
        case .communication:
            return "サーバーと通信できませんでした。VPN(Tailscale)がオンか確かめて、もう一度試してください。"
        case .unexpected:
            return "予期しないエラーが起きました。もう一度試してください。"
        }
    }

    /// 警告として強く見せる失敗(公開鍵のすり替え・サーバーの差し替えの疑い)。
    var isSecurityWarning: Bool {
        switch self {
        case .fingerprintMismatch, .restoreMismatch, .serverIdMismatch: return true
        default: return false
        }
    }
}

struct InviteInfo: Equatable {
    /// QR にする文字列(`gkx://invite?...`)。秘密を含むのでログに出さない。
    let qr: String
    let expiresAt: Date

    static func == (a: InviteInfo, b: InviteInfo) -> Bool { a.qr == b.qr && a.expiresAt == b.expiresAt }
}

struct PendingMemberInfo: Equatable, Identifiable {
    let id: String
    let displayName: String
    /// 公開鍵の指紋の単語列(本人の端末の表示と読み合わせる)。
    let fingerprintWords: [String]

    var fingerprintText: String { fingerprintWords.joined(separator: " ") }
}

struct DeviceInfo: Equatable, Identifiable {
    let id: String
    let name: String
    let memberDisplayName: String?
    let memberRole: String?
    let active: Bool
    let lastSeen: Date?
    let isThisDevice: Bool
}

/// 直近のパスワード忘却からの復旧(FR-009)。承認は要らないので、管理者はここで知る。本人が行っていない復旧なら、キットが漏れた疑いがある。
struct RecoveryRecordInfo: Equatable {
    let at: Date?
    let memberDisplayName: String?
    let deviceName: String?
}

/// サーバーのセルフチェックで見つかった異常の 1 件(FR-028)。項目の名前・状態・直し方は Kotlin(とサーバー)が作った文言をそのまま出す。
struct ServerHealthProblemInfo: Equatable {
    /// 項目(`disk` / `backup` / `cert` / `tailscale`。未知の値もそのまま)。
    let id: String
    let title: String
    let code: String
    let message: String
    let fix: String?
}

/// サーバーのセルフチェックの結果。`problems` が空ならすべて正常。
struct ServerHealthInfo: Equatable {
    /// 最後に確かめた時刻。
    let checkedAt: Date
    let problems: [ServerHealthProblemInfo]
}

struct RevocationInfo: Equatable {
    let deviceName: String
    let memberDisplayName: String?
    /// 「パスワード変更を促す」案内(FR-011)。
    let passwordChangePrompt: String
    /// 「端末内の暗号化データは消せない」案内(FR-011)。
    let dataNotErasableNotice: String
}

struct RestoreChecklistItem: Equatable, Identifiable {
    let id: String
    let title: String
    let detail: String
}

struct RestoreLossInfo: Equatable {
    let localCursor: Int64
    let headSeq: Int64
    /// この端末が居た系統のバックアップか。不明は nil。
    let sameLineage: Bool?
    /// 復元点より後にこの端末が見ていた変更の数(同じ系統のときだけ)。
    let changesAfterRestorePoint: Int64?
}

struct RestoreDraftInfo {
    /// `XXXX-XXXX-XXXX-XXXX`(4 文字ずつ。サーバーの出力と同じ書式)。
    let confirmCode: String
    let restoreEpoch: Int64
    let headSeq: Int64
    let restoredAt: Date?
    let alreadyDeclared: Bool
    let loss: RestoreLossInfo
    let checklist: [RestoreChecklistItem]
    /// Kotlin の下書き(`declare` にそのまま渡す)。テストでは nil でよい。
    let native: AnyObject?
}

struct RestoreOutcome: Equatable {
    let declaredAt: Date
    /// 登録の直後に、この端末も 1 回同期したか。
    let syncedThisDevice: Bool
}

/// 確認コードの書式(4 文字 × 4、ハイフン区切り)。Kotlin 側の照合は大文字小文字・区切りを無視するが、画面の入力も同じ書式に揃える。
enum RestoreCodeFormat {
    static let significantLength = 16

    /// 英数字だけを残して大文字にし、16 文字までを 4 文字ずつハイフンで区切る。
    static func format(_ raw: String) -> String {
        let chars = raw.uppercased().filter { $0.isASCII && ($0.isLetter || $0.isNumber) }.prefix(significantLength)
        var out = ""
        for (i, c) in chars.enumerated() {
            if i > 0 && i % 4 == 0 { out.append("-") }
            out.append(c)
        }
        return out
    }

    /// 区切りを除いた文字数。
    static func significantCount(_ s: String) -> Int {
        s.filter { $0.isASCII && ($0.isLetter || $0.isNumber) }.count
    }
}

// MARK: - 家族の削除・持ち主の指名(FR-022)

/// 家族の 1 人と、削除できるか(Kotlin の `FamilyRemovalPreview` の写し。Swift で役割や状態から決めない)。
struct FamilyMemberInfo: Identifiable, Equatable {
    /// 削除できない理由(Kotlin の `FamilyRemovalBlock`。知らない値は `other`)。
    enum Blocked: Equatable { case admin, alreadyRemoved, other }

    let id: String
    let displayName: String
    let canRemove: Bool
    let blocked: Blocked?
    let activeDeviceCount: Int
    /// この管理者の端末から見える範囲の数(全体の数ではない。「少なくとも」として出す)。
    let knownSharedVaultCount: Int
    let knownOwnedVaultCount: Int

    /// 行の下に出す状態。
    var statusText: String {
        switch blocked {
        case .admin: return "管理者(削除できません)"
        case .alreadyRemoved: return "家族から削除済み"
        case .other: return "削除できません"
        case nil: return "有効な端末: \(activeDeviceCount) 台"
        }
    }

    /// 削除の確認の文(取り消せない操作。相手の名前を出す)。
    var removalMessage: String {
        var lines = ["「\(displayName)」のすべての端末(有効な端末 \(activeDeviceCount) 台)は同期できなくなり、共有の保管庫から外れます。"]
        if knownSharedVaultCount > 0 { lines.append("少なくとも \(knownSharedVaultCount) 個の共有の保管庫から外れます。") }
        if knownOwnedVaultCount > 0 { lines.append("少なくとも \(knownOwnedVaultCount) 個の保管庫は持ち主が居なくなります。削除のあとで、新しい持ち主を指名してください。") }
        lines.append("この操作は取り消せません。もう一度家族に入れるには、招待からやり直します。端末の中の暗号化データは消せません。")
        return lines.joined(separator: "\n")
    }
}

struct OwnerCandidateInfo: Identifiable, Equatable {
    let id: String
    let displayName: String
    let isSelf: Bool

    var title: String { isSelf ? "\(displayName)(あなた)" : displayName }
}

/// 持ち主の居ない共有の保管庫(Kotlin の `OwnerlessVaultView` の写し)。
struct OwnerlessVaultInfo: Identifiable, Equatable {
    let id: String
    /// 管理者が入っていない保管庫では nil(中身も名前も読めない。メンバーの名前で見分ける)。
    let name: String?
    /// 指名できる人(Kotlin が決めた一覧)。
    let candidates: [OwnerCandidateInfo]

    var title: String { name ?? "名前を読めない保管庫" }
    var membersText: String {
        candidates.isEmpty ? "指名できるメンバーが居ません" : "メンバー: " + candidates.map(\.displayName).joined(separator: "、")
    }
}

struct FamilyRemovalOutcome: Equatable {
    let memberName: String
    let ownerlessVaults: [OwnerlessVaultInfo]
    /// 削除はできたが、持ち主の居ない保管庫の一覧を読めなかった。
    let ownerlessUnknown: Bool
}
