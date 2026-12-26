import Foundation

/// 家族リカバリーの見張り(アプリに 1 つ)。起動時と前面への復帰で状態を読み、自分への進行中の要求(止められる)と、
/// 取り消せる完了を画面の上に出す。解錠は要らない(ロック中でも、端末が無効化された後でも読み続ける)。
@MainActor
final class RecoveryWatchModel: ObservableObject {
    @Published private(set) var status: RecoveryStatusModel?
    @Published private(set) var busy = false
    @Published var errorMessage: String?
    /// 復旧で作り直したキットの保存の確認(新しい端末で完了した直後。保存を確認するまで画面を覆う)。
    @Published var recoveredKit: RecoveredKitBackend?
    /// 取り消しの画面を出しているか。出しているあいだは、取り消せる完了が無くなっても帯を残す
    ///(画面は帯に付いているので、帯が消えると「取り消しました」を出す前に閉じてしまう)。
    @Published var undoPresented = false
    /// 家族のだれか(自分のほか)の進行中の復旧。同期のたびに読み直す(家族全員の端末に知らせる。ADR-004 判断 8)。
    @Published private(set) var familyNotices: [RecoveryNoticeModel] = []
    /// [familyNotices] を読んだ時点([uptime] の値)。
    private var familyReadAt: TimeInterval = 0

    private let gateway: () -> RecoveryWatchGateway?
    private let uptime: () -> TimeInterval
    /// 状態を読んだ時点([uptime] の値。壁時計は使わない)。
    private var readAt: TimeInterval = 0
    /// 読み直しの通し番号(後から始めた読み直しを、古い応答で上書きしない)。
    private var generation = 0

