import Foundation
import GkxApp

extension VaultsError {
    /// Kotlin の `SharingError` から。
    init(kotlin e: SharingError) {
        switch e {
        case is SharingErrorLocked: self = .locked
        case is SharingErrorVaultNotFound: self = .vaultNotFound
        case is SharingErrorPersonalVault: self = .personalVault
        case is SharingErrorNotOwner: self = .notOwner
        case is SharingErrorNotMember: self = .notMember
        case is SharingErrorAlreadyMember: self = .alreadyMember
        case is SharingErrorRosterUnavailable: self = .rosterUnavailable
        case is SharingErrorMemberNotActive: self = .memberNotActive
        case is SharingErrorKeyUnavailable: self = .keyUnavailable
        case is SharingErrorOutOfDate: self = .outOfDate
        case is SharingErrorKeyWrapsMissing: self = .keyWrapsMissing
        case is SharingErrorVaultLimitReached: self = .vaultLimitReached
        case is SharingErrorOwnerCannotLeave: self = .ownerCannotLeave
        case is SharingErrorInvalidInput: self = .invalidName
        case is SharingErrorApi: self = .offline
        default: self = .failed
        }
    }

    /// アイテムの移動の失敗(Kotlin の `AppError`)から。
    init(kotlin e: AppError) {
        switch e {
        case is AppErrorLocked: self = .locked
        case is AppErrorReadOnly: self = .readOnly
        case is AppErrorNotFound: self = .vaultNotFound
        case is AppErrorUnreadable: self = .keyUnavailable
        default: self = .failed
        }
    }
}

/// `UnlockedVault`(Kotlin)の保管庫と共有の口を `VaultsGateway` に包む。
/// 持ち主・権限・足せる相手は Kotlin が決めた値(`isOwner` / `canEdit` / `shareCandidates`)をそのまま写す。
@MainActor
final class KotlinVaultsGateway: VaultsGateway {
    private let vault: UnlockedVault

    init(vault: UnlockedVault) { self.vault = vault }

    static func model(from v: VaultSummary) -> VaultModel {
        VaultModel(
            id: v.id, isPersonal: v.isPersonal, name: v.name, isOwner: v.isOwner, canEdit: v.canEdit,
            rotationPending: v.rotationPending, ownerChanged: v.ownerChanged, previousOwnerId: v.previousOwnerId,
            members: v.members.map {
                VaultMemberModel(
                    memberId: $0.memberId, displayName: $0.displayName, canEdit: $0.role === DomainVaultRole.editor,
                    isOwner: $0.isOwner, isSelf: $0.isSelf, active: $0.active
                )
            },
            color: v.color, icon: v.icon
        )
    }

    func vaults() -> [VaultModel] { vault.vaults().map(Self.model(from:)) }
    func vault(id: String) -> VaultModel? { vault.vault(vaultId: id).map(Self.model(from:)) }

    func shareCandidates(vaultId: String) -> [FamilyMemberModel] {
        vault.shareCandidates(vaultId: vaultId).map { FamilyMemberModel(memberId: $0.memberId, displayName: $0.displayName) }
    }

    func acknowledgeOwnerChange(vaultId: String) { vault.acknowledgeVaultOwnerChange(vaultId: vaultId) }

    static func review(from r: VaultPasswordReview) -> VaultReviewModel {
        VaultReviewModel(
            vaultId: r.vaultId, vaultName: r.vaultName, rotationPending: r.rotationPending, canEdit: r.canEdit,
            items: r.items.map {
                VaultReviewItemModel(vaultId: $0.vaultId, itemId: $0.itemId, isPasskey: $0.isPasskey, name: $0.name, username: $0.username, site: $0.site)
            }
        )
    }

    func passwordReviews() -> [VaultReviewModel] { vault.sharedVaultPasswordReviews().map(Self.review(from:)) }
    func passwordReview(vaultId: String) -> VaultReviewModel? { vault.sharedVaultPasswordReview(vaultId: vaultId).map(Self.review(from:)) }

