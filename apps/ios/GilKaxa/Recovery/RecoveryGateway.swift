import Foundation

// T129: 家族リカバリー(FR-023。ADR-004 改訂)の画面が使う値と口。
// 状態の判定(段階・止められるか・残り時間・取り消せるか)と照合の語は Kotlin(`gkx.app.recovery`)が決め、Swift は写すだけ。

/// 要求の段階(`RecoveryStage` の写し。未知の値は `unknown`)。
enum RecoveryStageModel: Equatable {
    case waiting, ready, collected, cancelled, completed, expired, unknown

    var title: String {
        switch self {
        case .waiting: return "待機中"
        case .ready: return "受け取れます"
        case .collected: return "完了の手続き中"
        case .cancelled: return "止めました"
        case .completed: return "完了"
        case .expired: return "期限切れ"
        case .unknown: return "確認できません"
        }
    }
}

/// 残り時間の文(「あと 47 時間 59 分」)。秒数は Kotlin が返した値(サーバーの時計からの残り)。
enum RecoveryRemainingText {
    static func text(seconds: Int64) -> String {
        if seconds <= 0 { return "まもなく" }
        let minutes = (seconds + 59) / 60
        let h = minutes / 60
        let m = minutes % 60
        if h == 0 { return "あと \(m) 分" }
        return m == 0 ? "あと \(h) 時間" : "あと \(h) 時間 \(m) 分"
    }

    /// 取り消しの期限(「あと 29 日」)。
    static func days(seconds: Int64) -> String {
        if seconds <= 0 { return "まもなく期限" }
        let days = seconds / 86_400
        return days >= 1 ? "あと \(days) 日" : text(seconds: seconds)
    }
}

/// 要求 1 件(`RecoveryRequestView` の写し)。
struct RecoveryRequestModel: Identifiable, Equatable {
    let requestId: String
    let memberId: String
    let memberName: String
    let approverName: String
    let stage: RecoveryStageModel
    /// 進行中か(Kotlin の `RecoveryStage.inProgress` の写し。Swift で段階から決めない)。
    let inProgress: Bool
    /// この端末から止められるか(Kotlin の判定)。
    let canCancel: Bool
    /// 断片が渡った後に完了せず終わった(本人の設定は消えている)。
    let configLost: Bool
    /// 読んでからの経過秒数 → 受け取れるまでの残り秒数(Kotlin の `remainingSeconds`)。
    let remaining: (Int64) -> Int64

    var id: String { requestId }

    static func == (a: RecoveryRequestModel, b: RecoveryRequestModel) -> Bool {
        a.requestId == b.requestId && a.memberId == b.memberId && a.memberName == b.memberName && a.approverName == b.approverName
            && a.stage == b.stage && a.inProgress == b.inProgress && a.canCancel == b.canCancel && a.configLost == b.configLost && a.remaining(0) == b.remaining(0)
    }
}

/// 家族の進行中の要求(`FamilyRecoveryNotice` の写し)。
struct RecoveryNoticeModel: Identifiable, Equatable {
    let memberId: String
    let memberName: String
    let isSelf: Bool
    let remaining: (Int64) -> Int64

    var id: String { memberId }

    static func == (a: RecoveryNoticeModel, b: RecoveryNoticeModel) -> Bool {
        a.memberId == b.memberId && a.memberName == b.memberName && a.isSelf == b.isSelf && a.remaining(0) == b.remaining(0)
    }
}

/// 取り消せる完了(`RecoveryUndoView` の写し)。
struct RecoveryUndoModel: Identifiable, Equatable {
    let requestId: String
    let completedAt: Date
    /// 取り消しの期限までの残り秒数(読んだ時点)。
    let secondsLeft: Int64

    var id: String { requestId }
}

/// `GET /v1/recovery/status` の写し。
struct RecoveryStatusModel: Equatable {
    /// 自分への要求(直近 30 日)。
    var incoming: [RecoveryRequestModel] = []
    /// 自分が承認者として始めた要求。
    var approved: [RecoveryRequestModel] = []
    /// 家族全員の進行中の要求。
    var family: [RecoveryNoticeModel] = []
    /// この端末が取り消せる完了(新しい順)。
    var undos: [RecoveryUndoModel] = []

    /// 進行中の自分への要求(あれば 1 件。Kotlin の `FamilyRecoveryStatus.alert` の写し)。
    var alert: RecoveryRequestModel?
}

/// 自分のアカウントが家族リカバリーで復旧された記録(`FamilyRecoveryRecord` の写し)。
struct RecoveryRecordModel: Equatable {
    let recoveredAt: Date
    let undoneAt: Date?

    var isUndone: Bool { undoneAt != nil }
}

