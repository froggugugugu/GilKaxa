import Foundation

/// T51: 導入の画面が扱う値(Kotlin の型を直接持ち回らない薄い写し)。ViewModel とテストはこの層だけを見る。

enum OnboardingRole: Equatable {
    case admin, member
}

/// キットの保存確認の段階(Kotlin の `KitSaveState` の写し)。`confirmed` になるまで次へ進めない。
enum KitStage: Equatable {
    case presented
    /// 保存したと申告済み。SK と復旧コードの再入力待ち(範囲は `check`)。直前の再入力がどちらか違ったときは各フラグが立つ。
    case savedClaimed(secretKeyMismatch: Bool, recoveryCodeMismatch: Bool, check: KitCheckRange)
    case confirmed
}

/// 保存確認で再入力する範囲(Kotlin の `KitCheck` の写し)。印刷・PDF は区切り 1 つずつ、書き写しは全文。
enum KitCheckRange: Equatable {
    case full
    /// 5 文字の区切りの番号(1 始まり)。全文を入れても確認できる。
    case groups(secretKey: Int, recoveryCode: Int)
}

/// 表示・印刷・保存するキットの中身。SK と復旧コードを含むので、ログや `description` に出さない。
struct KitSnapshot: Equatable, CustomStringConvertible {
    let printableText: String
    let connectQrPayload: String
    let secretKey: String
    let recoveryCode: String
    var description: String { "KitSnapshot(<redacted>)" }
}

struct KitProgress: Equatable {
    let role: OnboardingRole
    let status: String
    let kit: KitSnapshot
    let stage: KitStage
}

struct ConnectedInfo: Equatable {
    let role: OnboardingRole
    /// 接続先の表示用(ホスト名)。
    let serverHost: String
    /// 登録の応答を失い、成否を確かめていない(鍵は保持中。戻れない)。
    let registrationUnconfirmed: Bool
}

/// 導入の手順(Kotlin の `OnboardingState` の写し + 完了後の 2 状態)。
enum OnboardingStep: Equatable {
    case awaitingInvite
    case connected(ConnectedInfo)
    case savingKit(KitProgress)
    /// 導入は完了した(端末に保存済み)が、管理者の承認を待っている(メンバー)。
    case awaitingApproval
    case finished
}

enum KitSaveChoice: Equatable {
    case printed, file, other
}

enum FinishResult: Equatable {
    case unlocked
    case awaitingApproval
    case failed(OnboardingFailure)
}

enum InviteProblem: Equatable {
    case notAnInvite, malformed, unsupportedVersion, incomplete, invalidField

    var message: String {
        switch self {
        case .notAnInvite: return "これは GilKaxa の招待 QR ではありません。管理者が表示した招待 QR を読み取ってください。"
        case .unsupportedVersion: return "この招待 QR の版にアプリが対応していません。アプリを更新してください。"
        case .malformed, .incomplete, .invalidField: return "招待 QR の内容が正しくありません。管理者に招待 QR を作り直してもらってください。"
        }
    }
}

/// 失敗の種類。`OnboardingError`(Kotlin)の種類ごとに文言を変える。
enum OnboardingFailure: Equatable {
    case invalidInvite(InviteProblem)
    /// 証明書の指紋が招待 QR の値と違う(FR-002)。
    case tlsPinMismatch
    case inviteRejected
    case adminExists
    case network
    case appUpdateRequired
    case serverUpdateRequired
    case serverIdMismatch
    case rateLimited
    case registrationUnconfirmed
    case emptyPassword
    case kdfParamsOutOfRange
    case conflict
    case corruptedResponse
    case invalidState
    // ---- キットで新しい端末を登録・パスワードを忘れたときの復旧 ----
    /// サーバー接続 QR(リカバリーキットの QR)として読めない。
    case invalidConnectQr
    case invalidSecretKey
    case invalidRecoveryCode
    /// マスターパスワードまたはシークレットキーが違う(新しい端末の登録)。
    case wrongCredentials
    /// 復旧コード・シークレットキーの誤りなど(理由は区別しない。FR-009)。
    case recoveryFailed
    case memberDisabled
    /// 端末鍵の保管先(Keychain)が使えない。サーバーへは何も登録していない。
    case deviceKeyUnavailable
    case other

    /// キットの画面(新しい端末の登録・復旧)で出す文言。招待 QR を前提にした文言だけを差し替え、残りは [message] と同じ。
    var kitMessage: String {
        switch self {
        case .tlsPinMismatch:
            return "サーバーの証明書の指紋がサーバー接続 QR と一致しません。接続先がすり替えられている可能性があるため、接続を中止しました。管理者にサーバーの状態を確認してもらってください。"
        case .serverIdMismatch: return "接続先のサーバーがサーバー接続 QR のものと違います。正しいキットか確認してください。"
        case .conflict: return "この端末はすでに登録されています。アプリを入れ直してから、もう一度お試しください。"
        case .registrationUnconfirmed: return "登録できたかどうか確認できませんでした。通信を確かめてから、もう一度お試しください。"
        default: return message
        }
    }

