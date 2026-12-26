import GkxApp
import XCTest
@testable import GilKaxa

/// 家族の削除と持ち主の指名(FR-022)。削除できる相手・指名できる相手は Kotlin の値(ここでは差し替えの口の値)をそのまま使う。
@MainActor
final class FamilyAdminTests: XCTestCase {
    private let admin = FamilyMemberInfo(id: "m-father", displayName: "父", canRemove: false, blocked: .admin, activeDeviceCount: 1, knownSharedVaultCount: 1, knownOwnedVaultCount: 0)
    private let child = FamilyMemberInfo(id: "m-child", displayName: "子", canRemove: true, blocked: nil, activeDeviceCount: 2, knownSharedVaultCount: 2, knownOwnedVaultCount: 1)
    private let gone = FamilyMemberInfo(id: "m-gone", displayName: "次郎", canRemove: false, blocked: .alreadyRemoved, activeDeviceCount: 0, knownSharedVaultCount: 0, knownOwnedVaultCount: 0)
    private let me = OwnerCandidateInfo(id: "m-father", displayName: "父", isSelf: true)
    private let hanako = OwnerCandidateInfo(id: "m-hanako", displayName: "花子", isSelf: false)
    private var vault: OwnerlessVaultInfo { OwnerlessVaultInfo(id: "v-1", name: "旅行", candidates: [me, hanako]) }

    func testListShowsWhoCanBeRemovedAsKotlinDecided() async {
        let gateway = FakeAdminGateway()
        gateway.familyResult = .success([admin, child, gone])
        let model = FamilyAdminViewModel(gateway: gateway)
        await model.reload()
        XCTAssertEqual(model.members.map(\.canRemove), [false, true, false])
        XCTAssertEqual(admin.statusText, "管理者(削除できません)")
        XCTAssertEqual(gone.statusText, "家族から削除済み")
        XCTAssertEqual(child.statusText, "有効な端末: 2 台")

        // 削除できない相手には、確認も出さず、口も呼ばない
        model.requestRemove(admin)
        XCTAssertNil(model.removeCandidate)
        await model.confirmRemove(admin)
        XCTAssertTrue(gateway.removeCalls.isEmpty)
    }

    func testRemovalConfirmationNamesThePersonAndSaysItCannotBeUndone() {
        let text = child.removalMessage
        XCTAssertTrue(text.contains("「子」"), text)
        XCTAssertTrue(text.contains("取り消せません"), text)
        XCTAssertTrue(text.contains("少なくとも 2 個の共有の保管庫"), "見える範囲の数は「少なくとも」: \(text)")
        XCTAssertTrue(text.contains("少なくとも 1 個の保管庫は持ち主が居なくなります"), text)
        let none = FamilyMemberInfo(id: "x", displayName: "三郎", canRemove: true, blocked: nil, activeDeviceCount: 1, knownSharedVaultCount: 0, knownOwnedVaultCount: 0)
        XCTAssertFalse(none.removalMessage.contains("少なくとも"), "数が分からないときは、数を出さない")
    }

    func testRemoveCallsTheGatewayOnlyAfterTheConfirmationAndShowsOwnerlessVaults() async {
        let gateway = FakeAdminGateway()
        gateway.familyResult = .success([admin, child])
        gateway.removeResult = .success(FamilyRemovalOutcome(memberName: "子", ownerlessVaults: [vault], ownerlessUnknown: false))
        let model = FamilyAdminViewModel(gateway: gateway)
        await model.reload()
        model.requestRemove(child)
        XCTAssertEqual(model.removeCandidate, child)
        XCTAssertTrue(gateway.removeCalls.isEmpty, "確認を出しただけでは削除しない")
        model.removeCandidate = nil // キャンセル
        XCTAssertTrue(gateway.removeCalls.isEmpty)

        model.requestRemove(child)
        await model.confirmRemove(child)
        XCTAssertEqual(gateway.removeCalls, ["m-child"])
        XCTAssertEqual(model.removedName, "子")
        XCTAssertEqual(model.ownerless, [vault])
        XCTAssertNil(model.removeCandidate)
        XCTAssertNil(model.actionError)
    }

    func testRemoveFailureIsShownAndUnknownOwnerlessIsFlagged() async {
        let gateway = FakeAdminGateway()
        gateway.familyResult = .success([child])
        gateway.removeResult = .failure(.cannotRemoveAdmin)
        let model = FamilyAdminViewModel(gateway: gateway)
        await model.reload()
        await model.confirmRemove(child)
        XCTAssertEqual(model.actionError, .cannotRemoveAdmin)
        XCTAssertEqual(AdminFailure.cannotRemoveAdmin.message, "管理者は家族から削除できません。")
        XCTAssertNil(model.removedName)

        gateway.removeResult = .success(FamilyRemovalOutcome(memberName: "子", ownerlessVaults: [], ownerlessUnknown: true))
        model.actionError = nil
        await model.confirmRemove(child)
        XCTAssertTrue(model.ownerlessUnknown, "削除はできたが、一覧を読めなかった")
    }