/// 承認者に選べる人。
struct ApproverCandidateModel: Identifiable, Equatable {
    let memberId: String
    let displayName: String
    /// サーバーの管理者(選ぶ前に注意を出す。禁止はしない)。
    let isServerAdmin: Bool

    var id: String { memberId }
}

/// 自分を承認者に選んでいる人。
struct ApproverForModel: Identifiable, Equatable {
    let memberId: String
    let name: String
    /// その人の新しい端末に読ませる承認者の QR(出せなければ nil)。
    let connectQr: String?

    var id: String { memberId }
}

/// 設定の画面の内容(`FamilyRecoveryOverview` の写し)。
struct RecoveryOverviewModel: Equatable {
    var configured = false
    var approverMemberId: String?
    var approverName: String?
    var approverIsServerAdmin = false
    /// 承認者が名簿で有効でなくなった。
    var approverInactive = false
    var configuredAt: Date?
    /// false なら、名簿がまだ無いので設定できない。
    var canConfigure = false
    var candidates: [ApproverCandidateModel] = []
    var approverFor: [ApproverForModel] = []
}

/// 承認の前に出す内容(`RecoveryApprovalPreview` の写し)。
struct RecoveryApprovalPreviewModel: Equatable {
    let memberName: String
    /// 照合の語(2 台で見比べる)。
    let words: [String]
}

/// 新しい端末が始めた復旧(`FamilyRecoveryTicket` の写し)。
struct RecoveryTicketModel: Equatable {
    let serverHost: String
    /// 承認者の端末に読んでもらう「復旧の QR」。
    let recoveryQr: String
    let words: [String]
    let startedAt: Date
}

/// 家族リカバリーの失敗(`RecoveryError` の写し。文言はここで決める)。
enum RecoveryFailure: Error, Equatable {
    case locked, deviceKeyUnavailable, rosterUnavailable, approverNotActive, wrongCredentials, invalidSecretKey, emptyPassword
    case invalidQr, notApprover, shareUnusable, badEphemeralKey, requestExists, requestClosed, requestNotFound
    case noPendingRecovery, notAvailableYet, materialRejected, materialUnreadable, completionRejected, completionUnconfirmed
    case undoNotAvailable, memberDisabled, deviceRevoked, notEnrolled, outOfDate, rateLimited, kdfParamsOutOfRange
    case connection(OnboardingFailure), network, other
    /// 自分がまだ管理者に承認されていない(失敗ではなく、待てば使える)。
    case awaitingApproval

    var message: String {
        switch self {
        case .locked: return "ロックされています。解錠してからやり直してください。"
        case .deviceKeyUnavailable: return "この端末に鍵を保存できません。復旧は完了していません。もう一度お試しください。"
        case .rosterUnavailable: return "家族の名簿を確かめられないため、まだ使えません。管理者が GilKaxa を開いて同期すると、名簿が届きます。"
        case .approverNotActive: return "この人は選べません(まだ承認されていないか、家族から削除されています)。"
        case .wrongCredentials: return "マスターパスワードかシークレットキーが違います。"
        case .invalidSecretKey: return "この端末にシークレットキーがありません。リカバリーキットのシークレットキーを入力してください。"
        case .emptyPassword: return "マスターパスワードを入力してください。"
        case .invalidQr: return "QR を読み取れません。正しい QR か確かめてください。"
        case .notApprover: return "あなたは、この人の承認者ではありません(設定が変わったか、まだ設定されていません)。"
        case .shareUnusable: return "承認に使うデータを確かめられないため、承認しませんでした。本人が家族リカバリーを設定し直すと直ります。"
        case .badEphemeralKey: return "復旧の QR が正しくありません。新しい端末で QR を出し直してもらってください。"
        case .requestExists: return "この人の復旧は、すでに進んでいます。"
        case .requestClosed: return "この復旧は、すでに終わっています。"
        case .requestNotFound: return "この復旧が見つからないか、あなたには止められません。"
        case .noPendingRecovery: return "この端末で始めた復旧がありません。最初からやり直してください。"
        case .notAvailableYet: return "まだ受け取れません。待機中か、まだ承認されていないか、止められた可能性があります。承認から 48 時間が過ぎてから、もう一度お試しください。"
        case .materialRejected: return "サーバーから受け取ったデータが家族の名簿と合いません。すり替えの疑いがあるため、復旧をやめました。管理者に知らせてください。"
        case .materialUnreadable: return "受け取ったデータを開けません。家族リカバリーが設定し直された可能性があります。最初からやり直してください。"
        case .completionRejected: return "復旧を完了できませんでした。止められたか、期限が切れた可能性があります。"
        case .completionUnconfirmed: return "完了できたかどうか確かめられていません。アプリを閉じずに、通信を確かめてからもう一度「完了する」を押してください。"
        case .undoNotAvailable: return "取り消せる復旧がありません(30 日を過ぎたか、この端末からは取り消せません)。"
        case .memberDisabled: return "このメンバーは、家族から削除されています。"
        case .deviceRevoked: return "この端末は無効化されています。"
        case .notEnrolled: return "この端末は、まだ登録されていません。"
        case .outOfDate: return "ほかの端末で設定が変わりました。読み直してからやり直してください。"
        case .rateLimited: return "短時間に操作が多すぎます。しばらく待ってからやり直してください。"
        case .kdfParamsOutOfRange: return "サーバーが示した鍵の設定が安全な範囲にありません。管理者に確認してください。"
        case .connection(let f): return f.kitMessage
        case .network: return "サーバーとやり取りできませんでした。つながっているか確かめてから、やり直してください。"
        case .other: return "操作できませんでした。もう一度お試しください。"
        case .awaitingApproval: return "管理者の承認を待っています。承認されると、家族リカバリーを設定できます。"
        }
    }
}