    var title: String {
        switch self {
        case .tlsPinMismatch: return "接続先を確認できません"
        case .inviteRejected: return "招待が使えません"
        case .adminExists: return "すでに管理者がいます"
        case .network: return "通信できません"
        case .appUpdateRequired: return "アプリの更新が必要です"
        case .serverUpdateRequired: return "サーバーの更新が必要です"
        case .registrationUnconfirmed: return "登録の確認ができていません"
        case .invalidInvite: return "招待 QR を読み取れません"
        case .invalidConnectQr: return "サーバー接続 QR を読み取れません"
        case .wrongCredentials: return "登録できません"
        case .recoveryFailed: return "復旧できません"
        case .memberDisabled: return "このメンバーは無効です"
        case .deviceKeyUnavailable: return "鍵を保存できません"
        default: return "うまくいきませんでした"
        }
    }

    var message: String {
        switch self {
        case .invalidInvite(let p): return p.message
        case .tlsPinMismatch:
            return "サーバーの証明書の指紋が招待 QR と一致しません。接続先がすり替えられている可能性があるため、接続を中止しました。管理者に新しい招待 QR を発行してもらってください。"
        case .inviteRejected: return "この招待は使用済みか期限切れです。管理者に新しい招待を発行してもらってください。"
        case .adminExists: return "このサーバーにはすでに管理者がいるため、管理者としては登録できません。管理者にメンバーとして招待してもらってください。"
        case .network: return "サーバーに接続できません。電波と Tailscale の接続を確認して、もう一度お試しください。"
        case .appUpdateRequired: return "このアプリはサーバーに対して古すぎます。App Store でアプリを更新してください。"
        case .serverUpdateRequired: return "サーバーの更新が必要です。管理者にサーバーを更新してもらってください。"
        case .serverIdMismatch: return "接続先のサーバーが招待 QR のものと違います。招待 QR を確認してください。"
        case .rateLimited: return "短時間に操作が多すぎます。しばらく待ってからやり直してください。"
        case .registrationUnconfirmed: return "登録できたかどうか確認できていません。通信を確かめてから「通信を確認して再試行」を押してください。この間は戻れません。"
        case .emptyPassword: return "マスターパスワードを入力してください。"
        case .kdfParamsOutOfRange: return "サーバーが示した鍵の設定が安全な範囲にありません。管理者に確認してください。"
        case .conflict: return "この端末またはメンバーはすでに登録されています。"
        case .corruptedResponse: return "サーバーの応答が正しくありません。サーバーの状態を管理者に確認してください。"
        case .invalidState: return "手順が正しくありません。最初からやり直してください。"
        case .invalidConnectQr:
            return "リカバリーキットに印刷された「サーバー接続 QR」を読み取ってください(招待 QR とは別のものです)。"
        case .invalidSecretKey: return "シークレットキーの形式が正しくありません。キットの表記どおりに入力してください(ハイフンは省略できます)。"
        case .invalidRecoveryCode: return "復旧コードの形式が正しくありません。キットの表記どおりに入力してください。"
        case .wrongCredentials:
            return "マスターパスワードかシークレットキーが違います。パスワードを忘れた場合は、最初の画面の「マスターパスワードを忘れた」から復旧してください。"
        case .recoveryFailed:
            return "復旧コード・シークレットキー・サーバー接続 QR のどれかが違います。3 つとも同じキット(自分のキット)のものか確かめて、もう一度入力してください。"
        case .memberDisabled: return "このメンバーは管理者によって無効にされています。管理者に連絡してください。"
        case .deviceKeyUnavailable: return "この端末に鍵を保存できません。登録は行われていません。もう一度お試しください。"
        case .other: return "予期しないエラーが発生しました。もう一度お試しください。"
        }
    }
}

/// マスターパスワードの強度の目安(決定論的。長さと文字種だけで判定し、辞書は使わない)。
enum PasswordStrength: Int, Equatable, Comparable {
    case empty, weak, fair, good, strong

    static func < (l: PasswordStrength, r: PasswordStrength) -> Bool { l.rawValue < r.rawValue }

    static func evaluate(_ password: String) -> PasswordStrength {
        if password.isEmpty { return .empty }
        let n = password.count
        var kinds = 0
        if password.contains(where: { $0.isLowercase }) { kinds += 1 }
        if password.contains(where: { $0.isUppercase }) { kinds += 1 }
        if password.contains(where: { $0.isNumber }) { kinds += 1 }
        if password.contains(where: { !$0.isLetter && !$0.isNumber }) { kinds += 1 }
        var score = 0
        if n >= 8 { score += 1 }
        if n >= 12 { score += 1 }
        if n >= 16 { score += 1 }
        if kinds >= 3 { score += 1 }
        switch score {
        case 0, 1: return .weak
        case 2: return .fair
        case 3: return .good
        default: return .strong
        }
    }

    var label: String {
        switch self {
        case .empty: return "未入力"
        case .weak: return "弱い"
        case .fair: return "ふつう"
        case .good: return "強い"
        case .strong: return "とても強い"
        }
    }

    var hint: String {
        switch self {
        case .empty: return "12 文字以上の長いパスフレーズがおすすめです。"
        case .weak: return "短い・単純です。12 文字以上で、単語をつなげた長いパスフレーズにしてください。"
        case .fair: return "もう少し長くすると安全です(12 文字以上がおすすめ)。"
        case .good, .strong: return "十分な強さです。忘れないようにしてください(リカバリーキットとは別に覚える必要があります)。"
        }
    }

    /// 0...1(ゲージ用)。
    var fraction: Double { Double(rawValue) / 4.0 }
}