    /// スリープのあいだも進む、単調な時計(秒)。`ProcessInfo.systemUptime` はスリープ中に止まるので、
    /// 残り時間が実際より長く出る。壁時計と違い、利用者が時刻を変えても動かない。
    nonisolated static func continuousSeconds() -> TimeInterval {
        TimeInterval(clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW)) / 1_000_000_000
    }

    init(gateway: @escaping () -> RecoveryWatchGateway?, uptime: @escaping () -> TimeInterval = { RecoveryWatchModel.continuousSeconds() }) {
        self.gateway = gateway
        self.uptime = uptime
    }

    /// 帯を出すか。
    var showsBanner: Bool { alert != nil || !undos.isEmpty || undoPresented || !familyNotices.isEmpty }

    /// 家族の知らせを読み直す(通信しない。同期の状態が変わるたび・ロック・解錠で呼ぶ)。
    func refreshFamily() {
        let read = (gateway()?.familyInProgress ?? []).filter { !$0.isSelf }
        familyReadAt = uptime()
        if read != familyNotices { familyNotices = read }
    }

    /// 家族の知らせの文(本人向けの「止める」の帯とは別。止めるのは本人・承認者・管理者)。
    func familyMessage(_ n: RecoveryNoticeModel) -> String {
        let elapsed = Int64(max(0, uptime() - familyReadAt))
        let left = n.remaining(elapsed)
        let when = left > 0 ? "\(RecoveryRemainingText.text(seconds: left))で、新しい端末が保管庫を開けるようになります" : "待機の 48 時間が過ぎています"
        return "\(n.memberName)のアカウントの復旧が進んでいます(\(when))。本人に心当たりがあるか、確かめてください。"
    }

    /// 進行中の自分への要求。
    var alert: RecoveryRequestModel? { status?.alert }
    /// この端末が取り消せる完了(新しい順)。
    var undos: [RecoveryUndoModel] { status?.undos ?? [] }

    /// 状態を読んでからの経過秒数(残り時間は、これを Kotlin の `remainingSeconds` に渡して得る)。
    var elapsedSeconds: Int64 { Int64(max(0, uptime() - readAt)) }

    func refresh() async {
        refreshFamily()
        generation += 1
        let mine = generation
        guard let g = gateway() else { status = nil; return }
        let result = await g.status()
        guard mine == generation else { return }
        switch result {
        case .success(let s):
            readAt = uptime()
            status = s
        case .failure(let f):
            // 見張る相手が無い(未導入・無効化されて要求も無い)なら消す。通信の失敗では、前に読んだ内容を残す
            if f == .notEnrolled || f == .deviceRevoked || f == .memberDisabled { status = nil }
        }
    }

    /// 進行中の自分への要求の知らせ。
    func alertMessage(_ r: RecoveryRequestModel) -> String {
        switch r.stage {
        case .waiting:
            return "あなたのアカウントの復旧が進んでいます(承認者: \(r.approverName))。\(RecoveryRemainingText.text(seconds: r.remaining(elapsedSeconds)))で、新しい端末があなたの保管庫を開けるようになります。心当たりが無ければ、止めてください。"
        default:
            return "あなたのアカウントの復旧が進んでいます(承認者: \(r.approverName))。待機の 48 時間が過ぎ、新しい端末があなたの保管庫を開けるようになりました。心当たりが無ければ、すぐに止めてください。"
        }
    }

    /// 要求の残り時間の文(待機中だけ)。
    func remainingText(_ r: RecoveryRequestModel) -> String? {
        r.stage == .waiting ? RecoveryRemainingText.text(seconds: r.remaining(elapsedSeconds)) : nil
    }

    func remainingText(_ n: RecoveryNoticeModel) -> String { RecoveryRemainingText.text(seconds: n.remaining(elapsedSeconds)) }

    @discardableResult
    func cancel(requestId: String) async -> Bool {
        guard let g = gateway() else { return false }
        busy = true
        defer { busy = false }
        if let f = await g.cancel(requestId: requestId) {
            errorMessage = f.message
            await refresh()
            return false
        }
        await refresh()
        return true
    }

    /// 完了を取り消す。`oldPassword` は、選んだ完了の直前のマスターパスワード。
    func undo(requestId: String, secretKey: String, oldPassword: String) async -> RecoveryFailure? {
        guard let g = gateway() else { return .notEnrolled }
        busy = true
        defer { busy = false }
        let f = await g.undo(requestId: requestId, secretKey: secretKey, oldPassword: oldPassword)
        await refresh()
        return f
    }
}

/// 取り消しの画面(どの完了を取り消すか・前のパスワード)。
@MainActor
final class RecoveryUndoViewModel: ObservableObject {
    @Published var selected: String?
    @Published var oldPassword = ""
    @Published var secretKey = ""
    /// 端末に SK が無かった(入力してもらう)。
    @Published private(set) var needsSecretKey = false
    @Published private(set) var failure: RecoveryFailure?
    @Published private(set) var done = false

    private let watch: RecoveryWatchModel

    init(watch: RecoveryWatchModel) {
        self.watch = watch
        selected = watch.undos.first?.requestId
    }

    var undos: [RecoveryUndoModel] { watch.undos }
    var busy: Bool { watch.busy }
    var canSubmit: Bool { !busy && !done && selected != nil && !oldPassword.isEmpty }

    /// 選んだ完了より後に、まとめて無かったことになる完了の数(一覧は新しい順)。
    var laterCount: Int {
        guard let s = selected, let i = undos.firstIndex(where: { $0.requestId == s }) else { return 0 }
        return i
    }

    /// 取り消すと何が起きるか(選んだ完了によって変わる)。
    var consequence: String {
        var text = "取り消すと、資格情報は選んだ復旧の直前に戻り、その復旧で登録された端末は使えなくなります。入力するのは、選んだ復旧の直前のマスターパスワードです。"
        if laterCount > 0 {
            text += "選んだ復旧より後の \(laterCount) 件の復旧も、まとめて無かったことになります。"
        }
        return text
    }

