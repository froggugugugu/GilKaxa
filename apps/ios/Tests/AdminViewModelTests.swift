import GkxApp
import XCTest
@testable import GilKaxa

/// 模擬の管理操作の口。呼ばれた引数を記録し、結果は差し替えられる。
@MainActor
final class FakeAdminGateway: AdminGateway {
    var thisDeviceId = "dev-self"
    var pendingResult: Result<[PendingMemberInfo], AdminFailure> = .success([])
    var devicesResult: Result<[DeviceInfo], AdminFailure> = .success([])
    var recoveriesResult: Result<[RecoveryRecordInfo], AdminFailure> = .success([])
    var healthResult: Result<ServerHealthInfo?, AdminFailure> = .success(nil)
    var inviteResult: Result<InviteInfo, AdminFailure> = .failure(.unexpected)
    var approveResult: Result<Void, AdminFailure> = .success(())
    var revokeResult: Result<RevocationInfo, AdminFailure> = .failure(.unexpected)
    var prepareResult: Result<RestoreDraftInfo, AdminFailure> = .failure(.unexpected)
    var declareResult: Result<RestoreOutcome, AdminFailure> = .failure(.unexpected)

    var familyResult: Result<[FamilyMemberInfo], AdminFailure> = .success([])
    var removeResult: Result<FamilyRemovalOutcome, AdminFailure> = .failure(.unexpected)
    var ownerlessResult: Result<[OwnerlessVaultInfo], AdminFailure> = .success([])
    var appointResult: Result<Void, AdminFailure> = .success(())
    private(set) var removeCalls: [String] = []
    private(set) var appointCalls: [(vault: String, member: String)] = []
    func familyMembers() async -> Result<[FamilyMemberInfo], AdminFailure> { familyResult }
    func removeFromFamily(memberId: String) async -> Result<FamilyRemovalOutcome, AdminFailure> { removeCalls.append(memberId); return removeResult }
    func ownerlessVaults() async -> Result<[OwnerlessVaultInfo], AdminFailure> { ownerlessResult }
    func appointVaultOwner(vaultId: String, memberId: String) async -> Result<Void, AdminFailure> {
        appointCalls.append((vaultId, memberId)); return appointResult
    }

    private(set) var approveCalls: [(String, String)] = []
    private(set) var revokeCalls: [String] = []
    private(set) var declareCalls: [(code: String, ack: Bool)] = []
    private(set) var prepareCount = 0

    func inviteMember() async -> Result<InviteInfo, AdminFailure> { inviteResult }
    func pendingMembers() async -> Result<[PendingMemberInfo], AdminFailure> { pendingResult }
    func approve(memberId: String, confirmedFingerprint: String) async -> Result<Void, AdminFailure> {
        approveCalls.append((memberId, confirmedFingerprint)); return approveResult
    }
    func devices() async -> Result<[DeviceInfo], AdminFailure> { devicesResult }
    func recentRecoveries() async -> Result<[RecoveryRecordInfo], AdminFailure> { recoveriesResult }
    func serverHealth() async -> Result<ServerHealthInfo?, AdminFailure> { healthResult }
    func revoke(deviceId: String) async -> Result<RevocationInfo, AdminFailure> { revokeCalls.append(deviceId); return revokeResult }
    func prepareRestore() async -> Result<RestoreDraftInfo, AdminFailure> { prepareCount += 1; return prepareResult }
    func declareRestore(draft: RestoreDraftInfo, confirmedCode: String, checklistAcknowledged: Bool) async -> Result<RestoreOutcome, AdminFailure> {
        declareCalls.append((confirmedCode, checklistAcknowledged)); return declareResult
    }
}

