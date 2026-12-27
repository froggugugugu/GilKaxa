import Foundation

/// 保管庫をまたいでアイテムを移すときの確認の文(FR-021。誤って共有しないための確認)。
/// 人数と名前は Kotlin が返したメンバーの一覧から作る(権限の判定はしない)。
struct MoveConfirmation: Equatable {
    let title: String
    /// 見えるようになる人についての文(「この N 人に見えるようになります」。個人へ移すときは nil)。
    let audience: String?
    /// 移した先で見えるようになる人(自分のほか。顔と名前を並べて出す。FR-021)。
    let visibleTo: [VaultMemberModel]
    /// そのほかの注意。
    let notes: [String]

    /// 全文(読み上げと、文だけで出す場合)。
    var message: String {
        var lines: [String] = []
        if let audience { lines.append(visibleTo.isEmpty ? audience : audience + ": " + visibleTo.map(\.name).joined(separator: "、")) }
        return (lines + notes).joined(separator: "\n")
    }

    static func make(kind: ItemKind, from: VaultModel, to: VaultModel) -> MoveConfirmation {
        var audience: String?
        var notes: [String] = []
        let others = to.isPersonal ? [] : to.others
        if !to.isPersonal {
            audience = others.isEmpty
                ? "いまは、あなただけの保管庫です。あとでメンバーを足すと、その人にも見えるようになります。"
                : "この \(others.count) 人に見えるようになります"
        }
        if !from.isPersonal, !from.others.isEmpty {
            notes.append("「\(from.title)」のメンバーには見えなくなりますが、すでに見た人は控えているかもしれません。" + advice(for: kind))
        }
        notes.append("これまでの履歴は、移した先には持ち込みません。")
        return MoveConfirmation(title: "「\(to.title)」へ移しますか?", audience: audience, visibleTo: others, notes: notes)
    }

    private static func advice(for kind: ItemKind) -> String {
        switch kind {
        case .login: return "パスワードの変更をおすすめします。"
        case .passkey: return "サイトでパスキーを登録し直すことをおすすめします。"
        case .secureNote, .creditCard: return ""
        }
    }
}

/// 保管庫の一覧(iOS の「保管庫」の画面と、Mac の左のペイン)。同期の状態が変わるたびに読み直す。
@MainActor
final class VaultListViewModel: ObservableObject {
    @Published private(set) var vaults: [VaultModel] = []
    @Published var errorMessage: String?
    @Published private(set) var busy = false

    private let gateway: VaultsGateway
    private let source: SyncStatusSource?
    private var token: SyncWatchToken?

    init(gateway: VaultsGateway, source: SyncStatusSource? = nil) {
        self.gateway = gateway
        self.source = source
    }

    var shared: [VaultModel] { vaults.filter { !$0.isPersonal } }

    /// 作成の画面に並べる色とアイコン。Kotlin の一覧のうち、画面が対応(`Theme.VaultStyle`)を持つものだけ。
    var colorChoices: [Theme.VaultStyle.Choice] { Theme.VaultStyle.colorChoices(from: gateway.vaultColorChoices()) }
    var iconChoices: [Theme.VaultStyle.Choice] { Theme.VaultStyle.iconChoices(from: gateway.vaultIconChoices()) }

    func reload() {
        let now = gateway.vaults()
        if now != vaults { vaults = now }
    }

    func start() {
        reload()
        guard token == nil, let source else { return }
        token = source.watch { [weak self] _ in self?.reload() }
    }

    func stop() {
        token?.cancel()
        token = nil
    }

    /// 共有の保管庫を作る。作れたら ID。`color` と `icon` は選んだ ID(nil = 指定なし)。
    func create(name: String, color: String? = nil, icon: String? = nil) async -> String? {
        busy = true
        defer { busy = false }
        do {
            let id = try await gateway.createSharedVault(name: name, color: color, icon: icon)
            reload()
            return id
        } catch {
            errorMessage = ((error as? VaultsError) ?? .failed).message
            return nil
        }
    }
}

/// 保管庫 1 つの画面(メンバー・権限・抜ける・鍵の作り直しの案内)。
@MainActor
final class VaultDetailViewModel: ObservableObject {
    @Published private(set) var vault: VaultModel?
    @Published private(set) var candidates: [FamilyMemberModel] = []
    /// この保管庫の「パスワード変更を促す一覧」(促すアイテムが無ければ nil = 入口を出さない)。
    @Published private(set) var review: VaultReviewModel?
    @Published private(set) var loaded = false
    @Published private(set) var busy = false
    @Published var errorMessage: String?

    let vaultId: String
    private let gateway: VaultsGateway

    init(vaultId: String, gateway: VaultsGateway) {
        self.vaultId = vaultId
        self.gateway = gateway
    }

    func reload() {
        vault = gateway.vault(id: vaultId)
        candidates = vault?.isOwner == true ? gateway.shareCandidates(vaultId: vaultId) : []
        review = gateway.passwordReview(vaultId: vaultId).flatMap { $0.items.isEmpty ? nil : $0 }
        loaded = true
    }

