import Foundation
import GkxApp

extension RecoveryFailure {
    /// Kotlin の `RecoveryError` から。
    init(kotlin e: RecoveryError) {
        switch e {
        case is RecoveryErrorLocked: self = .locked
        case is RecoveryErrorDeviceKeyUnavailable: self = .deviceKeyUnavailable
        case is RecoveryErrorRosterUnavailable: self = .rosterUnavailable
        case is RecoveryErrorApproverNotActive: self = .approverNotActive
        case is RecoveryErrorWrongCredentials: self = .wrongCredentials
        case is RecoveryErrorInvalidSecretKey: self = .invalidSecretKey
        case is RecoveryErrorEmptyPassword: self = .emptyPassword
        case is RecoveryErrorInvalidQr: self = .invalidQr
        case is RecoveryErrorNotApprover: self = .notApprover
        case is RecoveryErrorShareUnusable: self = .shareUnusable
        case is RecoveryErrorBadEphemeralKey: self = .badEphemeralKey
        case is RecoveryErrorRequestExists: self = .requestExists
        case is RecoveryErrorRequestClosed: self = .requestClosed
        case is RecoveryErrorRequestNotFound: self = .requestNotFound
        case is RecoveryErrorNoPendingRecovery: self = .noPendingRecovery
        case is RecoveryErrorNotAvailableYet: self = .notAvailableYet
        case is RecoveryErrorMaterialRejected: self = .materialRejected
        case is RecoveryErrorMaterialUnreadable: self = .materialUnreadable
        case is RecoveryErrorCompletionRejected: self = .completionRejected
        case is RecoveryErrorCompletionUnconfirmed: self = .completionUnconfirmed
        case is RecoveryErrorUndoNotAvailable: self = .undoNotAvailable
        case is RecoveryErrorMemberDisabled: self = .memberDisabled
        case is RecoveryErrorDeviceRevoked: self = .deviceRevoked
        case is RecoveryErrorNotEnrolled: self = .notEnrolled
        case is RecoveryErrorOutOfDate: self = .outOfDate
        case is RecoveryErrorRateLimited: self = .rateLimited
        case is RecoveryErrorKdfParamsOutOfRange: self = .kdfParamsOutOfRange
        case let c as RecoveryErrorConnection: self = .connection(OnboardingMapper.failure(c.error))
        case is RecoveryErrorApi: self = .network
        default: self = .other
        }
    }
}

/// Kotlin の結果(`RecoveryResult`)と型を Swift の値に写す。
@MainActor
enum RecoveryMapper {
    static func date(_ unixSeconds: Int64) -> Date { Date(timeIntervalSince1970: TimeInterval(unixSeconds)) }

    /// `RecoveryResult` を `Result` に。Kotlin の例外(取り消しなど)は `other` に倒す。
    static func unwrap<T>(_ call: () async throws -> RecoveryResult?, _ map: (Any?) -> T?) async -> Result<T, RecoveryFailure> {
        let result: RecoveryResult?
        do { result = try await call() } catch { return .failure(.other) }
        return unwrap(result, map)
    }

    static func unwrap<T>(_ result: RecoveryResult?, _ map: (Any?) -> T?) -> Result<T, RecoveryFailure> {
        if let err = result as? RecoveryResultErr { return .failure(RecoveryFailure(kotlin: err.error)) }
        guard let ok = result as? RecoveryResultOk<AnyObject>, let value = map(ok.value) else { return .failure(.other) }
        return .success(value)
    }

    static func failure(_ call: () async throws -> RecoveryResult?) async -> RecoveryFailure? {
        let r: Result<Bool, RecoveryFailure> = await unwrap(call) { _ in true }
        if case .failure(let f) = r { return f }
        return nil
    }

    static func stage(_ s: RecoveryStage) -> RecoveryStageModel {
        switch s {
        case .waiting: return .waiting
        case .ready: return .ready
        case .collected: return .collected
        case .cancelled: return .cancelled
        case .completed: return .completed
        case .expired: return .expired
        default: return .unknown
        }
    }

    static func name(_ displayName: String?, memberId: String) -> String { displayName ?? "メンバー \(memberId.prefix(8))" }

    static func request(_ v: RecoveryRequestView, selfMemberId: String?) -> RecoveryRequestModel {
        RecoveryRequestModel(
            requestId: v.requestId, memberId: v.memberId,
            memberName: v.memberId == selfMemberId ? "あなた" : name(v.memberDisplayName, memberId: v.memberId),
            approverName: v.approverMemberId == selfMemberId ? "あなた" : name(v.approverDisplayName, memberId: v.approverMemberId),
            stage: stage(v.stage), inProgress: v.stage.inProgress, canCancel: v.canCancel, configLost: v.configLost,
            remaining: { v.remainingSeconds(elapsedSinceReadSeconds: $0) }
        )
    }