private enum Fx {
    static let member = PendingMemberInfo(id: "m-1", displayName: "はなこ", fingerprintWords: ["bomen", "dilar", "fuoy", "gany", "hepik", "lor", "mus", "nel", "pib", "rak"])
    static func device(_ id: String, active: Bool = true, this: Bool = false) -> DeviceInfo {
        DeviceInfo(id: id, name: "iPhone \(id)", memberDisplayName: "はなこ", memberRole: "member", active: active, lastSeen: nil, isThisDevice: this)
    }
    static let guidance = RevocationInfo(
        deviceName: "iPhone d1", memberDisplayName: "はなこ",
        passwordChangePrompt: "はなこさんの端末を無効化しました。パスワードの変更を伝えてください。",
        dataNotErasableNotice: "端末内の暗号化データは消せません。"
    )
    static let items = (1...5).map { RestoreChecklistItem(id: "k\($0)", title: "項目\($0)", detail: "詳細\($0)") }
    static func draft(code: String = "ANDB-B1KD-50M1-4AYP") -> RestoreDraftInfo {
        RestoreDraftInfo(
            confirmCode: code, restoreEpoch: 1, headSeq: 10, restoredAt: nil, alreadyDeclared: false,
            loss: RestoreLossInfo(localCursor: 12, headSeq: 10, sameLineage: true, changesAfterRestorePoint: 2),
            checklist: items, native: nil
        )
    }
    static let outcome = RestoreOutcome(declaredAt: Date(timeIntervalSince1970: 1_800_000_000), syncedThisDevice: true)
}

// MARK: - 「管理」の入口の印(FR-028 #3)

@MainActor
final class FakeServerHealthSource: ServerHealthSource {
    var problemCount = 0
    private var listener: (@MainActor (Int) -> Void)?
    private(set) var cancelled = false

    func watch(_ onChange: @escaping @MainActor (Int) -> Void) -> () -> Void {
        listener = onChange
        onChange(problemCount)
        return { [weak self] in self?.cancelled = true; self?.listener = nil }
    }

    func emit(_ count: Int) { problemCount = count; listener?(count) }
}

@MainActor
final class AdminAlertModelTests: XCTestCase {
    func testNoMarkWithoutProblems() {
        // 結果なし・すべて正常・読めなかった・管理者でない(見張りが無い)は、どれも件数 0
        let model = AdminAlertModel(source: FakeServerHealthSource())
        XCTAssertFalse(model.hasProblems)
        XCTAssertEqual(model.entryLabel, "管理")
    }

    func testMarkFollowsTheMonitor() {
        let source = FakeServerHealthSource()
        source.problemCount = 2
        let model = AdminAlertModel(source: source)
        XCTAssertTrue(model.hasProblems)
        XCTAssertEqual(model.entryLabel, "管理(サーバーの異常 2 件)")
        source.emit(1)
        XCTAssertEqual(model.entryLabel, "管理(サーバーの異常 1 件)")
        // 直った・読めなくなった・ロックで消えた
        source.emit(0)
        XCTAssertFalse(model.hasProblems)
        XCTAssertEqual(model.entryLabel, "管理")
    }

    func testStopsWatchingWhenReleased() {
        let source = FakeServerHealthSource()
        var model: AdminAlertModel? = AdminAlertModel(source: source)
        XCTAssertNotNil(model)
        model = nil
        XCTAssertTrue(source.cancelled)
    }
}

// MARK: - 家族と端末・招待・無効化

@MainActor
final class AdminViewModelTests: XCTestCase {
    func testReloadShowsRecentRecoveryAndFailsWhenItCannotBeRead() async {
        let g = FakeAdminGateway()
        let rec = RecoveryRecordInfo(at: Date(timeIntervalSince1970: 1_800_000_000), memberDisplayName: "はなこ", deviceName: "新しい iPhone")
        g.recoveriesResult = .success([rec])
        let vm = AdminViewModel(gateway: g)
        await vm.reload()
        XCTAssertEqual(vm.loadState, .loaded)
        XCTAssertEqual(vm.recoveries, [rec])
        XCTAssertNil(vm.recoveryError)
        // 直近の復旧を読めないときは、黙って空にせずその節に失敗を出す。承認待ち・端末の一覧は出したまま
        g.recoveriesResult = .failure(.communication)
        await vm.reload()
        XCTAssertEqual(vm.loadState, .loaded)
        XCTAssertEqual(vm.recoveryError, .communication)
        XCTAssertEqual(vm.recoveries, [])
    }

