import Foundation
import GkxApp

/// 管理操作の口。実体は Kotlin の `AdminTools`(`KotlinAdminGateway`)。ViewModel はこの口だけを見る。
@MainActor
protocol AdminGateway {
    /// この端末の ID(「この端末」の表示と、自分の端末の無効化の注意に使う)。
    var thisDeviceId: String { get }
    func inviteMember() async -> Result<InviteInfo, AdminFailure>
    func pendingMembers() async -> Result<[PendingMemberInfo], AdminFailure>
    func approve(memberId: String, confirmedFingerprint: String) async -> Result<Void, AdminFailure>
    func devices() async -> Result<[DeviceInfo], AdminFailure>
    /// 直近の復旧(0 件か 1 件)。
    func recentRecoveries() async -> Result<[RecoveryRecordInfo], AdminFailure>
    /// サーバーのセルフチェックの結果(FR-028)。結果の無いサーバー(古いサーバー・未確認)では nil。
    func serverHealth() async -> Result<ServerHealthInfo?, AdminFailure>
    func revoke(deviceId: String) async -> Result<RevocationInfo, AdminFailure>
    func prepareRestore() async -> Result<RestoreDraftInfo, AdminFailure>
    func declareRestore(draft: RestoreDraftInfo, confirmedCode: String, checklistAcknowledged: Bool) async -> Result<RestoreOutcome, AdminFailure>
}

extension AdminFailure {
    /// Kotlin の `AdminError` から。
    init(kotlin error: GkxApp.AdminError) {
        switch error {
        case is AdminErrorNotAdmin: self = .notAdmin
        case is AdminErrorAdminKeyUnavailable: self = .adminKeyUnavailable
        case is AdminErrorLastActiveDevice: self = .lastActiveDevice
        case is AdminErrorNotFound: self = .notFound
        case is AdminErrorNotPending: self = .notPending
        case is AdminErrorFingerprintMismatch: self = .fingerprintMismatch
        case is AdminErrorNotRestored: self = .notRestored
        case is AdminErrorRestoreMismatch: self = .restoreMismatch
        case is AdminErrorConfirmCodeMismatch: self = .confirmCodeMismatch
        case is AdminErrorServerIdMismatch: self = .serverIdMismatch
        case let e as AdminErrorInvalidInput: self = .invalidInput(e.field)
        case is AdminErrorApi: self = .communication
        default: self = .unexpected
        }
    }
}

/// `UnlockedVault.admin` を包む実装。Kotlin の `suspend` は Swift では `async throws`、結果は `AdminResultOk` / `AdminResultErr`。
@MainActor
final class KotlinAdminGateway: AdminGateway {
    private let tools: AdminTools
    let thisDeviceId: String

    init(tools: AdminTools, thisDeviceId: String) {
        self.tools = tools
        self.thisDeviceId = thisDeviceId
    }

    /// 管理者の端末なら、解錠中の保管庫から作る。管理者でない・解錠中でないときは nil。
    static func make(from state: AppState?) -> KotlinAdminGateway? {
        guard let unlocked = state as? AppStateUnlocked, let admin = unlocked.vault.admin else { return nil }
        return KotlinAdminGateway(tools: admin, thisDeviceId: unlocked.vault.deviceId)
    }

    private func unwrap<T>(_ call: () async throws -> AdminResult?, _ map: (AnyObject) -> T?) async -> Result<T, AdminFailure> {
        do {
            let r = try await call()
            if let ok = r as? AdminResultOk<AnyObject>, let v = ok.value, let mapped = map(v) { return .success(mapped) }
            if let err = r as? AdminResultErr { return .failure(AdminFailure(kotlin: err.error)) }
            return .failure(.unexpected)
        } catch {
            return .failure(.unexpected)
        }
    }

    private func date(_ seconds: Int64) -> Date { Date(timeIntervalSince1970: TimeInterval(seconds)) }

    func inviteMember() async -> Result<InviteInfo, AdminFailure> {
        await unwrap({ try await tools.members.inviteMember(expiresInSeconds: nil) }) { v in
            guard let i = v as? MemberInvite else { return nil }
            return InviteInfo(qr: i.qr, expiresAt: self.date(i.expiresAt))
        }
    }

