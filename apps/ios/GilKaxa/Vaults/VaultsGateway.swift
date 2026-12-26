import Foundation

// T123: 保管庫(個人・共有)の画面が使う値と口。
// 持ち主・権限・足せる相手の判定は Kotlin(`gkx.app.vault.VaultSharing`)が決め、Swift は結果(`isOwner` / `canEdit` など)を写すだけ。

/// 保管庫のメンバー 1 人(`VaultMemberView` の写し)。
struct VaultMemberModel: Identifiable, Equatable {
    let memberId: String
    /// 名簿の表示名(名簿に居なければ nil)。
    let displayName: String?
    let canEdit: Bool
    let isOwner: Bool
    let isSelf: Bool
    /// 名簿で有効か(false は名簿に居ない・家族から削除済み)。
    let active: Bool

    var id: String { memberId }

    /// 画面に出す名前。
    var name: String {
        if isSelf { return "あなた" }
        return displayName ?? "メンバー \(memberId.prefix(8))"
    }

    /// 権限の表示。
    var roleText: String {
        if isOwner { return "持ち主" }
        return canEdit ? "編集できる" : "見るだけ"
    }
}

/// 保管庫 1 つ(`VaultSummary` の写し)。
struct VaultModel: Identifiable, Equatable {
    let id: String
    let isPersonal: Bool
    /// 保管庫の名前(開けなければ nil)。
    let name: String?
    let isOwner: Bool
    let canEdit: Bool
    /// メンバーが外れたあと、まだ鍵を作り直していない。
    let rotationPending: Bool
    /// 持ち主が変わったことを、まだ知らせていない。
    let ownerChanged: Bool
    let previousOwnerId: String?
    let members: [VaultMemberModel]

    /// 画面に出す名前。
    var title: String {
        if isPersonal { return "個人" }
        return name ?? "(開けない保管庫)"
    }

    /// 自分のほかのメンバー。
    var others: [VaultMemberModel] { members.filter { !$0.isSelf } }
    var owner: VaultMemberModel? { members.first(where: \.isOwner) }
}

/// 名簿の 1 人(共有の相手を選ぶ画面用。`FamilyMember` の写し)。
struct FamilyMemberModel: Identifiable, Equatable {
    let memberId: String
    let displayName: String
    var id: String { memberId }
}

/// 共有の操作の失敗(`SharingError` の写し。文言はここで決める)。
enum VaultsError: Error, Equatable {
    case locked, vaultNotFound, personalVault, notOwner, notMember, alreadyMember
    case rosterUnavailable, memberNotActive, keyUnavailable, outOfDate, keyWrapsMissing
    case vaultLimitReached, ownerCannotLeave, invalidName, readOnly, offline, failed

    var message: String {
        switch self {
        case .locked: return "ロックされています。解錠してからやり直してください。"
        case .vaultNotFound: return "保管庫が見つかりません。同期してからやり直してください。"
        case .personalVault: return "個人の保管庫ではできません。"
        case .notOwner: return "保管庫の持ち主だけができます。"
        case .notMember: return "この人は、この保管庫のメンバーではありません。"
        case .alreadyMember: return "この人は、すでにメンバーです。"
        case .rosterUnavailable: return "家族の名簿を確かめられないため、共有できません。管理者が GilKaxa を開いて同期すると、名簿が届きます。"
        case .memberNotActive: return "この人は、まだ承認されていないか、家族から削除されています。"
        case .keyUnavailable: return "この保管庫の鍵を開けないため、操作できません。"
        case .outOfDate: return "ほかの端末で変更がありました。同期してからやり直してください。"
        case .keyWrapsMissing: return "古い鍵の一部をこの端末が持っていないため、メンバーを足せません。同期してからやり直してください。"
        case .vaultLimitReached: return "保管庫の数が上限に達しています。"
        case .ownerCannotLeave: return "持ち主は保管庫を抜けられません。"
        case .invalidName: return "保管庫の名前を入れてください(長すぎる名前は使えません)。"
        case .readOnly: return "見るだけの保管庫なので、移せません。"
        case .offline: return "サーバーとやり取りできませんでした。つながっているか確かめてから、やり直してください。"
        case .failed: return "操作できませんでした。"
        }
    }
}

/// 保管庫と共有の口。画面と ViewModel はこれだけを見る(Kotlin の `UnlockedVault` は `KotlinVaultsGateway` が包む)。
@MainActor
protocol VaultsGateway: AnyObject {
    /// 端末が知っている保管庫(個人が先)。
    func vaults() -> [VaultModel]
    func vault(id: String) -> VaultModel?
    /// 保管庫に足せる人(名簿で有効・自分以外・まだメンバーでない)。
    func shareCandidates(vaultId: String) -> [FamilyMemberModel]
    /// 「持ち主が変わりました」を知らせた後に呼ぶ。
    func acknowledgeOwnerChange(vaultId: String)

    /// 共有の保管庫を作る。作った保管庫の ID。
    func createSharedVault(name: String) async throws -> String
    func addMember(vaultId: String, memberId: String, canEdit: Bool) async throws
    func changeRole(vaultId: String, memberId: String, canEdit: Bool) async throws
    func removeMember(vaultId: String, memberId: String) async throws
    func leave(vaultId: String) async throws
    func rotateKey(vaultId: String) async throws

    /// アイテムを別の保管庫へ移す(移動先に新しいアイテムとして作り、元を削除する)。移動先のアイテムの ID。
    func moveItem(vaultId: String, itemId: String, toVaultId: String) throws -> String
}