    // FR-028 #3: サーバーのセルフチェック
    func testReloadShowsServerProblemsAllOkAndNothingWithoutAResult() async {
        let g = FakeAdminGateway()
        let vm = AdminViewModel(gateway: g)
        // 結果の無いサーバー(古いサーバー・未確認): 何も出さない
        await vm.reload()
        XCTAssertEqual(vm.loadState, .loaded)
        XCTAssertNil(vm.health)
        // 異常あり: 項目・状態・直し方をそのまま持つ(未知の項目も)
        let at = Date(timeIntervalSince1970: 1_800_000_000)
        let problems = [
            ServerHealthProblemInfo(id: "tailscale", title: "Tailscale の接続", code: "tailscale_no_address", message: "つながっていません。", fix: "手順書を見てください。"),
            ServerHealthProblemInfo(id: "memory", title: "memory", code: "memory_low", message: "メモリが足りません。", fix: nil),
        ]
        g.healthResult = .success(ServerHealthInfo(checkedAt: at, problems: problems))
        await vm.reload()
        XCTAssertEqual(vm.health?.problems, problems)
        XCTAssertEqual(vm.health?.checkedAt, at)
        // すべて正常: 時刻だけ
        g.healthResult = .success(ServerHealthInfo(checkedAt: at, problems: []))
        await vm.reload()
        XCTAssertEqual(vm.health, ServerHealthInfo(checkedAt: at, problems: []))
        // 取り直して結果が無くなったら、前の警告を残さない
        g.healthResult = .success(nil)
        await vm.reload()
        XCTAssertNil(vm.health)
    }

    func testServerHealthFailureClearsTheWarningAndKeepsTheLists() async {
        let g = FakeAdminGateway()
        g.devicesResult = .success([Fx.device("d1")])
        g.healthResult = .success(ServerHealthInfo(checkedAt: Date(timeIntervalSince1970: 1_800_000_000), problems: []))
        let vm = AdminViewModel(gateway: g)
        await vm.reload()
        XCTAssertNotNil(vm.health)
        g.healthResult = .failure(.communication)
        await vm.reload()
        XCTAssertNil(vm.health, "読めなかった結果を、最新の状態のように残さない")
        XCTAssertEqual(vm.loadState, .loaded)
        XCTAssertEqual(vm.devices.count, 1)
    }

    func testReloadLoadsPendingMembersAndDevices() async {
        let g = FakeAdminGateway()
        g.pendingResult = .success([Fx.member])
        g.devicesResult = .success([Fx.device("d1"), Fx.device("d2", active: false)])
        let vm = AdminViewModel(gateway: g)
        await vm.reload()
        XCTAssertEqual(vm.loadState, .loaded)
        XCTAssertEqual(vm.pending.map(\.id), ["m-1"])
        XCTAssertEqual(vm.devices.count, 2)
    }

    func testReloadFailureShowsError() async {
        let g = FakeAdminGateway()
        g.devicesResult = .failure(.communication)
        let vm = AdminViewModel(gateway: g)
        await vm.reload()
        XCTAssertEqual(vm.loadState, .failed(.communication))
    }

    func testInviteShowsQrAndExpiry() async {
        let g = FakeAdminGateway()
        let info = InviteInfo(qr: "gkx://invite?v=1&t=abc", expiresAt: Date(timeIntervalSince1970: 1_800_000_000))
        g.inviteResult = .success(info)
        let vm = AdminViewModel(gateway: g)
        await vm.createInvite()
        XCTAssertEqual(vm.invite, info)
        XCTAssertNil(vm.inviteError)
        vm.clearInvite()
        XCTAssertNil(vm.invite)
    }

    func testInviteFailureKeepsNoQr() async {
        let g = FakeAdminGateway()
        g.inviteResult = .failure(.adminKeyUnavailable)
        let vm = AdminViewModel(gateway: g)
        await vm.createInvite()
        XCTAssertNil(vm.invite)
        XCTAssertEqual(vm.inviteError, .adminKeyUnavailable)
    }

    func testRevokeRequiresConfirmationThenShowsGuidance() async {
        let g = FakeAdminGateway()
        g.devicesResult = .success([Fx.device("d1")])
        g.revokeResult = .success(Fx.guidance)
        let vm = AdminViewModel(gateway: g)
        await vm.reload()
        vm.requestRevoke(vm.devices[0])
        XCTAssertEqual(vm.revokeCandidate?.id, "d1")
        XCTAssertTrue(g.revokeCalls.isEmpty, "確認の前には無効化しない")
        await vm.confirmRevoke()
        XCTAssertEqual(g.revokeCalls, ["d1"])
        XCTAssertNil(vm.revokeCandidate)
        // FR-011: パスワード変更を促す案内と、端末内データは消せない案内
        XCTAssertEqual(vm.guidance?.passwordChangePrompt, Fx.guidance.passwordChangePrompt)
        XCTAssertEqual(vm.guidance?.dataNotErasableNotice, Fx.guidance.dataNotErasableNotice)
    }