    func submit() async {
        guard canSubmit, let id = selected else { return }
        failure = nil
        let f = await watch.undo(requestId: id, secretKey: secretKey, oldPassword: oldPassword)
        oldPassword = ""
        if let f {
            failure = f
            if f == .invalidSecretKey { needsSecretKey = true }
        } else {
            secretKey = ""
            done = true
        }
    }
}

/// 家族リカバリーの設定の画面(承認者 1 人)。
@MainActor
final class RecoverySetupViewModel: ObservableObject {
    @Published private(set) var overview: RecoveryOverviewModel?
    @Published private(set) var record: RecoveryRecordModel?
    @Published private(set) var loadFailure: RecoveryFailure?
    @Published private(set) var busy = false
    @Published var errorMessage: String?
    @Published var selected: String?
    @Published var password = ""
    @Published var secretKey = ""
    /// 端末に SK が無かった(入力してもらう)。
    @Published private(set) var needsSecretKey = false

    private let gateway: RecoverySetupGateway

    init(gateway: RecoverySetupGateway) { self.gateway = gateway }

    /// サーバーの管理者を承認者に選ぶときの注意(禁止はしない)。
    static let adminWarning = "サーバーを管理している人です。できれば、異なる人にしてください。サーバーの管理者と承認者が同じ人だと、その人だけであなたの保管庫を開けてしまいます。"

    var selectedCandidate: ApproverCandidateModel? { overview?.candidates.first { $0.memberId == selected } }
    /// 選んだ人が管理者なら注意を出す。
    var selectionWarning: String? { selectedCandidate?.isServerAdmin == true ? Self.adminWarning : nil }
    /// 設定済みの承認者が管理者なら、注意を出し続ける。
    var configuredWarning: String? { overview?.configured == true && overview?.approverIsServerAdmin == true ? Self.adminWarning : nil }

    var canSubmit: Bool {
        !busy && selected != nil && !password.isEmpty && selected != overview?.approverMemberId
    }

    func load() async {
        record = gateway.record
        switch await gateway.overview() {
        case .success(let o):
            overview = o
            loadFailure = nil
        case .failure(let f):
            loadFailure = f
        }
    }

    func submit() async {
        guard canSubmit, let id = selected else { return }
        busy = true
        defer { busy = false }
        let r = await gateway.setApprover(memberId: id, secretKey: secretKey, masterPassword: password)
        password = ""
        switch r {
        case .success(let o):
            overview = o
            selected = nil
            secretKey = ""
            needsSecretKey = false
        case .failure(let f):
            if f == .invalidSecretKey { needsSecretKey = true }
            errorMessage = f.message
        }
    }

    func remove() async {
        busy = true
        defer { busy = false }
        switch await gateway.remove() {
        case .success(let o): overview = o
        case .failure(let f): errorMessage = f.message
        }
    }
}

/// 承認者の端末: 復旧の QR を読み、照合の語を見比べてから承認する。
@MainActor
final class RecoveryApproveViewModel: ObservableObject {
    enum Step: Equatable {
        case scan
        case confirm(RecoveryApprovalPreviewModel)
        case approved(memberName: String)
    }

    @Published private(set) var step: Step = .scan
    @Published private(set) var busy = false
    @Published private(set) var failure: RecoveryFailure?
    /// 「本人が目の前に居て、語が同じ」を確かめた。
    @Published var confirmed = false
    #if DEBUG
    /// DEBUG のテスト用: 復旧の QR の文字列を貼る欄(本番ビルドには無い)。
    @Published var pastedQr = ""
    #endif

    private let gateway: RecoverySetupGateway
    private var qr: String?
    /// 拒否した QR は、エラーを閉じるまで再処理しない(カメラは同じコードを連続で返す)。
    private var rejectedCode: String?

    init(gateway: RecoverySetupGateway) { self.gateway = gateway }

    var canApprove: Bool {
        if case .confirm = step { return confirmed && !busy }
        return false
    }

    func dismissFailure() {
        failure = nil
        rejectedCode = nil
    }

