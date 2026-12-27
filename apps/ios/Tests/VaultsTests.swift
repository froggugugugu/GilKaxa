import GkxApp
import XCTest
@testable import GilKaxa

/// T123: 保管庫の切り替えと、共有の誤操作を防ぐ確認(FR-020 / FR-021)。
@MainActor
final class VaultsTests: XCTestCase {
    private let hanako = VaultMemberModel(memberId: "hanako", displayName: "花子", canEdit: true, isOwner: false, isSelf: false, active: true)
    private let jiro = VaultMemberModel(memberId: "jiro", displayName: nil, canEdit: false, isOwner: false, isSelf: false, active: true)

    private func shared(
        _ id: String = "s1", name: String? = "家族", owner: Bool = true, canEdit: Bool = true,
        rotationPending: Bool = false, ownerChanged: Bool = false, members: [VaultMemberModel]? = nil
    ) -> VaultModel {
        VaultModel(
            id: id, isPersonal: false, name: name, isOwner: owner, canEdit: canEdit, rotationPending: rotationPending,
            ownerChanged: ownerChanged, previousOwnerId: nil, members: members ?? [InMemoryVaultsGateway.me, hanako, jiro]
        )
    }

    // MARK: 移す前の確認の文

    func testMovingToASharedVaultNamesThePeopleWhoWillSeeIt() {
        let c = MoveConfirmation.make(kind: .login, from: InMemoryVaultsGateway.personal, to: shared())
        XCTAssertEqual(c.title, "「家族」へ移しますか?")
        XCTAssertTrue(c.message.contains("この 2 人に見えるようになります: 花子、メンバー jiro"), c.message)
        // 顔付きの確認(FR-021): 画面は、見えるようになる人を 1 人ずつ(顔と名前)出す。自分は含めない
        XCTAssertEqual(c.audience, "この 2 人に見えるようになります")
        XCTAssertEqual(c.visibleTo.map(\.name), ["花子", "メンバー jiro"])
        XCTAssertFalse(c.visibleTo.contains(where: \.isSelf))
        XCTAssertFalse(c.message.contains("控えているかもしれません"), "個人から移すときは、見た人の注意は出さない")
    }

    func testMovingToASharedVaultWithNoOtherMembersSaysSo() {
        let c = MoveConfirmation.make(kind: .login, from: InMemoryVaultsGateway.personal, to: shared(members: [InMemoryVaultsGateway.me]))
        XCTAssertTrue(c.message.contains("あなただけの保管庫"), c.message)
        XCTAssertTrue(c.visibleTo.isEmpty)
    }

    func testMovingBackToPersonalWarnsThatOthersMayHaveKeptIt() {
        let login = MoveConfirmation.make(kind: .login, from: shared(), to: InMemoryVaultsGateway.personal)
        XCTAssertEqual(login.title, "「個人」へ移しますか?")
        XCTAssertTrue(login.message.contains("すでに見た人は控えているかもしれません"), login.message)
        XCTAssertTrue(login.message.contains("パスワードの変更をおすすめします"), login.message)
        XCTAssertFalse(login.message.contains("見えるようになります"))
        XCTAssertNil(login.audience)
        XCTAssertTrue(login.visibleTo.isEmpty)

        let passkey = MoveConfirmation.make(kind: .passkey, from: shared(), to: InMemoryVaultsGateway.personal)
        XCTAssertTrue(passkey.message.contains("パスキーを登録し直す"), "パスキーも同じ確認を通す: \(passkey.message)")
    }

    // MARK: 移動(確認で取り消すと移らない・承認で移る)