    func testAppointingAnOwnerUsesOnlyTheCandidatesKotlinListed() async {
        let gateway = FakeAdminGateway()
        gateway.ownerlessResult = .success([vault])
        let model = FamilyAdminViewModel(gateway: gateway)
        await model.reload()
        XCTAssertEqual(model.ownerless, [vault])
        XCTAssertEqual(vault.membersText, "メンバー: 父、花子")
        XCTAssertEqual(me.title, "父(あなた)")
        XCTAssertEqual(OwnerlessVaultInfo(id: "v-2", name: nil, candidates: []).title, "名前を読めない保管庫")

        let stranger = OwnerCandidateInfo(id: "m-x", displayName: "知らない人", isSelf: false)
        await model.appoint(stranger, to: vault)
        XCTAssertTrue(gateway.appointCalls.isEmpty, "一覧に無い人は指名しない")

        model.appointing = vault
        gateway.ownerlessResult = .success([])
        await model.appoint(hanako, to: vault)
        XCTAssertEqual(gateway.appointCalls.map(\.vault), ["v-1"])
        XCTAssertEqual(gateway.appointCalls.map(\.member), ["m-hanako"])
        XCTAssertNil(model.appointing)
        XCTAssertTrue(model.ownerless.isEmpty, "指名のあとで読み直す")

        gateway.ownerlessResult = .success([vault])
        await model.reload()
        gateway.appointResult = .failure(.communication)
        await model.appoint(hanako, to: vault)
        XCTAssertEqual(model.actionError, .communication)
    }

    // MARK: Kotlin の実体(プロセス内の模擬サーバー)

    private var directories: [URL] = []

    override func tearDown() {
        directories.forEach { try? FileManager.default.removeItem(at: $0) }
        super.tearDown()
    }

    private func onboard(_ server: LoopbackServer, invite: String, name: String) async throws -> (runtime: AppRuntime, vault: UnlockedVault) {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("gkx-family-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        directories.append(dir)
        let runtime = try AppFactory(dataDirectory: dir.path, loopback: server).launch()
        let setup = try XCTUnwrap((runtime.currentState as? AppStateNotEnrolled)?.setup)
        let onboarding = LiveOnboardingBackend(setup: setup)
        let scan = await onboarding.scanInvite(invite)
        XCTAssertNil(scan)
        let submit = await onboarding.submitPassword(displayName: name, deviceName: "\(name)の端末", masterPassword: "correct horse battery staple")
        XCTAssertNil(submit)
        guard case .savingKit(let progress) = onboarding.step else { throw XCTSkip("キットの保存の段に進んでいない") }
        onboarding.markKitSaved(.printed)
        onboarding.confirmKit(secretKey: progress.kit.secretKey, recoveryCode: progress.kit.recoveryCode)
        _ = await onboarding.finish()
        return (runtime, try XCTUnwrap((runtime.currentState as? AppStateUnlocked)?.vault))
    }

    /// 本物の共通部: 管理者は削除できず(Kotlin の判定)、子は削除でき、削除の後は「削除済み」になる。
    func testRealKotlinAdminRemovesAMemberButNeverTheAdmin() async throws {
        let server = LoopbackServer(serverId: LoopbackServer.companion.DEFAULT_SERVER_ID)
        let (fatherRuntime, father) = try await onboard(server, invite: server.issueInvite(role: "admin"), name: "父")
        _ = try await father.syncNow()
        let gateway = try XCTUnwrap(KotlinAdminGateway.make(from: fatherRuntime.currentState)) // 本番と同じ作り方
        let invite = try await gateway.inviteMember().get()
        let (_, child) = try await onboard(server, invite: invite.qr, name: "子")
        let pending = try await gateway.pendingMembers().get()
        let waiting = try XCTUnwrap(pending.first)
        _ = try await gateway.approve(memberId: waiting.id, confirmedFingerprint: waiting.fingerprintText).get()
        _ = try await father.syncNow()
        _ = try await child.syncNow()

        let before = try await gateway.familyMembers().get()
        XCTAssertEqual(before.count, 2)
        let fatherRow = try XCTUnwrap(before.first { $0.displayName == "父" })
        let childRow = try XCTUnwrap(before.first { $0.displayName == "子" })
        XCTAssertFalse(fatherRow.canRemove)
        XCTAssertEqual(fatherRow.blocked, .admin)
        XCTAssertTrue(childRow.canRemove)
        XCTAssertNil(childRow.blocked)
        XCTAssertEqual(childRow.activeDeviceCount, 1)

        let refused = await gateway.removeFromFamily(memberId: fatherRow.id)
        XCTAssertEqual(try? refused.get(), nil)
        if case .failure(let f) = refused { XCTAssertEqual(f, .cannotRemoveAdmin) }

        let done = try await gateway.removeFromFamily(memberId: childRow.id).get()
        XCTAssertEqual(done.memberName, "子")
        let after = try await gateway.familyMembers().get()
        let removed = try XCTUnwrap(after.first { $0.id == childRow.id })
        XCTAssertFalse(removed.canRemove)
        XCTAssertEqual(removed.blocked, .alreadyRemoved)
        let ownerless = try await gateway.ownerlessVaults().get()
        XCTAssertTrue(ownerless.isEmpty, "子が持ち主の共有の保管庫は無い")
    }
}