/// 見張り・停止・取り消しの口(`AppRuntime`。ロック中でも、無効化された本人の端末でも使える)。
@MainActor
protocol RecoveryWatchGateway: AnyObject {
    /// 家族のだれかの進行中の復旧(同期の応答から。`UnlockedVault.familyRecoveriesInProgress` の写し)。
    /// 通信しない。ロック中・未同期は空。残り時間は端末の時計で数えた目安。
    var familyInProgress: [RecoveryNoticeModel] { get }
    func status() async -> Result<RecoveryStatusModel, RecoveryFailure>
    func cancel(requestId: String) async -> RecoveryFailure?
    /// 完了を取り消す。`oldPassword` は、選んだ完了の直前のマスターパスワード。`secretKey` が空なら端末に置いた SK。
    func undo(requestId: String, secretKey: String, oldPassword: String) async -> RecoveryFailure?
}

/// 設定・承認の口(`UnlockedVault`。解錠中だけ)。
@MainActor
protocol RecoverySetupGateway: AnyObject {
    /// 自分のアカウントが復旧された記録(無ければ nil)。
    var record: RecoveryRecordModel? { get }
    func overview() async -> Result<RecoveryOverviewModel, RecoveryFailure>
    func setApprover(memberId: String, secretKey: String, masterPassword: String) async -> Result<RecoveryOverviewModel, RecoveryFailure>
    func remove() async -> Result<RecoveryOverviewModel, RecoveryFailure>
    func previewApproval(recoveryQr: String) async -> Result<RecoveryApprovalPreviewModel, RecoveryFailure>
    func approve(recoveryQr: String) async -> RecoveryFailure?
}

/// 新しい端末の口(`AppSetup`。未導入のときだけ)。
@MainActor
protocol RecoveryNewDeviceBackend: AnyObject {
    /// 始めた復旧(無ければ nil)。
    func pending() -> RecoveryTicketModel?
    func begin(connectQr: String) -> Result<RecoveryTicketModel, RecoveryFailure>
    func abandon()
    /// 48 時間が過ぎた後に完了する。成功したら解錠中になり、新しいキット(保存の確認の口)を返す。
    func finish(newPassword: String, deviceName: String) async -> Result<KitSaveDriver, RecoveryFailure>
}

// MARK: - メモリ上の口(テストと DEBUG の見本)

@MainActor
final class InMemoryRecoveryWatchGateway: RecoveryWatchGateway {
    var current = RecoveryStatusModel()
    var statusFailure: RecoveryFailure?
    var nextFailure: RecoveryFailure?
    var familyInProgress: [RecoveryNoticeModel] = []
    private(set) var statusCalls = 0
    private(set) var cancelled: [String] = []
    private(set) var undone: [(requestId: String, secretKey: String, oldPassword: String)] = []

    init(_ status: RecoveryStatusModel = RecoveryStatusModel()) { current = status }

    static func request(
        _ id: String = "r1", member: String = "あなた", approver: String = "花子", stage: RecoveryStageModel = .waiting,
        seconds: Int64 = 172_800, canCancel: Bool = true, configLost: Bool = false
    ) -> RecoveryRequestModel {
        RecoveryRequestModel(
            requestId: id, memberId: "m-\(id)", memberName: member, approverName: approver, stage: stage,
            // 見本とテストの値(本物は Kotlin が決める)
            inProgress: stage == .waiting || stage == .ready || stage == .collected,
            canCancel: canCancel, configLost: configLost, remaining: { max(0, seconds - max(0, $0)) }
        )
    }

    func status() async -> Result<RecoveryStatusModel, RecoveryFailure> {
        statusCalls += 1
        if let f = statusFailure { return .failure(f) }
        // Kotlin の役: 進行中の自分への要求を 1 件選ぶ
        var s = current
        s.alert = s.incoming.first { $0.inProgress }
        return .success(s)
    }