    func testMoveHappensOnlyWhenConfirmed() throws {
        let gateway = InMemoryVaultsGateway(vaults: [InMemoryVaultsGateway.personal, shared()])
        let model = ItemMoveViewModel(itemId: "i1", vaultId: "personal", kind: .login, gateway: gateway)
        model.reload()
        XCTAssertEqual(model.current?.title, "個人")
        XCTAssertEqual(model.destinations.map(\.id), ["s1"])
        let destination = try XCTUnwrap(model.destinations.first)

        // 確認の文を作っただけ(取り消し)では、何も移らない
        XCTAssertNotNil(model.confirmation(to: destination))
        XCTAssertTrue(gateway.moves.isEmpty)

        XCTAssertEqual(model.move(to: destination), "moved-i1")
        XCTAssertEqual(gateway.moves.map(\.to), ["s1"])
    }

    func testViewOnlyVaultsAreNotOfferedAndAViewerCannotMoveOut() {
        let viewOnly = shared("s2", name: "祖父母", owner: false, canEdit: false)
        let gateway = InMemoryVaultsGateway(vaults: [InMemoryVaultsGateway.personal, shared(), viewOnly])
        let fromPersonal = ItemMoveViewModel(itemId: "i1", vaultId: "personal", kind: .login, gateway: gateway)
        fromPersonal.reload()
        XCTAssertEqual(fromPersonal.destinations.map(\.id), ["s1"], "見るだけの保管庫は移動先に出さない")

        let fromViewOnly = ItemMoveViewModel(itemId: "i2", vaultId: "s2", kind: .login, gateway: gateway)
        fromViewOnly.reload()
        XCTAssertTrue(fromViewOnly.destinations.isEmpty, "見るだけの保管庫からは移せない")
    }

    func testMoveFailureIsShownAndNothingIsReported() {
        let gateway = InMemoryVaultsGateway(vaults: [InMemoryVaultsGateway.personal, shared()])
        let model = ItemMoveViewModel(itemId: "i1", vaultId: "personal", kind: .login, gateway: gateway)
        model.reload()
        gateway.nextError = .readOnly
        XCTAssertNil(model.move(to: model.destinations[0]))
        XCTAssertEqual(model.errorMessage, VaultsError.readOnly.message)
    }

    // MARK: 保管庫の画面

    func testOwnerSeesCandidatesAndCanAddChangeAndRemove() async {
        let gateway = InMemoryVaultsGateway(
            vaults: [InMemoryVaultsGateway.personal, shared(members: [InMemoryVaultsGateway.me])],
            family: [FamilyMemberModel(memberId: "hanako", displayName: "花子")]
        )
        let model = VaultDetailViewModel(vaultId: "s1", gateway: gateway)
        model.reload()
        XCTAssertEqual(model.candidates.map(\.displayName), ["花子"])

        let added = await model.add(memberId: "hanako", canEdit: false)
        XCTAssertTrue(added)
        XCTAssertEqual(model.vault?.others.map(\.roleText), ["見るだけ"])
        XCTAssertTrue(model.candidates.isEmpty, "足した人は候補から消える")

        await model.setCanEdit(true, memberId: "hanako")
        XCTAssertEqual(model.vault?.others.map(\.roleText), ["編集できる"])

        await model.remove(memberId: "hanako")
        XCTAssertEqual(model.vault?.others.count, 0)
    }

    func testNonOwnerGetsNoCandidatesAndCanLeave() async {
        let gateway = InMemoryVaultsGateway(
            vaults: [InMemoryVaultsGateway.personal, shared(owner: false)],
            family: [FamilyMemberModel(memberId: "saburo", displayName: "三郎")]
        )
        let model = VaultDetailViewModel(vaultId: "s1", gateway: gateway)
        model.reload()
        XCTAssertTrue(model.candidates.isEmpty, "持ち主でなければ、足す相手を出さない")
        let left = await model.leave()
        XCTAssertTrue(left)
        XCTAssertNil(gateway.vault(id: "s1"))
    }

