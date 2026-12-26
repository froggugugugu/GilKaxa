import Combine
import Foundation

/// 「家族と端末」画面(承認待ち・端末の一覧・招待・無効化)の状態。
@MainActor
final class AdminViewModel: ObservableObject {
    enum LoadState: Equatable {
        case idle, loading, loaded
        case failed(AdminFailure)
    }

    private let gateway: AdminGateway

    @Published private(set) var loadState: LoadState = .idle
    @Published private(set) var pending: [PendingMemberInfo] = []
    @Published private(set) var devices: [DeviceInfo] = []
    @Published private(set) var recoveries: [RecoveryRecordInfo] = []
    /// 直近の復旧を読めなかった(補助の情報なので、承認待ち・端末の一覧は出したまま、この節だけ失敗を出す)。
    @Published private(set) var recoveryError: AdminFailure?
    /// サーバーのセルフチェックの結果(FR-028)。nil は「出すものが無い」(結果の無いサーバー・読めなかった)。
    /// 読めなかったときは、同じ応答から作る承認待ち・端末の一覧の失敗が画面に出る。
    @Published private(set) var health: ServerHealthInfo?

    // 招待
    @Published private(set) var invite: InviteInfo?
    @Published private(set) var inviteBusy = false
    @Published private(set) var inviteError: AdminFailure?

    // 端末の無効化
    /// 確認ダイアログの対象。nil でなければ確認を出す。
    @Published var revokeCandidate: DeviceInfo?
    @Published private(set) var revokingDeviceId: String?
    @Published private(set) var revokeError: AdminFailure?
    /// 無効化に成功した後の案内(パスワード変更を促す・端末内データは消せない。FR-011)。
    @Published var guidance: RevocationInfo?

    init(gateway: AdminGateway) {
        self.gateway = gateway
    }

    var thisDeviceId: String { gateway.thisDeviceId }

    /// 承認待ちと端末の一覧を取り直す。
    func reload() async {
        loadState = .loading
        let p = await gateway.pendingMembers()
        let d = await gateway.devices()
        let r = await gateway.recentRecoveries()
        switch r {
        case .success(let recs): recoveries = recs; recoveryError = nil
        case .failure(let e): recoveries = []; recoveryError = e
        }
        switch await gateway.serverHealth() {
        case .success(let h): health = h
        case .failure: health = nil
        }
        switch (p, d) {
        case (.success(let members), .success(let devs)):
            pending = members
            devices = devs
            loadState = .loaded
        case (.failure(let e), _), (_, .failure(let e)):
            loadState = .failed(e)
        }
    }

    // MARK: 招待

    func createInvite() async {
        inviteBusy = true
        inviteError = nil
        defer { inviteBusy = false }
        switch await gateway.inviteMember() {
        case .success(let i): invite = i
        case .failure(let e): invite = nil; inviteError = e
        }
    }

    /// 画面を離れるとき。招待 QR は画面に残さない。
    func clearInvite() {
        invite = nil
        inviteError = nil
    }

    // MARK: 端末の無効化

    /// 無効化の確認を出す。すでに無効の端末は対象にしない。
    func requestRevoke(_ device: DeviceInfo) {
        guard device.active, !device.isThisDevice, revokingDeviceId == nil else { return }
        revokeError = nil
        revokeCandidate = device
    }

    func cancelRevoke() { revokeCandidate = nil }

    /// 確認のうえで無効化する。成功したら案内を出し、一覧を取り直す。
    func confirmRevoke() async {
        guard let device = revokeCandidate else { return }
        await confirmRevoke(device)
    }

    /// 確認ダイアログが示していた端末を無効化する。ダイアログは閉じる時点で `cancelRevoke()`(候補を nil)を呼ぶので、
    /// ボタンの処理が走る頃には候補が消えている。そのため対象はダイアログから受け取る(T55 の XCUITest で見つかった)。
    func confirmRevoke(_ device: DeviceInfo) async {
        guard device.active, !device.isThisDevice, revokingDeviceId == nil else { return }
        revokeCandidate = nil
        revokingDeviceId = device.id
        revokeError = nil
        defer { revokingDeviceId = nil }
        switch await gateway.revoke(deviceId: device.id) {
        case .success(let g):
            guidance = g
            await reload()
        case .failure(let e):
            revokeError = e
        }
    }

    func dismissRevokeError() { revokeError = nil }
}

/// 承認の画面。公開鍵の指紋(単語列)を本人の画面と読み合わせ、同じだと確かめてから承認する。
@MainActor
final class ApprovalViewModel: ObservableObject {
    let member: PendingMemberInfo
    private let gateway: AdminGateway

    /// 管理者が「本人の画面と同じ単語だ」と確かめたか。
    @Published var confirmedMatch = false
    @Published private(set) var busy = false
    @Published private(set) var error: AdminFailure?
    @Published private(set) var approved = false
    /// 指紋が変わっていた(または古くなった)。この画面の単語列では承認できない。一覧を取り直して確かめ直す。
    @Published private(set) var stale = false

    init(member: PendingMemberInfo, gateway: AdminGateway) {
        self.member = member
        self.gateway = gateway
    }

    var canApprove: Bool { confirmedMatch && !busy && !approved && !stale }

    func approve() async {
        guard canApprove else { return }
        busy = true
        error = nil
        defer { busy = false }
        // 画面に表示していた単語列を、確認した値として渡す(Kotlin 側が承認の直前に取り直した公開鍵の指紋と照合する)
        switch await gateway.approve(memberId: member.id, confirmedFingerprint: member.fingerprintText) {
        case .success:
            approved = true
        case .failure(let e):
            error = e
            confirmedMatch = false
            if e == .fingerprintMismatch || e == .notPending || e == .notFound { stale = true }
        }
    }
}