    func handleScannedCode(_ text: String) async {
        guard step == .scan, !busy, text != rejectedCode else { return }
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        busy = true
        defer { busy = false }
        switch await gateway.previewApproval(recoveryQr: trimmed) {
        case .success(let p):
            qr = trimmed
            failure = nil
            confirmed = false
            step = .confirm(p)
        case .failure(let f):
            failure = f
            rejectedCode = text
        }
    }

    /// 語が違った・本人が居ない: 承認せずに読み取りへ戻る。
    func reject() {
        qr = nil
        confirmed = false
        step = .scan
    }

    func approve() async {
        guard canApprove, case .confirm(let p) = step, let qr else { return }
        busy = true
        defer { busy = false }
        if let f = await gateway.approve(recoveryQr: qr) {
            failure = f
        } else {
            self.qr = nil
            step = .approved(memberName: p.memberName)
        }
    }
}

/// 新しい端末: 承認者の QR を読む → 復旧の QR を承認者に見せる → 48 時間後に新しいパスワードで完了する。
@MainActor
final class RecoveryNewDeviceViewModel: ObservableObject {
    @Published private(set) var ticket: RecoveryTicketModel?
    @Published private(set) var failure: RecoveryFailure?
    @Published private(set) var busy = false
    /// 完了した(キットの保存の画面へ。画面の切り替えは Kotlin の状態の変化で起きる)。
    @Published private(set) var succeeded = false
    @Published var password = ""
    @Published var passwordConfirm = ""
    @Published var deviceName: String
    #if DEBUG
    /// DEBUG のテスト用: 承認者の QR の文字列を貼る欄(本番ビルドには無い)。
    @Published var pastedQr = ""
    #endif

    private let backend: RecoveryNewDeviceBackend
    private let onCompleted: (KitSaveDriver) -> Void
    private var rejectedCode: String?

    init(backend: RecoveryNewDeviceBackend, deviceName: String = PlatformDevice.name, onCompleted: @escaping (KitSaveDriver) -> Void) {
        self.backend = backend
        self.deviceName = deviceName
        self.onCompleted = onCompleted
        ticket = backend.pending()
    }

    var strength: PasswordStrength { PasswordStrength.evaluate(password) }
    var passwordsMatch: Bool { !passwordConfirm.isEmpty && password == passwordConfirm }
    var canFinish: Bool {
        !busy && !succeeded && ticket != nil && !password.isEmpty && passwordsMatch && !deviceName.trimmingCharacters(in: .whitespaces).isEmpty
    }

    func dismissFailure() {
        failure = nil
        rejectedCode = nil
    }

    func handleScannedCode(_ text: String) {
        guard ticket == nil, !busy, text != rejectedCode else { return }
        switch backend.begin(connectQr: text.trimmingCharacters(in: .whitespacesAndNewlines)) {
        case .success(let t):
            failure = nil
            ticket = t
        case .failure(let f):
            failure = f
            rejectedCode = text
        }
    }

    /// 始めた復旧をやめる(この端末の控えを消す。承認済みの要求は、承認者か本人のほかの端末で止める)。
    func abandon() {
        guard !busy, !succeeded else { return }
        backend.abandon()
        ticket = nil
        password = ""
        passwordConfirm = ""
        failure = nil
    }

    func finish() async {
        guard canFinish else { return }
        busy = true
        failure = nil
        let r = await backend.finish(newPassword: password, deviceName: deviceName.trimmingCharacters(in: .whitespaces))
        busy = false
        switch r {
        case .success(let kit):
            password = ""
            passwordConfirm = ""
            succeeded = true
            onCompleted(kit)
        case .failure(let f):
            failure = f
            // 応答を失ったとき(完了の確認のやり直し)は、同じパスワードでもう一度呼べるよう残す
            if f != .completionUnconfirmed {
                password = ""
                passwordConfirm = ""
            }
        }
    }
}