    func testFailureKeepsTheVaultAndShowsTheReason() async {
        let gateway = InMemoryVaultsGateway(vaults: [shared(owner: false)])
        let model = VaultDetailViewModel(vaultId: "s1", gateway: gateway)
        model.reload()
        gateway.nextError = .ownerCannotLeave
        let left = await model.leave()
        XCTAssertFalse(left)
        XCTAssertEqual(model.errorMessage, "持ち主は保管庫を抜けられません。")
        XCTAssertNotNil(model.vault)
    }

    func testRotationPendingNoticeDiffersForOwnerAndMember() async {
        let owner = VaultDetailViewModel(vaultId: "s1", gateway: InMemoryVaultsGateway(vaults: [shared(rotationPending: true)]))
        owner.reload()
        XCTAssertTrue(owner.rotationNotice?.contains("鍵の作り直し待ち") == true)
        XCTAssertTrue(owner.rotationNotice?.contains("次の同期で自動で行います") == true)
        await owner.rotateNow()
        XCTAssertNil(owner.rotationNotice, "作り直したら案内を消す")

        let member = VaultDetailViewModel(vaultId: "s1", gateway: InMemoryVaultsGateway(vaults: [shared(owner: false, rotationPending: true)]))
        member.reload()
        XCTAssertTrue(member.rotationNotice?.contains("持ち主の端末") == true)

        let none = VaultDetailViewModel(vaultId: "s1", gateway: InMemoryVaultsGateway(vaults: [shared()]))
        none.reload()
        XCTAssertNil(none.rotationNotice)
    }

    func testOwnerChangeIsShownUntilAcknowledged() {
        let gateway = InMemoryVaultsGateway(vaults: [shared(owner: false, ownerChanged: true, members: [
            InMemoryVaultsGateway.me.asMember, VaultMemberModel(memberId: "hanako", displayName: "花子", canEdit: true, isOwner: true, isSelf: false, active: true),
        ])])
        let model = VaultDetailViewModel(vaultId: "s1", gateway: gateway)
        model.reload()
        XCTAssertTrue(model.ownerChangeNotice?.contains("いまの持ち主: 花子") == true)
        model.acknowledgeOwnerChange()
        XCTAssertNil(model.ownerChangeNotice)
        XCTAssertEqual(gateway.acknowledged, ["s1"])
    }

    func testCreateTrimsAndRejectsAnEmptyName() async {
        let gateway = InMemoryVaultsGateway()
        let model = VaultListViewModel(gateway: gateway)
        model.start()
        let none = await model.create(name: "  ")
        XCTAssertNil(none)
        XCTAssertEqual(model.errorMessage, VaultsError.invalidName.message)
        let id = await model.create(name: " 家族 ")
        XCTAssertNotNil(id)
        XCTAssertEqual(model.shared.map(\.title), ["家族"])
    }

    func testVaultTitlesAndMemberNames() {
        XCTAssertEqual(InMemoryVaultsGateway.personal.title, "個人")
        XCTAssertEqual(shared(name: nil).title, "(開けない保管庫)")
        XCTAssertEqual(InMemoryVaultsGateway.me.name, "あなた")
        XCTAssertEqual(jiro.name, "メンバー jiro")
        XCTAssertEqual(InMemoryVaultsGateway.me.roleText, "持ち主")
    }

    // MARK: 一覧の絞り込み

    func testListFiltersByVault() {
        let items = InMemoryItemsGateway()
        items.seed(.login(name: "銀行", username: "u", password: "p"))
        let list = ItemListViewModel(gateway: items)
        list.reload()
        XCTAssertEqual(list.filtered(kind: nil, vaultId: "personal").count, 1)
        XCTAssertTrue(list.filtered(kind: nil, vaultId: "s1").isEmpty)
        XCTAssertEqual(list.filtered(kind: .login, vaultId: nil).count, 1)
    }

    // MARK: Kotlin の実体(プロセス内の模擬サーバー)

    private var dirs: [URL] = []

    override func tearDown() {
        for d in dirs { try? FileManager.default.removeItem(at: d) }
        dirs = []
        super.tearDown()
    }

