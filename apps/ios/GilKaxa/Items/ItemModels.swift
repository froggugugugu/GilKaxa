import Foundation

// T53: アイテム画面が使う値(Swift 側の表示用モデル)。
// 画面と ViewModel はこのモデルだけを扱う。中身の規則(検証・伏せ字・上限)は Kotlin(shared/app の `ItemForm`)だけが持ち、
// Swift には写さない。橋渡し(`ItemDraft` ⇔ `ItemForm`、`validate()`、`ItemDisplayFormatter`)は `KotlinItemsGateway.swift` に置く。

enum ItemKind: String, Equatable, CaseIterable {
    case login, secureNote, creditCard
    /// パスキー(読み取り専用。秘密鍵は画面に来ない。ADR-019)。新規作成・編集の種類には出さない。
    case passkey

    /// 編集画面で新しく作れる種類。
    static var creatable: [ItemKind] { [.login, .secureNote, .creditCard] }

    var title: String {
        switch self {
        case .login: return "ログイン"
        case .secureNote: return "セキュアメモ"
        case .creditCard: return "カード"
        case .passkey: return "パスキー"
        }
    }

    var symbol: String {
        switch self {
        case .login: return "key.fill"
        case .secureNote: return "note.text"
        case .creditCard: return "creditcard.fill"
        case .passkey: return "person.badge.key.fill"
        }
    }
}

/// 復号できなかった理由(`ItemReadFailure` の写し)。
enum ItemReadIssue: Equatable {
    case noVaultKey, authenticationFailed, unsupportedSchema, invalidContent

    var message: String {
        switch self {
        case .noVaultKey: return "この保管庫の鍵がないため開けません"
        case .authenticationFailed: return "改ざんの疑いがあり、開けません"
        case .unsupportedSchema: return "新しい形式のため開けません。アプリを更新してください"
        case .invalidContent: return "内容が壊れているため開けません"
        }
    }
}

/// 入力の検証エラー 1 件(Kotlin の `ItemFormIssue` の写し。規則と説明文は Kotlin の `ItemSchema.validate` が正)。
/// `field` は違反した項目(Kotlin の項目名が未知なら nil)、`detail` は項目名を除いた説明(例: `が空`、`が長すぎる(最大 4096)`)。
struct ItemDraftError: Equatable {
    let field: ItemDraft.Field?
    let detail: String

    var message: String { (field?.title ?? "") + detail }
}

/// 編集フォームの値(保存値そのもの。表示用の伏せ字は `ItemDisplayFormatter` が別の値として作る)。
/// 検証は `validate()`(`KotlinItemsGateway.swift`。Kotlin の `ItemForm.issues()` を呼ぶ)。
struct ItemDraft: Equatable {
    enum Field: String, CaseIterable {
        case name, username, password, url, notes, body
        /// ワンタイムコードの設定(`otpauth://`)。詳細にはコードを出し、設定そのものは出さない。
        case totp
        // カード(Kotlin の項目名)
        case number, expiry, holder, code
        /// パスキーのサイト(RP ID)
        case site

        var title: String {
            switch self {
            case .name: return "名前"
            case .username: return "ユーザー名"
            case .password: return "パスワード"
            case .url: return "URL"
            case .notes: return "メモ"
            case .body: return "本文"
            case .totp: return "ワンタイムコードの設定"
            case .number: return "カード番号"
            case .expiry: return "有効期限"
            case .holder: return "名義"
            case .code: return "セキュリティコード"
            case .site: return "サイト"
            }
        }

        var isSecret: Bool { [.password, .notes, .body, .totp, .number, .code].contains(self) }
    }

    var kind: ItemKind
    var name = ""
    var username = ""
    var password = ""
    var url = ""
    var notes = ""
    var body = ""
    /// ログインのワンタイムコードの設定(`otpauth://` か、秘密のキーだけ。保存のとき Kotlin が URI にそろえる)。
    var totp = ""
    /// カードの項目。番号は区切り付きの入力も受け、保存のとき Kotlin が数字だけにそろえる。有効期限は `MM/YY` か `YYYY-MM`。
    var cardNumber = ""
    var cardExpiry = ""
    var cardHolder = ""
    var cardCode = ""

    init(kind: ItemKind = .login) { self.kind = kind }

    static func login(name: String, username: String, password: String, url: String? = nil, notes: String? = nil) -> ItemDraft {
        var d = ItemDraft(kind: .login)
        d.name = name; d.username = username; d.password = password
        d.url = url ?? ""; d.notes = notes ?? ""
        return d
    }

    static func creditCard(name: String, number: String, expiry: String = "", holder: String = "", code: String = "", notes: String = "") -> ItemDraft {
        var d = ItemDraft(kind: .creditCard)
        d.name = name; d.cardNumber = number; d.cardExpiry = expiry; d.cardHolder = holder; d.cardCode = code; d.notes = notes
        return d
    }

    static func secureNote(name: String, body: String) -> ItemDraft {
        var d = ItemDraft(kind: .secureNote)
        d.name = name; d.body = body
        return d
    }

    /// 項目の値(種類に無い項目は空)。
    func value(_ field: Field) -> String {
        switch field {
        case .name: return name
        case .username: return username
        case .password: return password
        case .url: return url
        case .notes: return notes
        case .body: return body
        case .totp: return totp
        case .number: return cardNumber
        case .expiry: return cardExpiry
        case .holder: return cardHolder
        case .code: return cardCode
        case .site: return url
        }
    }
}