    func pendingMembers() async -> Result<[PendingMemberInfo], AdminFailure> {
        await unwrap({ try await tools.members.pendingMembers() }) { v in
            guard let list = v as? [PendingMember] else { return nil }
            return list.map { PendingMemberInfo(id: $0.member.id, displayName: $0.member.displayName, fingerprintWords: $0.fingerprintWords) }
        }
    }

    func approve(memberId: String, confirmedFingerprint: String) async -> Result<Void, AdminFailure> {
        await unwrap({ try await tools.members.approve(memberId: memberId, confirmedFingerprint: confirmedFingerprint) }) { _ in () }
    }

    func devices() async -> Result<[DeviceInfo], AdminFailure> {
        await unwrap({ try await tools.devices.devices() }) { v in
            guard let list = v as? [DeviceListing] else { return nil }
            return list.map { l in
                DeviceInfo(
                    id: l.device.id, name: l.device.name, memberDisplayName: l.memberDisplayName, memberRole: l.memberRole,
                    active: l.device.active, lastSeen: l.device.lastSeen.map { self.date($0.int64Value) },
                    isThisDevice: l.device.id == self.thisDeviceId
                )
            }
        }
    }

    func recentRecoveries() async -> Result<[RecoveryRecordInfo], AdminFailure> {
        await unwrap({ try await tools.members.recentRecoveries() }) { v in
            guard let list = v as? [RecentRecovery] else { return nil }
            return list.map { r in
                RecoveryRecordInfo(at: r.at.map { self.date($0.int64Value) }, memberDisplayName: r.memberDisplayName, deviceName: r.deviceName)
            }
        }
    }

    func serverHealth() async -> Result<ServerHealthInfo?, AdminFailure> {
        // 判定(異常の項目・件数・結果の有無)は Kotlin の `ServerHealth` が済ませている。ここは値を写すだけ。
        // 見張り(`ServerHealthMonitor`)を通して読むので、一覧の「管理」の入口の印もそろう
        await unwrap({ try await tools.health.read() }) { v -> ServerHealthInfo?? in
            guard let h = v as? ServerHealth else { return nil }
            guard h.reported, let at = h.checkedAt else { return .some(nil) }
            return ServerHealthInfo(
                checkedAt: self.date(at.int64Value),
                problems: h.problems.map { ServerHealthProblemInfo(id: $0.id, title: $0.title, code: $0.code, message: $0.message, fix: $0.fix) }
            )
        }
    }

    func revoke(deviceId: String) async -> Result<RevocationInfo, AdminFailure> {
        await unwrap({ try await tools.devices.revoke(deviceId: deviceId) }) { v in
            guard let g = v as? RevocationGuidance else { return nil }
            return RevocationInfo(
                deviceName: g.device.name, memberDisplayName: g.memberDisplayName,
                passwordChangePrompt: g.passwordChangePrompt, dataNotErasableNotice: g.dataNotErasableNotice
            )
        }
    }

    func prepareRestore() async -> Result<RestoreDraftInfo, AdminFailure> {
        await unwrap({ try await tools.restore.prepare() }) { v in
            guard let d = v as? RestoreDeclarationDraft else { return nil }
            return RestoreDraftInfo(
                confirmCode: d.confirmCode, restoreEpoch: d.restoreEpoch, headSeq: d.headSeq,
                restoredAt: d.restoredAt.map { self.date($0.int64Value) }, alreadyDeclared: d.alreadyDeclared,
                loss: RestoreLossInfo(
                    localCursor: d.loss.localCursor, headSeq: d.loss.headSeq,
                    sameLineage: d.loss.sameLineage?.boolValue, changesAfterRestorePoint: d.loss.changesAfterRestorePoint?.int64Value
                ),
                checklist: d.checklist.map { RestoreChecklistItem(id: "\($0.kind)", title: $0.title, detail: $0.detail) },
                native: d
            )
        }
    }

    func declareRestore(draft: RestoreDraftInfo, confirmedCode: String, checklistAcknowledged: Bool) async -> Result<RestoreOutcome, AdminFailure> {
        guard let native = draft.native as? RestoreDeclarationDraft else { return .failure(.unexpected) }
        return await unwrap({
            try await tools.restore.declare(draft: native, confirmedCode: confirmedCode, checklistAcknowledged: checklistAcknowledged)
        }) { v in
            guard let d = v as? RestoreDeclared else { return nil }
            return RestoreOutcome(declaredAt: self.date(d.declaration.declaredAt), syncedThisDevice: d.sync != nil)
        }
    }
}