    /// 管理者 1 人の家で、共有の保管庫を作り、個人のログインを移す。移すと元は消え、移動先に新しいアイテムとして現れる。
    func testKotlinGatewayCreatesASharedVaultAndMovesAnItem() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("gkx-vaults-\(UUID().uuidString)", isDirectory: true)
        dirs.append(dir)
        let server = LoopbackServer(serverId: LoopbackServer.companion.DEFAULT_SERVER_ID)
        let runtime = try AppFactory(dataDirectory: dir.path, loopback: server).launch()
        defer { runtime.close() }
        let setup = try XCTUnwrap((runtime.currentState as? AppStateNotEnrolled)?.setup)
        let backend = LiveOnboardingBackend(setup: setup)
        let scan = await backend.scanInvite(server.issueInvite(role: "admin"))
        XCTAssertNil(scan)
        let submit = await backend.submitPassword(displayName: "母", deviceName: "iPhone", masterPassword: "correct horse battery staple")
        XCTAssertNil(submit)
        guard case .savingKit(let progress) = backend.step else { throw XCTSkip("キットの保存の段に進んでいない: \(backend.step)") }
        backend.markKitSaved(.printed)
        backend.confirmKit(secretKey: progress.kit.secretKey, recoveryCode: progress.kit.recoveryCode)
        _ = await backend.finish()
        let vault = try XCTUnwrap((runtime.currentState as? AppStateUnlocked)?.vault)
        _ = try await vault.syncNow()

        let gateway = KotlinVaultsGateway(vault: vault)
        let items = KotlinItemsGateway(vault: vault)
        let personal = try XCTUnwrap(gateway.vaults().first)
        XCTAssertTrue(personal.isPersonal)
        XCTAssertTrue(personal.canEdit)

        do {
            _ = try await gateway.createSharedVault(name: "  ", color: nil, icon: nil)
            XCTFail("空の名前は作れない")
        } catch let e as VaultsError {
            XCTAssertEqual(e, .invalidName)
        }

        // 選べる一覧は Kotlin から来る。選んだ色とアイコンは、作った保管庫に付いて戻る
        XCTAssertEqual(gateway.vaultColorChoices(), VaultAppearance.shared.colors)
        XCTAssertEqual(gateway.vaultIconChoices(), VaultAppearance.shared.icons)
        do {
            _ = try await gateway.createSharedVault(name: "家族", color: "no-such-color", icon: nil)
            XCTFail("一覧に無い色では作れない")
        } catch let e as VaultsError {
            XCTAssertEqual(e, .invalidName)
        }
        let sharedId = try await gateway.createSharedVault(name: "家族", color: "green", icon: "home")
        let made = try XCTUnwrap(gateway.vault(id: sharedId))
        XCTAssertEqual(made.color, "green")
        XCTAssertEqual(made.icon, "home")
        XCTAssertNil(personal.color, "個人の保管庫には付かない")
        XCTAssertNil(personal.icon)
        let plainId = try await gateway.createSharedVault(name: "指定なし", color: nil, icon: "key")
        let plain = try XCTUnwrap(gateway.vault(id: plainId))
        XCTAssertNil(plain.color, "片方だけ選べる")
        XCTAssertEqual(plain.icon, "key")
        XCTAssertEqual(made.title, "家族")
        XCTAssertTrue(made.isOwner)
        XCTAssertTrue(made.canEdit)
        XCTAssertEqual(made.members.map(\.isSelf), [true])
        XCTAssertEqual(made.members.first?.roleText, "持ち主")
        XCTAssertTrue(gateway.shareCandidates(vaultId: sharedId).isEmpty, "家族が自分だけなら、足せる人は居ない")

        // 新しいアイテムの保存先は、いつも個人
        let itemId = try items.create(.login(name: "銀行", username: "hanako", password: "s3cret", url: "https://bank.example"))
        XCTAssertEqual(items.detail(itemId: itemId)?.summary.vaultId, personal.id)