    static func status(_ s: FamilyRecoveryStatus, selfMemberId: String?) -> RecoveryStatusModel {
        RecoveryStatusModel(
            incoming: s.incoming.map { request($0, selfMemberId: selfMemberId) },
            approved: s.approved.map { request($0, selfMemberId: selfMemberId) },
            family: s.family.map { n in
                RecoveryNoticeModel(
                    memberId: n.memberId, memberName: n.isSelf ? "あなた" : name(n.memberDisplayName, memberId: n.memberId), isSelf: n.isSelf,
                    remaining: { n.remainingSeconds(elapsedSinceReadSeconds: $0) }
                )
            },
            undos: s.undos.map { RecoveryUndoModel(requestId: $0.requestId, completedAt: date($0.completedAt), secondsLeft: $0.secondsLeft) },
            alert: s.alert.map { request($0, selfMemberId: selfMemberId) }
        )
    }

    static func ticket(_ t: FamilyRecoveryTicket) -> RecoveryTicketModel {
        RecoveryTicketModel(
            serverHost: URL(string: t.serverUrl)?.host ?? t.serverUrl, recoveryQr: t.recoveryQr, words: t.words, startedAt: date(t.startedAt)
        )
    }
}

/// `AppRuntime` の見張り・停止・取り消しを包む。解錠は要らない(ロック中・無効化された本人の端末でも呼べる)。
@MainActor
final class KotlinRecoveryWatchGateway: RecoveryWatchGateway {
    private let runtime: AppRuntime

    init(runtime: AppRuntime) { self.runtime = runtime }

    /// 自分のメンバー ID(解錠中だけ分かる。分からなくても、本人への要求は `incoming` で区別できる)。
    private var selfMemberId: String? { (runtime.currentState as? AppStateUnlocked)?.vault.memberId }

    var familyInProgress: [RecoveryNoticeModel] {
        guard let vault = (runtime.currentState as? AppStateUnlocked)?.vault else { return [] }
        return vault.familyRecoveriesInProgress.map { p in
            let left = p.secondsUntilAvailable
            return RecoveryNoticeModel(
                memberId: p.memberId,
                memberName: p.isSelf ? "あなた" : RecoveryMapper.name(p.memberDisplayName, memberId: p.memberId), isSelf: p.isSelf,
                remaining: { max(0, left - max(0, $0)) }
            )
        }
    }

    func status() async -> Result<RecoveryStatusModel, RecoveryFailure> {
        let me = selfMemberId
        return await RecoveryMapper.unwrap({ try await runtime.familyRecoveryStatus() }) { value in
            (value as? FamilyRecoveryStatus).map { RecoveryMapper.status($0, selfMemberId: me) }
        }
    }

    func cancel(requestId: String) async -> RecoveryFailure? {
        await RecoveryMapper.failure { try await runtime.cancelFamilyRecovery(requestId: requestId) }
    }

    func undo(requestId: String, secretKey: String, oldPassword: String) async -> RecoveryFailure? {
        await RecoveryMapper.failure { try await runtime.undoFamilyRecoveryOf(requestId: requestId, secretKey: secretKey, oldPassword: oldPassword) }
    }
}

/// `UnlockedVault` の設定・承認を包む。
@MainActor
final class KotlinRecoverySetupGateway: RecoverySetupGateway {
    private let vault: UnlockedVault

    init(vault: UnlockedVault) { self.vault = vault }

    var record: RecoveryRecordModel? {
        vault.familyRecoveryRecord.map {
            RecoveryRecordModel(recoveredAt: RecoveryMapper.date($0.recoveredAt), undoneAt: $0.undoneAt.map { RecoveryMapper.date($0.int64Value) })
        }
    }

    private func overviewModel(_ value: Any?) -> RecoveryOverviewModel? {
        guard let o = value as? FamilyRecoveryOverview else { return nil }
        return RecoveryOverviewModel(
            configured: o.configured, approverMemberId: o.approverMemberId,
            approverName: o.approverMemberId.map { RecoveryMapper.name(o.approverDisplayName, memberId: $0) },
            approverIsServerAdmin: o.approverIsServerAdmin, approverInactive: o.approverInactive,
            configuredAt: o.configuredAt.map { RecoveryMapper.date($0.int64Value) }, canConfigure: o.canConfigure,
            candidates: o.candidates.map { ApproverCandidateModel(memberId: $0.memberId, displayName: $0.displayName, isServerAdmin: $0.isServerAdmin) },
            approverFor: o.approverFor.map {
                ApproverForModel(memberId: $0.memberId, name: RecoveryMapper.name($0.displayName, memberId: $0.memberId), connectQr: vault.connectQrForMember(memberId: $0.memberId))
            }
        )
    }