    /// 確認ダイアログは、押したボタンの処理より先に閉じて候補を消す(`cancelRevoke()`)。それでもダイアログの端末で無効化する。
    func testRevokeFromDialogWorksAfterDialogClearedCandidate() async {
        let g = FakeAdminGateway()
        g.revokeResult = .success(Fx.guidance)
        let vm = AdminViewModel(gateway: g)
        let device = Fx.device("d1")
        vm.requestRevoke(device)
        vm.cancelRevoke() // ダイアログが閉じた
        await vm.confirmRevoke(device)
        XCTAssertEqual(g.revokeCalls, ["d1"])
        XCTAssertNotNil(vm.guidance)
    }

    func testCancelRevokeDoesNothing() async {
        let g = FakeAdminGateway()
        let vm = AdminViewModel(gateway: g)
        vm.requestRevoke(Fx.device("d1"))
        vm.cancelRevoke()
        await vm.confirmRevoke()
        XCTAssertTrue(g.revokeCalls.isEmpty)
        XCTAssertNil(vm.guidance)
    }

    func testAlreadyRevokedDeviceCannotBeRevokedAgain() {
        let vm = AdminViewModel(gateway: FakeAdminGateway())
        vm.requestRevoke(Fx.device("d1", active: false))
        XCTAssertNil(vm.revokeCandidate)
    }

    /// 自分の端末(この端末)は無効化させない。押すと自分が締め出される(HIG 点検 2026-11-29)。
    func testThisDeviceCannotBeRevoked() async {
        let g = FakeAdminGateway()
        let vm = AdminViewModel(gateway: g)
        let mine = Fx.device("d1", this: true)
        vm.requestRevoke(mine)
        XCTAssertNil(vm.revokeCandidate)
        await vm.confirmRevoke(mine)
        XCTAssertTrue(g.revokeCalls.isEmpty, "直接呼んでもサーバーに送らない")
    }

    func testLastActiveDeviceIsExplainedAndNoGuidance() async {
        let g = FakeAdminGateway()
        g.revokeResult = .failure(.lastActiveDevice)
        let vm = AdminViewModel(gateway: g)
        vm.requestRevoke(Fx.device("d1"))
        await vm.confirmRevoke()
        XCTAssertEqual(vm.revokeError, .lastActiveDevice)
        XCTAssertNil(vm.guidance)
        XCTAssertTrue(AdminFailure.lastActiveDevice.message.contains("最後の有効な端末"))
    }
}

// MARK: - 承認

@MainActor
final class ApprovalViewModelTests: XCTestCase {
    func testCannotApproveUntilWordsAreConfirmed() async {
        let g = FakeAdminGateway()
        let vm = ApprovalViewModel(member: Fx.member, gateway: g)
        XCTAssertFalse(vm.canApprove)
        await vm.approve()
        XCTAssertTrue(g.approveCalls.isEmpty, "確認する前には承認しない")
        vm.confirmedMatch = true
        XCTAssertTrue(vm.canApprove)
    }

    func testApprovePassesDisplayedWords() async {
        let g = FakeAdminGateway()
        let vm = ApprovalViewModel(member: Fx.member, gateway: g)
        vm.confirmedMatch = true
        await vm.approve()
        XCTAssertTrue(vm.approved)
        XCTAssertEqual(g.approveCalls.count, 1)
        XCTAssertEqual(g.approveCalls[0].0, "m-1")
        XCTAssertEqual(g.approveCalls[0].1, "bomen dilar fuoy gany hepik lor mus nel pib rak")
        XCTAssertFalse(vm.canApprove, "承認後は再度押せない")
    }