        let movedId = try gateway.moveItem(vaultId: personal.id, itemId: itemId, toVaultId: sharedId)
        XCTAssertNil(items.detail(itemId: itemId), "元のアイテムは削除になる")
        let moved = try XCTUnwrap(items.detail(itemId: movedId))
        XCTAssertEqual(moved.summary.vaultId, sharedId)
        XCTAssertEqual(moved.draft?.password, "s3cret")

        // 持ち主は抜けられない(Kotlin の判定をそのまま写す)
        do {
            try await gateway.leave(vaultId: sharedId)
            XCTFail("持ち主は抜けられない")
        } catch let e as VaultsError {
            XCTAssertEqual(e, .ownerCannotLeave)
        }
        // 個人の保管庫にはメンバーを足せない
        do {
            try await gateway.addMember(vaultId: personal.id, memberId: vault.memberId, canEdit: true)
            XCTFail("個人の保管庫には足せない")
        } catch let e as VaultsError {
            XCTAssertEqual(e, .personalVault)
        }
    }

    // MARK: 共有の保管庫の「パスワード変更を促す一覧」(FR-022)

    private func reviewItem(_ id: String, name: String, passkey: Bool = false, username: String = "hanako", site: String? = "https://bank.example") -> VaultReviewItemModel {
        VaultReviewItemModel(vaultId: "s1", itemId: id, isPasskey: passkey, name: name, username: username, site: site)
    }

    private func review(_ items: [VaultReviewItemModel], pending: Bool = false, canEdit: Bool = true, name: String? = "家族") -> VaultReviewModel {
        VaultReviewModel(vaultId: "s1", vaultName: name, rotationPending: pending, canEdit: canEdit, items: items)
    }

    func testItemListShowsOneEntryPerSharedVaultWithItemsToReviewAndHidesThemWhileSearching() {
        let vaults = InMemoryVaultsGateway(vaults: [InMemoryVaultsGateway.personal, shared()])
        let list = ItemListViewModel(gateway: InMemoryItemsGateway(), vaults: vaults)
        list.reload()
        XCTAssertTrue(list.shownVaultReviews.isEmpty, "促すアイテムが無ければ入口を出さない")

        vaults.reviews = [review([reviewItem("i1", name: "銀行"), reviewItem("i2", name: "通販")])]
        list.reload()
        XCTAssertEqual(list.shownVaultReviews.map(\.vaultId), ["s1"])
        XCTAssertEqual(list.shownVaultReviews.first?.items.count, 2)
        list.query = "銀"
        XCTAssertTrue(list.shownVaultReviews.isEmpty, "検索中は入口を隠す")
        list.query = ""

        // 変更が済んだ保管庫(items が空)は、入口に出ない
        vaults.reviews = [review([])]
        list.reload()
        XCTAssertTrue(list.shownVaultReviews.isEmpty)
    }

    func testVaultReviewIsReadAgainWhenTheSyncStateChangesSoAChangedPasswordDropsOut() {
        let vaults = InMemoryVaultsGateway(vaults: [InMemoryVaultsGateway.personal, shared()])
        vaults.reviews = [review([reviewItem("i1", name: "銀行"), reviewItem("i2", name: "通販")])]
        let source = ManualSyncSource()
        let model = VaultPasswordReviewViewModel(vaultId: "s1", gateway: vaults, source: source)
        model.start()
        XCTAssertEqual(model.items.map(\.name), ["銀行", "通販"])

        // パスワードを変えた(Kotlin が行を外す)→ 同期の状態が変わると読み直す
        vaults.reviews = [review([reviewItem("i2", name: "通販")])]
        source.emit(.idle(lastSyncedAt: Date()))
        XCTAssertEqual(model.items.map(\.name), ["通販"])

        // 止めた後は読み直さない
        model.stop()
        vaults.reviews = []
        source.emit(.idle(lastSyncedAt: Date()))
        XCTAssertEqual(model.items.count, 1)

        // 対象でない保管庫は nil(空の状態を出す)
        let other = VaultPasswordReviewViewModel(vaultId: "personal", gateway: vaults)
        other.reload()
        XCTAssertNil(other.review)
        XCTAssertTrue(other.loaded)
    }

    func testVaultReviewNoticesFollowTheValuesKotlinDecided() {
        let plain = review([reviewItem("i1", name: "銀行")])
        XCTAssertEqual(plain.notices.count, 1)
        XCTAssertTrue(plain.notices[0].contains("パスワードを変えると、この一覧から消えます"))

        let pending = review([reviewItem("i1", name: "銀行")], pending: true)
        XCTAssertTrue(pending.notices.contains { $0.contains("まだ作り直されていません") && $0.contains("持ち主の端末") })

        let viewOnly = review([reviewItem("i1", name: "銀行")], canEdit: false)
        XCTAssertTrue(viewOnly.notices.contains { $0.contains("編集できる人に頼んでください") })
        XCTAssertFalse(plain.notices.contains { $0.contains("編集できる人") })

        let withPasskey = review([reviewItem("p1", name: "example.com", passkey: true, username: "", site: "example.com")])
        XCTAssertTrue(withPasskey.notices.contains { $0.contains("サイトの設定で登録し直し") })
        XCTAssertFalse(plain.notices.contains { $0.contains("パスキー") })
        XCTAssertEqual(withPasskey.items[0].subtitle, "example.com", "ユーザー名が無ければサイトを出す")
        XCTAssertEqual(review([], name: nil).title, "(開けない保管庫)")
    }

    func testVaultDetailOffersTheReviewOnlyWhileThereAreItemsToChange() {
        let vaults = InMemoryVaultsGateway(vaults: [InMemoryVaultsGateway.personal, shared()])
        let detail = VaultDetailViewModel(vaultId: "s1", gateway: vaults)
        detail.reload()
        XCTAssertNil(detail.review)
        vaults.reviews = [review([reviewItem("i1", name: "銀行")], pending: true)]
        detail.reload()
        XCTAssertEqual(detail.review?.items.count, 1)
        vaults.reviews = [review([])]
        detail.reload()
        XCTAssertNil(detail.review, "変更が済んだら入口を出さない")
    }

    func testKotlinReviewIsCopiedAsIs() {
        let k = VaultPasswordReview(
            vaultId: "v1", vaultName: "家族", rotationPending: true, canEdit: false,
            items: [VaultReviewItem(vaultId: "v1", itemId: "i1", isPasskey: true, name: "example.com", username: "taro", site: "example.com")]
        )
        let m = KotlinVaultsGateway.review(from: k)
        XCTAssertEqual(m, VaultReviewModel(
            vaultId: "v1", vaultName: "家族", rotationPending: true, canEdit: false,
            items: [VaultReviewItemModel(vaultId: "v1", itemId: "i1", isPasskey: true, name: "example.com", username: "taro", site: "example.com")]
        ))
    }

    // MARK: 色とアイコン(FR-021 の 1 つ目)

    func testEveryColorAndIconKotlinOffersHasALookAndAName() {
        // Kotlin の一覧の ID は、すべて画面が対応(色・アイコン・読み上げの名前)を持つ。順は Kotlin のまま
        let colors = Theme.VaultStyle.colorChoices(from: VaultAppearance.shared.colors)
        let icons = Theme.VaultStyle.iconChoices(from: VaultAppearance.shared.icons)
        XCTAssertEqual(colors.map(\.id), VaultAppearance.shared.colors)
        XCTAssertEqual(icons.map(\.id), VaultAppearance.shared.icons)
        XCTAssertEqual(colors.first?.name, "赤")
        XCTAssertEqual(icons.first?.name, "家")
        XCTAssertEqual(Set(colors.map(\.name)).count, colors.count, "名前が重ならない")
        XCTAssertEqual(Set(icons.map(\.name)).count, icons.count)
        XCTAssertEqual(Set(icons.compactMap { Theme.VaultStyle.chosenSymbol($0.id) }).count, icons.count, "絵が重ならない")
        for c in colors { XCTAssertNotNil(Theme.VaultStyle.chosenColor(c.id), c.id) }
    }

    func testChoicesComeFromTheGatewayAndUnknownIdsAreNotOffered() {
        let gateway = InMemoryVaultsGateway()
        gateway.colorChoices = ["blue", "ultraviolet", "red"]
        gateway.iconChoices = ["rocket", "key"]
        let model = VaultListViewModel(gateway: gateway)
        XCTAssertEqual(model.colorChoices.map(\.id), ["blue", "red"], "画面が対応を知らない ID は出さない。順は口のまま")
        XCTAssertEqual(model.colorChoices.map(\.name), ["青", "赤"])
        XCTAssertEqual(model.iconChoices.map(\.id), ["key"])
        gateway.colorChoices = []
        XCTAssertTrue(model.colorChoices.isEmpty, "一覧を Swift に持たない(口が空なら空)")
    }

    func testLookFallsBackWhenNothingOrAnUnknownIdIsChosen() {
        typealias Style = Theme.VaultStyle
        // 指定なし・知らない ID は、今までの決め方(共有の印・保管庫 ID から決まる色)
        XCTAssertEqual(Style.symbol(isPersonal: false, icon: nil), Style.sharedSymbol)
        XCTAssertEqual(Style.symbol(isPersonal: false, icon: "rocket"), Style.sharedSymbol)
        XCTAssertEqual(Style.symbol(isPersonal: false, icon: "home"), "house.fill")
        let derived = Style.tint(vaultId: "s1", isPersonal: false, color: nil)
        XCTAssertEqual(Style.tint(vaultId: "s1", isPersonal: false, color: "ultraviolet"), derived)
        XCTAssertEqual(Style.tint(vaultId: "s1", isPersonal: false, color: "red"), .red)
        XCTAssertEqual(Style.tint(vaultId: "s2", isPersonal: false, color: "red"), .red, "選んだ色は保管庫 ID に依らない")
        // 片方だけ選んだとき、もう片方は今までの決め方
        XCTAssertEqual(Style.symbol(isPersonal: false, icon: nil), Style.sharedSymbol)
        // 個人の保管庫は、値が有っても今のまま
        XCTAssertEqual(Style.symbol(isPersonal: true, icon: "home"), Style.personalSymbol)
        XCTAssertEqual(Style.tint(vaultId: "p", isPersonal: true, color: "red"), Theme.Palette.accent)
    }

    func testCreatingPassesTheChosenColorAndIconAndNothingByDefault() async {
        let gateway = InMemoryVaultsGateway()
        let model = VaultListViewModel(gateway: gateway)
        let chosenId = await model.create(name: "家族", color: "orange", icon: "home")
        let chosen = gateway.vault(id: chosenId ?? "")
        XCTAssertEqual(chosen?.color, "orange")
        XCTAssertEqual(chosen?.icon, "home")
        let plainId = await model.create(name: "仕事")
        let plain = gateway.vault(id: plainId ?? "")
        XCTAssertNotNil(plain)
        XCTAssertNil(plain?.color, "選ばなければ指定なし")
        XCTAssertNil(plain?.icon)
        XCTAssertEqual(model.vaults.count, 3)
        XCTAssertEqual(VaultLookText.preview(color: "オレンジ", icon: nil), "見本: 色 オレンジ、アイコン 指定なし")
    }
}

private extension VaultMemberModel {
    /// 持ち主でない自分。
    var asMember: VaultMemberModel {
        VaultMemberModel(memberId: memberId, displayName: displayName, canEdit: canEdit, isOwner: false, isSelf: isSelf, active: active)
    }
}
