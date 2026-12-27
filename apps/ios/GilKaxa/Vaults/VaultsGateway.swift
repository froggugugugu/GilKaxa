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
    /// 持ち主が作成のときに選んだ色とアイコンの ID(Kotlin の一覧の値。選んでいない・個人の保管庫は nil。片方だけのこともある)。
    /// 実際の色と絵は `Theme.VaultStyle` が決める。
    var color: String?
    var icon: String?

    /// 画面に出す名前。
    var title: String {
        if isPersonal { return "個人" }
        return name ?? "(開けない保管庫)"
    }

    /// 自分のほかのメンバー。
    var others: [VaultMemberModel] { members.filter { !$0.isSelf } }
    var owner: VaultMemberModel? { members.first(where: \.isOwner) }
}

/// 共有の保管庫の「パスワード変更を促す一覧」の 1 件(`VaultReviewItem` の写し。パスワードと秘密鍵は含まない)。
struct VaultReviewItemModel: Identifiable, Equatable {
    let vaultId: String
    let itemId: String
    let isPasskey: Bool
    let name: String
    let username: String
    /// ログインの URL か、パスキーのサイト(無ければ nil)。
    let site: String?

    var id: String { itemId }

    /// 行の 2 行目(ユーザー名。無ければサイト)。
    var subtitle: String? {
        if !username.isEmpty { return username }
        if let site, !site.isEmpty { return site }
        return nil
    }
}

/// 共有の保管庫 1 つぶんの「パスワード変更を促す一覧」(`VaultPasswordReview` の写し。FR-022)。
/// どの保管庫が対象か・どのアイテムを出すかは Kotlin が決める(Swift で世代や日時を比べない)。
struct VaultReviewModel: Identifiable, Equatable {
    let vaultId: String
    /// 保管庫の名前(開けなければ nil)。
    let vaultName: String?
    /// メンバーが外れたが、まだ鍵を作り直していない(いまあるログインとパスキーがすべて出る)。
    let rotationPending: Bool
    /// 自分が書けるか(false は見るだけ)。
    let canEdit: Bool
    let items: [VaultReviewItemModel]

    var id: String { vaultId }
    var title: String { vaultName ?? "(開けない保管庫)" }

    /// 一覧の上に出す案内(上から順)。
    var notices: [String] {
        var out = ["メンバーが外れたあと、この保管庫に前からあったログインです。外れた人がパスワードを控えているかもしれないので、重要なものから変更してください。パスワードを変えると、この一覧から消えます。"]
        if rotationPending {
            out.append("保管庫の鍵は、まだ作り直されていません。持ち主の端末が同期すると作り直されます。それまでは、いまあるログインとパスキーをすべて出しています。")
        }
        if !canEdit {
            out.append("あなたは、この保管庫を見るだけです。パスワードの変更は、編集できる人に頼んでください。")
        }
        if items.contains(where: \.isPasskey) {
            out.append("パスキーは、ここでは変更できません。サイトの設定で登録し直し、古いパスキーを削除すると、この一覧から消えます。")
        }
        return out
    }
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
    /// 共有の保管庫の「パスワード変更を促す一覧」(促すアイテムが 1 件以上ある保管庫ぶん。読むだけ)。
    func passwordReviews() -> [VaultReviewModel]
    /// 保管庫 1 つぶん(対象でなければ nil。対象で変更が済んでいれば `items` が空)。
    func passwordReview(vaultId: String) -> VaultReviewModel?

    /// 共有の保管庫の作成で選べる色・アイコンの ID(Kotlin の一覧。表示の順)。
    func vaultColorChoices() -> [String]
    func vaultIconChoices() -> [String]

    /// 共有の保管庫を作る。作った保管庫の ID。`color` と `icon` は選べる一覧の ID(nil = 選ばない)。
    func createSharedVault(name: String, color: String?, icon: String?) async throws -> String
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
    func passwordReviews() -> [VaultReviewModel] { [] }
    func passwordReview(vaultId: String) -> VaultReviewModel? { nil }
    func vaultColorChoices() -> [String] { [] }
    func vaultIconChoices() -> [String] { [] }
    func createSharedVault(name: String, color: String?, icon: String?) async throws -> String { throw VaultsError.locked }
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
    /// 「パスワード変更を促す一覧」(与えた値をそのまま返す。対象の判定は Kotlin)。
    var reviews: [VaultReviewModel] = []
    /// 選べる色・アイコンの ID(与えた値をそのまま返す。本物の一覧は Kotlin)。
    var colorChoices: [String] = []
    var iconChoices: [String] = []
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
            previousOwnerId: v.previousOwnerId, members: members ?? v.members, color: v.color, icon: v.icon
        )
    }

    func vaults() -> [VaultModel] { stored }
    func vault(id: String) -> VaultModel? { stored.first { $0.id == id } }
    func passwordReviews() -> [VaultReviewModel] { reviews.filter { !$0.items.isEmpty } }
    func passwordReview(vaultId: String) -> VaultReviewModel? { reviews.first { $0.vaultId == vaultId } }

    func shareCandidates(vaultId: String) -> [FamilyMemberModel] {
        let members = Set(vault(id: vaultId)?.members.map(\.memberId) ?? [])
        return family.filter { !members.contains($0.memberId) }
    }

    func acknowledgeOwnerChange(vaultId: String) {
        acknowledged.append(vaultId)
        try? update(vaultId) { copy($0, ownerChanged: false) }
    }

    func vaultColorChoices() -> [String] { colorChoices }
    func vaultIconChoices() -> [String] { iconChoices }

    func createSharedVault(name: String, color: String?, icon: String?) async throws -> String {
        try failIfNeeded()
        let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { throw VaultsError.invalidName }
        let id = "shared-\(nextId)"
        nextId += 1
        stored.append(VaultModel(
            id: id, isPersonal: false, name: trimmed, isOwner: true, canEdit: true,
            rotationPending: false, ownerChanged: false, previousOwnerId: nil, members: [Self.me], color: color, icon: icon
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