    private func replaceStage(_ list: [RecoveryRequestModel], _ requestId: String) -> [RecoveryRequestModel] {
        list.map { r in
            r.requestId == requestId
                ? RecoveryRequestModel(
                    requestId: r.requestId, memberId: r.memberId, memberName: r.memberName, approverName: r.approverName,
                    stage: .cancelled, inProgress: false, canCancel: false, configLost: r.configLost, remaining: r.remaining
                )
                : r
        }
    }

    func cancel(requestId: String) async -> RecoveryFailure? {
        if let f = nextFailure { nextFailure = nil; return f }
        cancelled.append(requestId)
        current.incoming = replaceStage(current.incoming, requestId)
        current.approved = replaceStage(current.approved, requestId)
        return nil
    }

    func undo(requestId: String, secretKey: String, oldPassword: String) async -> RecoveryFailure? {
        if let f = nextFailure { nextFailure = nil; return f }
        guard let i = current.undos.firstIndex(where: { $0.requestId == requestId }) else { return .undoNotAvailable }
        undone.append((requestId, secretKey, oldPassword))
        // 選んだ完了より後(一覧では前)の完了も、まとめて無かったことになる
        current.undos.removeSubrange(0...i)
        return nil
    }
}

@MainActor
final class InMemoryRecoverySetupGateway: RecoverySetupGateway {
    var record: RecoveryRecordModel?
    var current: RecoveryOverviewModel
    var nextFailure: RecoveryFailure?
    var preview = RecoveryApprovalPreviewModel(memberName: "次郎", words: ["さくら", "みかん", "つくえ", "ひかり"])
    /// 設定に使えるマスターパスワード(違えば `wrongCredentials`)。
    var password = "correct horse battery staple"
    private(set) var approvedQrs: [String] = []

    init(_ overview: RecoveryOverviewModel = RecoveryOverviewModel()) { current = overview }

    private func take() -> RecoveryFailure? {
        defer { nextFailure = nil }
        return nextFailure
    }

    func overview() async -> Result<RecoveryOverviewModel, RecoveryFailure> {
        if let f = take() { return .failure(f) }
        return .success(current)
    }

    func setApprover(memberId: String, secretKey: String, masterPassword: String) async -> Result<RecoveryOverviewModel, RecoveryFailure> {
        if let f = take() { return .failure(f) }
        guard !masterPassword.isEmpty else { return .failure(.emptyPassword) }
        guard masterPassword == password else { return .failure(.wrongCredentials) }
        guard let c = current.candidates.first(where: { $0.memberId == memberId }) else { return .failure(.approverNotActive) }
        current.configured = true
        current.approverMemberId = c.memberId
        current.approverName = c.displayName
        current.approverIsServerAdmin = c.isServerAdmin
        current.approverInactive = false
        current.configuredAt = Date()
        return .success(current)
    }

    func remove() async -> Result<RecoveryOverviewModel, RecoveryFailure> {
        if let f = take() { return .failure(f) }
        current.configured = false
        current.approverMemberId = nil
        current.approverName = nil
        current.approverIsServerAdmin = false
        current.configuredAt = nil
        return .success(current)
    }

    func previewApproval(recoveryQr: String) async -> Result<RecoveryApprovalPreviewModel, RecoveryFailure> {
        if let f = take() { return .failure(f) }
        guard recoveryQr.hasPrefix("gkx://recover?") else { return .failure(.invalidQr) }
        return .success(preview)
    }

    func approve(recoveryQr: String) async -> RecoveryFailure? {
        if let f = take() { return f }
        approvedQrs.append(recoveryQr)
        return nil
    }
}

@MainActor
final class InMemoryRecoveryNewDeviceBackend: RecoveryNewDeviceBackend {
    var ticket: RecoveryTicketModel?
    var beginFailure: RecoveryFailure?
    var finishResult: Result<KitSaveDriver, RecoveryFailure> = .failure(.notAvailableYet)
    private(set) var abandoned = 0
    private(set) var finishCalls: [(password: String, deviceName: String)] = []

    func pending() -> RecoveryTicketModel? { ticket }

    func begin(connectQr: String) -> Result<RecoveryTicketModel, RecoveryFailure> {
        if let f = beginFailure { return .failure(f) }
        let t = RecoveryTicketModel(serverHost: "example.ts.net", recoveryQr: "gkx://recover?v=1&m=m&r=r&e=e", words: ["さくら", "みかん", "つくえ", "ひかり"], startedAt: Date())
        ticket = t
        return .success(t)
    }

    func abandon() {
        abandoned += 1
        ticket = nil
    }

    func finish(newPassword: String, deviceName: String) async -> Result<KitSaveDriver, RecoveryFailure> {
        finishCalls.append((newPassword, deviceName))
        if case .success = finishResult { ticket = nil }
        return finishResult
    }
}