    /// `SharingResult` を Swift の `throws` に。Kotlin の例外(取り消しなど)は「操作できませんでした」に倒す。
    @discardableResult
    private func unwrap(_ call: () async throws -> SharingResult?) async throws -> Any? {
        let result: SharingResult?
        do { result = try await call() } catch { throw VaultsError.failed }
        if let err = result as? SharingResultErr { throw VaultsError(kotlin: err.error) }
        guard let ok = result as? SharingResultOk<AnyObject> else { throw VaultsError.failed }
        return ok.value
    }

    func vaultColorChoices() -> [String] { vault.vaultColorChoices() }
    func vaultIconChoices() -> [String] { vault.vaultIconChoices() }

    func createSharedVault(name: String, color: String?, icon: String?) async throws -> String {
        guard let id = try await unwrap({ try await vault.createSharedVault(name: name, color: color, icon: icon) }) as? String else { throw VaultsError.failed }
        return id
    }

    func addMember(vaultId: String, memberId: String, canEdit: Bool) async throws {
        try await unwrap { try await vault.addVaultMember(vaultId: vaultId, memberId: memberId, canEdit: canEdit) }
    }

    func changeRole(vaultId: String, memberId: String, canEdit: Bool) async throws {
        try await unwrap { try await vault.changeVaultMemberRole(vaultId: vaultId, memberId: memberId, canEdit: canEdit) }
    }

    func removeMember(vaultId: String, memberId: String) async throws {
        try await unwrap { try await vault.removeVaultMember(vaultId: vaultId, memberId: memberId) }
    }

    func leave(vaultId: String) async throws {
        try await unwrap { try await vault.leaveVault(vaultId: vaultId) }
    }

    func rotateKey(vaultId: String) async throws {
        try await unwrap { try await vault.rotateVaultKey(vaultId: vaultId) }
    }

    func moveItem(vaultId: String, itemId: String, toVaultId: String) throws -> String {
        let r = vault.moveItem(vaultId: vaultId, itemId: itemId, toVaultId: toVaultId)
        if let err = r as? AppResultErr { throw VaultsError(kotlin: err.error) }
        guard let id = (r as? AppResultOk<AnyObject>)?.value as? String else { throw VaultsError.failed }
        return id
    }
}

/// 保管庫の口の選び方。解錠中は Kotlin の実体、そうでなければ空の口。DEBUG の `-gkxDemoItems 1` では見本(メモリ上)。
@MainActor
enum VaultsBackend {
    static func gateway(for container: AppContainer) -> VaultsGateway {
        #if DEBUG
        if ItemsBackend.demoEnabled { return demo }
        #endif
        if let vault = container.unlockedVault { return KotlinVaultsGateway(vault: vault) }
        return UnavailableVaultsGateway()
    }

    #if DEBUG
    private static let demo: InMemoryVaultsGateway = {
        let hanako = VaultMemberModel(memberId: "hanako", displayName: "花子", canEdit: true, isOwner: false, isSelf: false, active: true)
        let family = VaultModel(
            id: "shared-demo", isPersonal: false, name: "家族", isOwner: true, canEdit: true,
            rotationPending: false, ownerChanged: false, previousOwnerId: nil, members: [InMemoryVaultsGateway.me, hanako],
            color: "orange", icon: "home"
        )
        let demo = InMemoryVaultsGateway(
            vaults: [InMemoryVaultsGateway.personal, family],
            family: [FamilyMemberModel(memberId: "hanako", displayName: "花子"), FamilyMemberModel(memberId: "jiro", displayName: "次郎")]
        )
        // 見本の選択肢は Kotlin の一覧(解錠なしで読める)
        demo.colorChoices = VaultAppearance.shared.colors
        demo.iconChoices = VaultAppearance.shared.icons
        return demo
    }()
    #endif
}