    func testFingerprintMismatchWarnsAndBlocksFurtherApproval() async {
        let g = FakeAdminGateway()
        g.approveResult = .failure(.fingerprintMismatch)
        let vm = ApprovalViewModel(member: Fx.member, gateway: g)
        vm.confirmedMatch = true
        await vm.approve()
        XCTAssertFalse(vm.approved)
        XCTAssertEqual(vm.error, .fingerprintMismatch)
        XCTAssertTrue(vm.error?.isSecurityWarning == true)
        XCTAssertTrue(vm.stale)
        XCTAssertFalse(vm.confirmedMatch)
        vm.confirmedMatch = true
        XCTAssertFalse(vm.canApprove, "古い単語列では承認できない")
    }

    func testOtherFailureAllowsRetryAfterReconfirm() async {
        let g = FakeAdminGateway()
        g.approveResult = .failure(.communication)
        let vm = ApprovalViewModel(member: Fx.member, gateway: g)
        vm.confirmedMatch = true
        await vm.approve()
        XCTAssertEqual(vm.error, .communication)
        XCTAssertFalse(vm.stale)
        vm.confirmedMatch = true
        XCTAssertTrue(vm.canApprove)
    }
}

// MARK: - 復元の宣言

@MainActor
final class RestoreDeclarationViewModelTests: XCTestCase {
    private func readyModel(_ g: FakeAdminGateway) async -> RestoreDeclarationViewModel {
        g.prepareResult = .success(Fx.draft())
        let vm = RestoreDeclarationViewModel(gateway: g)
        await vm.prepare()
        return vm
    }

    private func checkAll(_ vm: RestoreDeclarationViewModel) { Fx.items.forEach { vm.setChecked($0.id, true) } }

    func testPrepareShowsConfirmCodeAndFiveItems() async {
        let vm = await readyModel(FakeAdminGateway())
        XCTAssertEqual(vm.phase, .ready)
        XCTAssertEqual(vm.draft?.confirmCode, "ANDB-B1KD-50M1-4AYP")
        XCTAssertEqual(vm.draft?.checklist.count, 5)
    }

    func testCannotDeclareWithoutCodeAndChecks() async {
        let g = FakeAdminGateway()
        let vm = await readyModel(g)
        XCTAssertFalse(vm.canDeclare)
        vm.setCodeInput("andbb1kd50m14ayp")
        XCTAssertFalse(vm.canDeclare, "確認項目が未チェック")
        checkAll(vm)
        XCTAssertTrue(vm.canDeclare)
        vm.setChecked("k3", false)
        XCTAssertFalse(vm.canDeclare, "1 件でも欠けたら宣言できない")
        vm.setChecked("k3", true)
        vm.setCodeInput("ANDB-B1KD")
        XCTAssertFalse(vm.canDeclare, "確認コードが 16 文字そろっていない")
        await vm.declare()
        XCTAssertTrue(g.declareCalls.isEmpty)
    }

    func testCodeInputIsFormattedFourByFour() async {
        let vm = await readyModel(FakeAdminGateway())
        vm.setCodeInput("andbb1kd 50m1-4ayp-extra")
        XCTAssertEqual(vm.codeInput, "ANDB-B1KD-50M1-4AYP")
        XCTAssertEqual(RestoreCodeFormat.format("ab"), "AB")
        XCTAssertEqual(RestoreCodeFormat.format("abcde"), "ABCD-E")
    }

    func testDeclareSuccess() async {
        let g = FakeAdminGateway()
        g.declareResult = .success(Fx.outcome)
        let vm = await readyModel(g)
        vm.setCodeInput("ANDB-B1KD-50M1-4AYP")
        checkAll(vm)
        await vm.declare()
        XCTAssertEqual(vm.phase, .declared(Fx.outcome))
        XCTAssertEqual(g.declareCalls.count, 1)
        XCTAssertEqual(g.declareCalls[0].code, "ANDB-B1KD-50M1-4AYP")
        XCTAssertTrue(g.declareCalls[0].ack)
    }

    func testConfirmCodeMismatchStaysOnFormAndClearsOnEdit() async {
        let g = FakeAdminGateway()
        g.declareResult = .failure(.confirmCodeMismatch)
        let vm = await readyModel(g)
        vm.setCodeInput("ZZZZ-ZZZZ-ZZZZ-ZZZZ")
        checkAll(vm)
        await vm.declare()
        XCTAssertEqual(vm.error, .confirmCodeMismatch)
        XCTAssertEqual(vm.phase, .ready)
        vm.setCodeInput("ANDB-B1KD-50M1-4AYP")
        XCTAssertNil(vm.error)
    }