/// ある時点のワンタイムコード(Kotlin の `TotpCode` の写し)。`secondsRemaining` 秒後に切り替わる。
struct TotpCodeModel: Equatable {
    let code: String
    let secondsRemaining: Int
    let periodSeconds: Int

    /// 読みやすい区切り(`123 456`)。コピーするのは `code`。
    var displayText: String {
        let half = code.count / 2
        return code.count >= 6 ? "\(code.prefix(half)) \(code.suffix(code.count - half))" : code
    }
}

/// 表示用の 1 項目。`displayText` は表示値(秘密は伏せ字)、`rawValue` はコピー用の保存値。
struct ItemFieldModel: Identifiable, Equatable {
    let field: ItemDraft.Field
    let displayText: String
    let rawValue: String
    let isSecret: Bool
    var id: String { field.rawValue }
}

/// 一覧の 1 行。
struct ItemSummary: Identifiable, Equatable {
    let vaultId: String
    let itemId: String
    let kind: ItemKind
    let name: String
    /// 検索用。内容を読めない版(復号失敗)やセキュアメモのユーザー名は nil。
    let username: String?
    let url: String?
    let updatedAt: Date
    let authorMember: String
    /// 未送信(まだサーバーで確定していない)。
    let isPending: Bool
    /// これより新しい版の検証に失敗したため、直近の正しい版を表示している(改ざん・すり替えの疑い)。
    let integrityWarning: Bool
    /// サーバー復元後の「復元前の版」が残っていて、選択待ち。
    let restoreMarked: Bool
    let issue: ItemReadIssue?
    /// 衝突の写しなら、元のアイテムの ID(FR-024)。
    var conflictOf: String?
    var id: String { itemId }
}

/// 詳細。`draft` は復号した内容(読めないとき nil で、理由は `summary.issue`)。
struct ItemDetailModel: Equatable {
    let summary: ItemSummary
    let draft: ItemDraft?
}

/// 履歴の 1 版。`draft` が nil なら削除の版か、読めない版。
struct ItemVersionModel: Identifiable, Equatable {
    let version: Int64
    let draft: ItemDraft?
    let deleted: Bool
    let authorMember: String
    let updatedAt: Date
    let isPending: Bool
    let issue: ItemReadIssue?
    /// 内容を変えずに、新しい世代の鍵で封じ直しただけの版(編集として数えない。判定は Kotlin)。
    var resealed = false
    var id: Int64 { version }
}

/// 送れなかった変更(`RejectedChange` の写し)。
struct RejectedChangeModel: Identifiable, Equatable {
    enum Kind: Equatable { case put, delete }
    let id: Int64
    let kind: Kind
    let itemId: String
    let reason: String
    let attempts: Int64
    let createdAt: Date

    /// 理由コード(サーバー応答のコード)を文にする。平文は入らない。
    var reasonText: String {
        switch reason {
        case "viewer_cannot_write": return "閲覧のみの権限のため送れませんでした"
        case "not_member": return "この保管庫のメンバーではないため送れませんでした"
        case "not_found": return "送り先が見つかりませんでした"
        case "deleted_on_server": return "サーバーで削除済みのアイテムです。再送すると復活します"
        case "edited_on_server": return "別の端末で編集されたため、削除しませんでした。再送すると削除します"
        default: return "サーバーに拒否されました(\(reason))"
        }
    }
}

/// 復元の印の付いたアイテム。
struct RestoreMarkedModel: Identifiable, Equatable {
    let vaultId: String
    let itemId: String
    /// サーバーの現在の版(無い・削除済みなら nil)。
    let current: ItemSummary?
    let preRestoreCount: Int
    var id: String { itemId }
}

/// 復元前の版。
struct PreRestoreVersionModel: Identifiable, Equatable {
    let orphanId: Int64
    let version: ItemVersionModel
    /// 印の付いた(利用者が選ぶ)版。false は送り直し済みで参考に残している版。
    let marked: Bool
    var id: Int64 { orphanId }
}

/// 画面に出す失敗。
enum ItemsGatewayError: Error, Equatable {
    case invalid([ItemDraftError])
    case readOnly
    case notFound
    case locked
    case noPersonalVault
    /// 内容を開けない(復元前の版を復号できない・保管庫の鍵が無い)。何も書いていない。
    case unreadable
    /// 保存の失敗など、入力では直らない失敗。
    case failed

    var message: String {
        switch self {
        case .invalid(let errors): return errors.map(\.message).joined(separator: "\n")
        case .readOnly: return "この保管庫は閲覧のみのため、編集できません"
        case .notFound: return "アイテムが見つかりません"
        case .locked: return "ロックされています。解錠してからやり直してください"
        case .noPersonalVault: return "個人保管庫がまだありません。同期が終わってからやり直してください"
        case .unreadable: return "内容を開けないため、この操作はできません"
        case .failed: return "保存できませんでした。しばらくしてからやり直してください"
        }
    }
}

/// 「パスワード変更を促す一覧」の 1 件(FR-011。Kotlin の `ReviewLogin` の写し)。パスワードは含めない。
/// どのアイテムを載せるか(個人保管庫のログインだけ・名前順)は Kotlin の `PasswordChangeReview` が決める。
struct PasswordReviewModel: Equatable, Identifiable {
    let itemId: String
    let name: String
    let username: String
    let url: String?

    var id: String { itemId }
}