    func overview() async -> Result<RecoveryOverviewModel, RecoveryFailure> {
        let result = await RecoveryMapper.unwrap({ try await vault.familyRecoveryOverview() }, overviewModel)
        // 承認待ちの人には、サーバーが設定の読み取りを拒む(通信の失敗ではない)。承認待ちかどうかは Kotlin の判定(`SetupGuide`)を使う
        if case .failure(.network) = result, !vault.isLocked,
           let guide = try? await vault.setupGuide(autoFillEnabled: true), guide.approver == .waitingForApproval {
            return .failure(.awaitingApproval)
        }
        return result
    }

    func setApprover(memberId: String, secretKey: String, masterPassword: String) async -> Result<RecoveryOverviewModel, RecoveryFailure> {
        await RecoveryMapper.unwrap({
            try await vault.setFamilyRecoveryApprover(approverMemberId: memberId, secretKey: secretKey, masterPassword: masterPassword)
        }, overviewModel)
    }

    func remove() async -> Result<RecoveryOverviewModel, RecoveryFailure> {
        await RecoveryMapper.unwrap({ try await vault.removeFamilyRecovery() }, overviewModel)
    }

    func previewApproval(recoveryQr: String) async -> Result<RecoveryApprovalPreviewModel, RecoveryFailure> {
        await RecoveryMapper.unwrap({ try await vault.previewRecoveryApproval(recoveryQr: recoveryQr) }) { value in
            (value as? RecoveryApprovalPreview).map { RecoveryApprovalPreviewModel(memberName: $0.memberDisplayName, words: $0.words) }
        }
    }

    func approve(recoveryQr: String) async -> RecoveryFailure? {
        await RecoveryMapper.failure { try await vault.approveRecovery(recoveryQr: recoveryQr) }
    }
}

/// `AppSetup` の新しい端末の口を包む。
@MainActor
final class LiveRecoveryNewDeviceBackend: RecoveryNewDeviceBackend {
    private let setup: AppSetup

    init(setup: AppSetup) { self.setup = setup }

    func pending() -> RecoveryTicketModel? { setup.pendingFamilyRecovery().map(RecoveryMapper.ticket) }

    func begin(connectQr: String) -> Result<RecoveryTicketModel, RecoveryFailure> {
        RecoveryMapper.unwrap(setup.beginFamilyRecovery(connectQr: connectQr)) { ($0 as? FamilyRecoveryTicket).map(RecoveryMapper.ticket) }
    }

    func abandon() { setup.abandonFamilyRecovery() }

    func finish(newPassword: String, deviceName: String) async -> Result<KitSaveDriver, RecoveryFailure> {
        await RecoveryMapper.unwrap({
            try await setup.finishFamilyRecovery(newPassword: newPassword, deviceName: deviceName, enableBiometrics: LAContextAuthenticator().canEvaluate())
        }) { value in
            (value as? FamilyRecoveryDone).map { KotlinKitSaveDriver(kit: $0.kit) }
        }
    }
}

/// 復旧で作り直したキットの保存の確認(Kotlin の `KitSaveFlow`。照合は Kotlin が行う)。
@MainActor
final class KotlinKitSaveDriver: KitSaveDriver {
    private let flow: KitSaveFlow
    let kit: KitSnapshot

    init(kit: RecoveryKit) {
        flow = KitSaveFlow(kit: kit)
        self.kit = KitSnapshot(
            printableText: kit.printableText(), connectQrPayload: kit.connectQrPayload(),
            secretKey: kit.secretKeyDisplay, recoveryCode: kit.recoveryCodeDisplay
        )
    }

    var stage: KitStage { OnboardingMapper.stage(flow.state) }

    func markSaved(_ choice: KitSaveChoice) {
        switch choice {
        case .printed: flow.markSaved(method: .printed)
        case .file: flow.markSaved(method: .file)
        case .other: flow.markSaved(method: .other)
        }
    }

    func confirm(secretKey: String, recoveryCode: String) { flow.confirm(enteredSecretKey: secretKey, enteredRecoveryCode: recoveryCode) }
    func restart() { flow.restart() }
    func back() { flow.back() }
}