    func testRestoreMismatchStopsAndAllowsRestart() async {
        let g = FakeAdminGateway()
        g.declareResult = .failure(.restoreMismatch)
        let vm = await readyModel(g)
        vm.setCodeInput("ANDB-B1KD-50M1-4AYP")
        checkAll(vm)
        await vm.declare()
        XCTAssertEqual(vm.error, .restoreMismatch)
        XCTAssertEqual(vm.phase, .unavailable(.restoreMismatch))
        XCTAssertFalse(vm.canDeclare)
        // 取り直すと入力もチェックも空から
        g.prepareResult = .success(Fx.draft(code: "WXYZ-1234-5678-9ABC"))
        await vm.prepare()
        XCTAssertEqual(vm.phase, .ready)
        XCTAssertEqual(vm.codeInput, "")
        XCTAssertTrue(vm.checkedItemIds.isEmpty)
        XCTAssertEqual(g.prepareCount, 2)
    }

    func testPrepareErrorsAreDistinguished() async {
        for e in [AdminFailure.notRestored, .adminKeyUnavailable, .notAdmin, .serverIdMismatch] {
            let g = FakeAdminGateway()
            g.prepareResult = .failure(e)
            let vm = RestoreDeclarationViewModel(gateway: g)
            await vm.prepare()
            XCTAssertEqual(vm.phase, .unavailable(e))
            XCTAssertFalse(vm.canDeclare)
        }
        let messages = Set([AdminFailure.notRestored, .adminKeyUnavailable, .confirmCodeMismatch, .restoreMismatch].map(\.message))
        XCTAssertEqual(messages.count, 4, "4 つのエラーは別々の文言")
    }

    func testNotRestoredDuringDeclareStops() async {
        let g = FakeAdminGateway()
        g.declareResult = .failure(.notRestored)
        let vm = await readyModel(g)
        vm.setCodeInput("ANDB-B1KD-50M1-4AYP")
        checkAll(vm)
        await vm.declare()
        XCTAssertEqual(vm.phase, .unavailable(.notRestored))
    }
}

// MARK: - Kotlin の型の変換・QR

@MainActor
final class AdminBridgeTests: XCTestCase {
    func testKotlinErrorsMapToFailures() {
        XCTAssertEqual(AdminFailure(kotlin: AdminErrorLastActiveDevice.shared), .lastActiveDevice)
        XCTAssertEqual(AdminFailure(kotlin: AdminErrorFingerprintMismatch.shared), .fingerprintMismatch)
        XCTAssertEqual(AdminFailure(kotlin: AdminErrorConfirmCodeMismatch.shared), .confirmCodeMismatch)
        XCTAssertEqual(AdminFailure(kotlin: AdminErrorRestoreMismatch.shared), .restoreMismatch)
        XCTAssertEqual(AdminFailure(kotlin: AdminErrorNotRestored.shared), .notRestored)
        XCTAssertEqual(AdminFailure(kotlin: AdminErrorAdminKeyUnavailable.shared), .adminKeyUnavailable)
        XCTAssertEqual(AdminFailure(kotlin: AdminErrorNotAdmin.shared), .notAdmin)
    }

    func testRevocationNoticesComeFromKotlin() {
        let prompt = RevocationNotices.shared.passwordChangePrompt(memberDisplayName: "はなこ")
        XCTAssertTrue(prompt.contains("はなこ"))
        XCTAssertTrue(RevocationNotices.shared.DATA_NOT_ERASABLE.contains("消せません"))
    }

    func testNoGatewayWhenNotUnlocked() {
        XCTAssertNil(KotlinAdminGateway.make(from: nil))
    }

    func testQrImageRoundTrips() throws {
        let text = "gkx://invite?v=1&u=https%3A%2F%2F100.64.0.1%3A8443&t=abcDEF123&r=member&ak=AAAA"
        let image = try XCTUnwrap(QRCodeImage.make(from: text, side: 280, scale: 2))
        XCTAssertGreaterThan(image.size.width, 100)
        XCTAssertEqual(QRCodeImage.decode(image), text)
    }
}