/// 解錠していないときの口(何も返さない)。
@MainActor
final class UnavailableVaultsGateway: VaultsGateway {
    func vaults() -> [VaultModel] { [] }
    func vault(id: String) -> VaultModel? { nil }
    func shareCandidates(vaultId: String) -> [FamilyMemberModel] { [] }
    func acknowledgeOwnerChange(vaultId: String) {}
    func createSharedVault(name: String) async throws -> String { throw VaultsError.locked }
    func addMember(vaultId: String, memberId: String, canEdit: Bool) async throws { throw VaultsError.locked }
    func changeRole(vaultId: String, memberId: String, canEdit: Bool) async throws { throw VaultsError.locked }
    func removeMember(vaultId: String, memberId: String) async throws { throw VaultsError.locked }
    func leave(vaultId: String) async throws { throw VaultsError.locked }
    func rotateKey(vaultId: String) async throws { throw VaultsError.locked }
    func moveItem(vaultId: String, itemId: String, toVaultId: String) throws -> String { throw VaultsError.locked }
}

/// メモリ上の口(テストと DEBUG の見本)。権限の判定はしない(本物は Kotlin。ここは与えた値をそのまま返す)。
@MainActor
final class InMemoryVaultsGateway: VaultsGateway {
    var stored: [VaultModel]
    var family: [FamilyMemberModel]
    /// 次の操作を失敗させる(テスト用)。
    var nextError: VaultsError?
    private(set) var moves: [(itemId: String, from: String, to: String)] = []
    private(set) var acknowledged: [String] = []
    private(set) var rotated: [String] = []
    private var nextId = 1

    init(vaults: [VaultModel] = [InMemoryVaultsGateway.personal], family: [FamilyMemberModel] = []) {
        stored = vaults
        self.family = family
    }

    static let me = VaultMemberModel(memberId: "me", displayName: "自分", canEdit: true, isOwner: true, isSelf: true, active: true)
    static let personal = VaultModel(
        id: "personal", isPersonal: true, name: nil, isOwner: true, canEdit: true,
        rotationPending: false, ownerChanged: false, previousOwnerId: nil, members: [me]
    )

    private func failIfNeeded() throws {
        if let e = nextError { nextError = nil; throw e }
    }

    private func update(_ vaultId: String, _ change: (VaultModel) -> VaultModel) throws {
        guard let i = stored.firstIndex(where: { $0.id == vaultId }) else { throw VaultsError.vaultNotFound }
        stored[i] = change(stored[i])
    }

    private func copy(_ v: VaultModel, rotationPending: Bool? = nil, ownerChanged: Bool? = nil, members: [VaultMemberModel]? = nil) -> VaultModel {
        VaultModel(
            id: v.id, isPersonal: v.isPersonal, name: v.name, isOwner: v.isOwner, canEdit: v.canEdit,
            rotationPending: rotationPending ?? v.rotationPending, ownerChanged: ownerChanged ?? v.ownerChanged,
            previousOwnerId: v.previousOwnerId, members: members ?? v.members
        )
    }

    func vaults() -> [VaultModel] { stored }
    func vault(id: String) -> VaultModel? { stored.first { $0.id == id } }

    func shareCandidates(vaultId: String) -> [FamilyMemberModel] {
        let members = Set(vault(id: vaultId)?.members.map(\.memberId) ?? [])
        return family.filter { !members.contains($0.memberId) }
    }

    func acknowledgeOwnerChange(vaultId: String) {
        acknowledged.append(vaultId)
        try? update(vaultId) { copy($0, ownerChanged: false) }
    }

    func createSharedVault(name: String) async throws -> String {
        try failIfNeeded()
        let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { throw VaultsError.invalidName }
        let id = "shared-\(nextId)"
        nextId += 1
        stored.append(VaultModel(
            id: id, isPersonal: false, name: trimmed, isOwner: true, canEdit: true,
            rotationPending: false, ownerChanged: false, previousOwnerId: nil, members: [Self.me]
        ))
        return id
    }

    func addMember(vaultId: String, memberId: String, canEdit: Bool) async throws {
        try failIfNeeded()
        guard let f = family.first(where: { $0.memberId == memberId }) else { throw VaultsError.memberNotActive }
        try update(vaultId) { v in
            copy(v, members: v.members + [VaultMemberModel(memberId: memberId, displayName: f.displayName, canEdit: canEdit, isOwner: false, isSelf: false, active: true)])
        }
    }

    func changeRole(vaultId: String, memberId: String, canEdit: Bool) async throws {
        try failIfNeeded()
        try update(vaultId) { v in
            copy(v, members: v.members.map {
                $0.memberId == memberId
                    ? VaultMemberModel(memberId: $0.memberId, displayName: $0.displayName, canEdit: canEdit, isOwner: $0.isOwner, isSelf: $0.isSelf, active: $0.active)
                    : $0
            })
        }
    }

    func removeMember(vaultId: String, memberId: String) async throws {
        try failIfNeeded()
        try update(vaultId) { v in copy(v, members: v.members.filter { $0.memberId != memberId }) }
    }

    func leave(vaultId: String) async throws {
        try failIfNeeded()
        guard stored.contains(where: { $0.id == vaultId }) else { throw VaultsError.vaultNotFound }
        stored.removeAll { $0.id == vaultId }
    }

    func rotateKey(vaultId: String) async throws {
        try failIfNeeded()
        rotated.append(vaultId)
        try update(vaultId) { copy($0, rotationPending: false) }
    }

    func moveItem(vaultId: String, itemId: String, toVaultId: String) throws -> String {
        try failIfNeeded()
        moves.append((itemId, vaultId, toVaultId))
        return "moved-\(itemId)"
    }
}