    /// 持ち主が変わったことの知らせ(知らせていなければ nil)。
    var ownerChangeNotice: String? {
        guard let v = vault, v.ownerChanged else { return nil }
        let now = v.owner?.name ?? "別の人"
        return "この保管庫の持ち主が変わりました。いまの持ち主: \(now)。心当たりが無ければ、管理者に確かめてください。"
    }

    func acknowledgeOwnerChange() {
        gateway.acknowledgeOwnerChange(vaultId: vaultId)
        reload()
    }

    /// 「鍵の作り直し待ち」の案内(待ちでなければ nil)。
    var rotationNotice: String? {
        guard let v = vault, v.rotationPending else { return nil }
        return v.isOwner
            ? "鍵の作り直し待ちです。メンバーが外れたので、この保管庫の鍵を作り直します。次の同期で自動で行います。"
            : "鍵の作り直し待ちです。メンバーが外れました。持ち主の端末が次に同期すると、鍵が作り直されます。"
    }

    @discardableResult
    private func run(_ op: () async throws -> Void) async -> Bool {
        busy = true
        defer { busy = false }
        do {
            try await op()
            reload()
            return true
        } catch {
            errorMessage = ((error as? VaultsError) ?? .failed).message
            reload()
            return false
        }
    }

    func add(memberId: String, canEdit: Bool) async -> Bool {
        await run { try await gateway.addMember(vaultId: vaultId, memberId: memberId, canEdit: canEdit) }
    }

    func setCanEdit(_ canEdit: Bool, memberId: String) async {
        await run { try await gateway.changeRole(vaultId: vaultId, memberId: memberId, canEdit: canEdit) }
    }

    func remove(memberId: String) async {
        await run { try await gateway.removeMember(vaultId: vaultId, memberId: memberId) }
    }

    func rotateNow() async {
        await run { try await gateway.rotateKey(vaultId: vaultId) }
    }

    /// 抜ける。抜けられたら true(画面を閉じる)。
    func leave() async -> Bool {
        await run { try await gateway.leave(vaultId: vaultId) }
    }
}

/// アイテムの保管庫の表示と、別の保管庫への移動(詳細画面の節)。
@MainActor
final class ItemMoveViewModel: ObservableObject {
    @Published private(set) var current: VaultModel?
    @Published private(set) var destinations: [VaultModel] = []
    @Published var errorMessage: String?

    let itemId: String
    let vaultId: String
    let kind: ItemKind
    private let gateway: VaultsGateway

    init(itemId: String, vaultId: String, kind: ItemKind, gateway: VaultsGateway) {
        self.itemId = itemId
        self.vaultId = vaultId
        self.kind = kind
        self.gateway = gateway
    }

    func reload() {
        let all = gateway.vaults()
        current = all.first { $0.id == vaultId }
        // 移せるのは、元と移動先の両方に自分が書けるとき(判定は Kotlin の `canEdit`。移動のときにも Kotlin が確かめる)
        destinations = current?.canEdit == true ? all.filter { $0.id != vaultId && $0.canEdit } : []
    }

    func confirmation(to destination: VaultModel) -> MoveConfirmation? {
        current.map { MoveConfirmation.make(kind: kind, from: $0, to: destination) }
    }

    /// 移す。移せたら移動先のアイテムの ID。
    func move(to destination: VaultModel) -> String? {
        do {
            return try gateway.moveItem(vaultId: vaultId, itemId: itemId, toVaultId: destination.id)
        } catch {
            errorMessage = ((error as? VaultsError) ?? .failed).message
            return nil
        }
    }
}

// MARK: - 共有の保管庫の「パスワード変更を促す一覧」(FR-022)

/// メンバーが外れた共有の保管庫で、変更をすすめるログインとパスキーの一覧。
/// 対象と中身は Kotlin(`UnlockedVault.sharedVaultPasswordReview`)が決め、同期の状態が変わるたびに読み直す
/// (パスワードを変えると、その行が外れる)。
@MainActor
final class VaultPasswordReviewViewModel: ObservableObject {
    @Published private(set) var review: VaultReviewModel?
    @Published private(set) var loaded = false

    let vaultId: String
    private let gateway: VaultsGateway
    private let source: SyncStatusSource?
    private var token: SyncWatchToken?

    init(vaultId: String, gateway: VaultsGateway, source: SyncStatusSource? = nil) {
        self.vaultId = vaultId
        self.gateway = gateway
        self.source = source
    }

    var items: [VaultReviewItemModel] { review?.items ?? [] }

    func reload() {
        let now = gateway.passwordReview(vaultId: vaultId)
        if now != review { review = now }
        loaded = true
    }

    func start() {
        reload()
        guard token == nil, let source else { return }
        token = source.watch { [weak self] _ in self?.reload() }
    }

    func stop() {
        token?.cancel()
        token = nil
    }
}
