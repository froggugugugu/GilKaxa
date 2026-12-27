import GkxApp
import XCTest
@testable import GilKaxa

/// T129: 家族リカバリー(FR-023)。設定・承認・見張りと停止・取り消し・新しい端末。
@MainActor
final class RecoveryTests: XCTestCase {
    // MARK: 残り時間の文

    func testRemainingText() {
        XCTAssertEqual(RecoveryRemainingText.text(seconds: 172_800), "あと 48 時間")
        XCTAssertEqual(RecoveryRemainingText.text(seconds: 172_740), "あと 47 時間 59 分")
        XCTAssertEqual(RecoveryRemainingText.text(seconds: 61), "あと 2 分", "分は切り上げる(残っているのに 0 分と出さない)")
        XCTAssertEqual(RecoveryRemainingText.text(seconds: 0), "まもなく")
        XCTAssertEqual(RecoveryRemainingText.days(seconds: 29 * 86_400 + 5), "あと 29 日")
        XCTAssertEqual(RecoveryRemainingText.days(seconds: 3_600), "あと 1 時間")
    }

    // MARK: 見張りと停止

    private func watch(_ gateway: InMemoryRecoveryWatchGateway?, uptime: @escaping () -> TimeInterval = { 0 }) -> RecoveryWatchModel {
        RecoveryWatchModel(gateway: { gateway }, uptime: uptime)
    }

    func testAlertShowsRemainingTimeFromElapsedSecondsAndCanBeStopped() async {
        var s = RecoveryStatusModel()
        s.incoming = [InMemoryRecoveryWatchGateway.request("r1", approver: "花子", seconds: 172_800)]
        let gateway = InMemoryRecoveryWatchGateway(s)
        var now: TimeInterval = 1_000
        let model = watch(gateway) { now }
        await model.refresh()
        let alert = try? XCTUnwrap(model.alert)
        XCTAssertTrue(model.alertMessage(alert!).contains("あと 48 時間"), model.alertMessage(alert!))
        XCTAssertTrue(model.alertMessage(alert!).contains("承認者: 花子"))

        now += 3_600 // 読んでから 1 時間(端末の時計の絶対値ではなく、経過で数える)
        XCTAssertTrue(model.alertMessage(alert!).contains("あと 47 時間"), model.alertMessage(alert!))

        let stopped = await model.cancel(requestId: "r1")
        XCTAssertTrue(stopped)
        XCTAssertEqual(gateway.cancelled, ["r1"])
        XCTAssertNil(model.alert, "止めたら知らせを消す")
    }

    func testReadyRequestTellsToStopImmediately() async {
        var s = RecoveryStatusModel()
        s.incoming = [InMemoryRecoveryWatchGateway.request("r1", stage: .ready, seconds: 0)]
        let model = watch(InMemoryRecoveryWatchGateway(s))
        await model.refresh()
        XCTAssertTrue(model.alertMessage(model.alert!).contains("すぐに止めてください"))
    }

    func testFinishedRequestsAreNotAlerts() async {
        var s = RecoveryStatusModel()
        s.incoming = [
            InMemoryRecoveryWatchGateway.request("r1", stage: .cancelled), InMemoryRecoveryWatchGateway.request("r2", stage: .completed),
            InMemoryRecoveryWatchGateway.request("r3", stage: .expired), InMemoryRecoveryWatchGateway.request("r4", stage: .unknown),
        ]
        let model = watch(InMemoryRecoveryWatchGateway(s))
        await model.refresh()
        XCTAssertNil(model.alert)
    }

    func testNetworkFailureKeepsTheLastStatusButNotEnrolledClearsIt() async {
        var s = RecoveryStatusModel()
        s.incoming = [InMemoryRecoveryWatchGateway.request()]
        let gateway = InMemoryRecoveryWatchGateway(s)
        let model = watch(gateway)
        await model.refresh()
        gateway.statusFailure = .network
        await model.refresh()
        XCTAssertNotNil(model.alert, "通信の失敗で、進行中の知らせを消さない")
        gateway.statusFailure = .deviceRevoked
        await model.refresh()
        XCTAssertNil(model.status)
    }

    /// 読み直しが失敗し続けても、残り時間は読んだ時点からの経過で減る(「あと 48 時間」のまま残らない)。
    func testRemainingTimeKeepsCountingDownWhenRefreshFails() async {
        var s = RecoveryStatusModel()
        s.incoming = [InMemoryRecoveryWatchGateway.request("r1", seconds: 172_800)]
        let gateway = InMemoryRecoveryWatchGateway(s)
        var now: TimeInterval = 1_000
        let model = watch(gateway) { now }
        await model.refresh()
        gateway.statusFailure = .network
        now += 3_600 * 10 // スリープを含めて 10 時間
        await model.refresh()
        let alert = model.alert!
        XCTAssertTrue(model.alertMessage(alert).contains("あと 38 時間"), model.alertMessage(alert))
        now += 3_600 * 40
        XCTAssertEqual(model.remainingText(alert), "まもなく")
    }

    /// 既定の時計は、スリープ中も進む単調な時計(起動からの経過 `systemUptime` はスリープ中に止まる)。
    func testDefaultClockIsMonotonicAndNeverBehindTheAwakeUptime() {
        let a = RecoveryWatchModel.continuousSeconds()
        let awake = ProcessInfo.processInfo.systemUptime
        let b = RecoveryWatchModel.continuousSeconds()
        XCTAssertGreaterThanOrEqual(b, a)
        XCTAssertGreaterThanOrEqual(b, awake - 1, "スリープの分だけ、起きていた時間より長い(短くはならない)")
        XCTAssertEqual(TimeInterval(clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW)) / 1_000_000_000, b, accuracy: 1)
    }

    /// 遅れて届いた古い応答で、後から読んだ内容を上書きしない。
    func testAStaleStatusDoesNotOverwriteANewerOne() async {
        @MainActor final class SlowFirst: RecoveryWatchGateway {
            var calls = 0
            var familyInProgress: [RecoveryNoticeModel] { [] }
            func status() async -> Result<RecoveryStatusModel, RecoveryFailure> {
                calls += 1
                var s = RecoveryStatusModel()
                if calls == 1 {
                    try? await Task.sleep(nanoseconds: 200_000_000)
                    s.incoming = [InMemoryRecoveryWatchGateway.request("old")]
                    s.alert = s.incoming.first
                }
                return .success(s)
            }
            func cancel(requestId: String) async -> RecoveryFailure? { nil }
            func undo(requestId: String, secretKey: String, oldPassword: String) async -> RecoveryFailure? { nil }
        }
        let gateway = SlowFirst()
        let model = RecoveryWatchModel(gateway: { gateway }, uptime: { 0 })
        let first = Task { await model.refresh() }
        while gateway.calls == 0 { await Task.yield() }
        await model.refresh() // 後から始めた読み直し(止めた後の状態)
        XCTAssertNil(model.alert)
        await first.value
        XCTAssertNil(model.alert, "古い応答で、止めた知らせが戻らない")
        XCTAssertEqual(gateway.calls, 2)
    }

    /// 取り消せる完了が 1 件だけでも、取り消しの画面を出しているあいだは帯を残す(「取り消しました」を出す前に閉じない)。
    func testBannerStaysWhileTheUndoScreenIsOpenEvenAfterTheLastUndoIsGone() async {
        var s = RecoveryStatusModel()
        s.undos = [RecoveryUndoModel(requestId: "u1", completedAt: Date(), secondsLeft: 86_400)]
        let model = watch(InMemoryRecoveryWatchGateway(s))
        await model.refresh()
        XCTAssertTrue(model.showsBanner)
        model.undoPresented = true
        let screen = RecoveryUndoViewModel(watch: model)
        screen.oldPassword = "old"
        await screen.submit()
        XCTAssertTrue(screen.done)
        XCTAssertTrue(model.undos.isEmpty)
        XCTAssertTrue(model.showsBanner, "画面を閉じるまで残す")
        model.undoPresented = false
        XCTAssertFalse(model.showsBanner)
    }

    /// 家族のだれかの復旧: 自分のほかの人の分だけを帯に出す。本人向けの帯(止める)とは別の文で、残りは経過で減る。
    func testFamilyNoticesShowOthersOnlyAndCountDown() async {
        let gateway = InMemoryRecoveryWatchGateway()
        gateway.familyInProgress = [
            RecoveryNoticeModel(memberId: "m-child", memberName: "子", isSelf: false, remaining: { max(0, 172_800 - $0) }),
            RecoveryNoticeModel(memberId: "m-me", memberName: "あなた", isSelf: true, remaining: { max(0, 100 - $0) }),
        ]
        var now: TimeInterval = 0
        let model = watch(gateway) { now }
        XCTAssertFalse(model.showsBanner)
        model.refreshFamily()
        XCTAssertEqual(model.familyNotices.map(\.memberId), ["m-child"])
        XCTAssertTrue(model.showsBanner, "家族の復旧だけでも帯を出す")
        XCTAssertNil(model.alert, "本人向けの「止める」は出さない")
        let text = model.familyMessage(model.familyNotices[0])
        XCTAssertTrue(text.contains("子のアカウントの復旧が進んでいます"), text)
        XCTAssertTrue(text.contains("あと 48 時間"), text)
        XCTAssertFalse(text.contains("止めてください"), "本人向けの文と区別する")
        now = 3_600 * 47
        XCTAssertTrue(model.familyMessage(model.familyNotices[0]).contains("あと 1 時間"))
        now = 3_600 * 49
        XCTAssertTrue(model.familyMessage(model.familyNotices[0]).contains("48 時間が過ぎています"))

        // ロック(同期の値が空になる)・復旧の終わりで消える
        gateway.familyInProgress = []
        await model.refresh()
        XCTAssertTrue(model.familyNotices.isEmpty)
        XCTAssertFalse(model.showsBanner)
    }

    func testCancelFailureIsShown() async {
        var s = RecoveryStatusModel()
        s.incoming = [InMemoryRecoveryWatchGateway.request()]
        let gateway = InMemoryRecoveryWatchGateway(s)
        let model = watch(gateway)
        await model.refresh()
        gateway.nextFailure = .requestClosed
        let stopped = await model.cancel(requestId: "r1")
        XCTAssertFalse(stopped)
        XCTAssertEqual(model.errorMessage, RecoveryFailure.requestClosed.message)
    }

    func testNoGatewayMeansNothingToWatch() async {
        let model = watch(nil)
        await model.refresh()
        XCTAssertNil(model.status)
        let f = await model.undo(requestId: "x", secretKey: "", oldPassword: "p")
        XCTAssertEqual(f, .notEnrolled)
    }

    // MARK: 取り消し(複数の完了)

    private func undoStatus() -> RecoveryStatusModel {
        var s = RecoveryStatusModel()
        s.undos = [
            RecoveryUndoModel(requestId: "new", completedAt: Date(timeIntervalSince1970: 2_000), secondsLeft: 29 * 86_400),
            RecoveryUndoModel(requestId: "old", completedAt: Date(timeIntervalSince1970: 1_000), secondsLeft: 20 * 86_400),
        ]
        return s
    }

    func testUndoingAnOlderRecoverySaysLaterOnesGoToo() async {
        let gateway = InMemoryRecoveryWatchGateway(undoStatus())
        let w = watch(gateway)
        await w.refresh()
        let model = RecoveryUndoViewModel(watch: w)
        XCTAssertEqual(model.selected, "new", "既定はいちばん新しい完了")
        XCTAssertFalse(model.consequence.contains("まとめて"))
        XCTAssertTrue(model.consequence.contains("選んだ復旧の直前のマスターパスワード"))

        model.selected = "old"
        XCTAssertEqual(model.laterCount, 1)
        XCTAssertTrue(model.consequence.contains("後の 1 件の復旧も、まとめて無かったことになります"), model.consequence)

        XCTAssertFalse(model.canSubmit, "パスワードが空では送れない")
        model.oldPassword = "before the first recovery"
        await model.submit()
        XCTAssertTrue(model.done)
        XCTAssertEqual(gateway.undone.map(\.requestId), ["old"])
        XCTAssertEqual(gateway.undone.first?.oldPassword, "before the first recovery")
        XCTAssertTrue(w.undos.isEmpty, "古いほうを取り消すと、後の完了も消える")
        XCTAssertEqual(model.oldPassword, "", "送ったらパスワードを消す")
    }

    func testUndoAsksForSecretKeyOnlyWhenTheDeviceHasNone() async {
        let gateway = InMemoryRecoveryWatchGateway(undoStatus())
        let w = watch(gateway)
        await w.refresh()
        let model = RecoveryUndoViewModel(watch: w)
        XCTAssertFalse(model.needsSecretKey)
        model.oldPassword = "p"
        gateway.nextFailure = .invalidSecretKey
        await model.submit()
        XCTAssertTrue(model.needsSecretKey)
        XCTAssertFalse(model.done)
        XCTAssertEqual(model.failure, .invalidSecretKey)

        model.oldPassword = "wrong"
        gateway.nextFailure = .wrongCredentials
        await model.submit()
        XCTAssertEqual(model.failure, .wrongCredentials)
        XCTAssertEqual(w.undos.count, 2, "失敗したら何も消えない")
    }

    // MARK: 設定(承認者 1 人)

    private func overview(configured: Bool = false) -> RecoveryOverviewModel {
        var o = RecoveryOverviewModel()
        o.canConfigure = true
        o.candidates = [
            ApproverCandidateModel(memberId: "hanako", displayName: "花子", isServerAdmin: false),
            ApproverCandidateModel(memberId: "taro", displayName: "太郎", isServerAdmin: true),
        ]
        if configured {
            o.configured = true
            o.approverMemberId = "hanako"
            o.approverName = "花子"
        }
        return o
    }

    func testChoosingTheServerAdminShowsAWarningButIsAllowed() async {
        let gateway = InMemoryRecoverySetupGateway(overview())
        let model = RecoverySetupViewModel(gateway: gateway)
        await model.load()
        model.selected = "hanako"
        XCTAssertNil(model.selectionWarning)
        model.selected = "taro"
        XCTAssertTrue(model.selectionWarning?.contains("異なる人にしてください") == true)

        model.password = gateway.password
        await model.submit()
        XCTAssertEqual(model.overview?.approverName, "太郎")
        XCTAssertTrue(model.configuredWarning?.contains("異なる人にしてください") == true, "設定したあとも注意を出し続ける")
        XCTAssertNil(model.selected)
        XCTAssertEqual(model.password, "")
    }

    func testWrongPasswordIsShownAndNothingChanges() async {
        let gateway = InMemoryRecoverySetupGateway(overview())
        let model = RecoverySetupViewModel(gateway: gateway)
        await model.load()
        model.selected = "hanako"
        XCTAssertFalse(model.canSubmit, "パスワードが空では送れない")
        model.password = "wrong"
        await model.submit()
        XCTAssertEqual(model.errorMessage, RecoveryFailure.wrongCredentials.message)
        XCTAssertEqual(model.overview?.configured, false)
        XCTAssertEqual(model.password, "")
    }

    func testMissingSecretKeyAsksForIt() async {
        let gateway = InMemoryRecoverySetupGateway(overview())
        let model = RecoverySetupViewModel(gateway: gateway)
        await model.load()
        model.selected = "hanako"
        model.password = gateway.password
        gateway.nextFailure = .invalidSecretKey
        await model.submit()
        XCTAssertTrue(model.needsSecretKey)
    }

    func testTheCurrentApproverCannotBeChosenAgainAndCanBeRemoved() async {
        let gateway = InMemoryRecoverySetupGateway(overview(configured: true))
        let model = RecoverySetupViewModel(gateway: gateway)
        await model.load()
        model.selected = "hanako"
        model.password = gateway.password
        XCTAssertFalse(model.canSubmit, "いまの承認者と同じ人は選び直せない")
        await model.remove()
        XCTAssertEqual(model.overview?.configured, false)
    }

    func testLoadFailureIsKept() async {
        let gateway = InMemoryRecoverySetupGateway(overview())
        gateway.nextFailure = .network
        let model = RecoverySetupViewModel(gateway: gateway)
        await model.load()
        XCTAssertEqual(model.loadFailure, .network)
        XCTAssertNil(model.overview)
        await model.load()
        XCTAssertNil(model.loadFailure)
        XCTAssertNotNil(model.overview)
    }

    func testRecordIsRead() async {
        let gateway = InMemoryRecoverySetupGateway(overview())
        gateway.record = RecoveryRecordModel(recoveredAt: Date(timeIntervalSince1970: 100), undoneAt: Date(timeIntervalSince1970: 200))
        let model = RecoverySetupViewModel(gateway: gateway)
        await model.load()
        XCTAssertEqual(model.record?.isUndone, true)
    }

    // MARK: 承認(照合の語)

    func testApprovalNeedsTheWordsToBeConfirmedFirst() async {
        let gateway = InMemoryRecoverySetupGateway()
        let model = RecoveryApproveViewModel(gateway: gateway)

        await model.handleScannedCode("https://example.com")
        XCTAssertEqual(model.failure, .invalidQr)
        XCTAssertEqual(model.step, .scan)
        model.dismissFailure()

        await model.handleScannedCode(" gkx://recover?v=1&m=m&r=r&e=e\n")
        guard case .confirm(let preview) = model.step else { return XCTFail("\(model.step)") }
        XCTAssertEqual(preview.memberName, "次郎")
        XCTAssertEqual(preview.words.count, 4)

        XCTAssertFalse(model.canApprove, "見比べたと答えるまで承認できない")
        await model.approve()
        XCTAssertTrue(gateway.approvedQrs.isEmpty)

        model.confirmed = true
        await model.approve()
        XCTAssertEqual(gateway.approvedQrs, ["gkx://recover?v=1&m=m&r=r&e=e"])
        XCTAssertEqual(model.step, .approved(memberName: "次郎"))
    }

    func testRejectingGoesBackWithoutApproving() async {
        let gateway = InMemoryRecoverySetupGateway()
        let model = RecoveryApproveViewModel(gateway: gateway)
        await model.handleScannedCode("gkx://recover?v=1")
        model.confirmed = true
        model.reject()
        XCTAssertEqual(model.step, .scan)
        XCTAssertFalse(model.confirmed)
        await model.approve()
        XCTAssertTrue(gateway.approvedQrs.isEmpty)
    }

    func testApprovalFailureStaysOnTheConfirmStep() async {
        let gateway = InMemoryRecoverySetupGateway()
        let model = RecoveryApproveViewModel(gateway: gateway)
        await model.handleScannedCode("gkx://recover?v=1")
        model.confirmed = true
        gateway.nextFailure = .requestExists
        await model.approve()
        XCTAssertEqual(model.failure, .requestExists)
        if case .confirm = model.step {} else { XCTFail("\(model.step)") }
    }

    // MARK: 新しい端末

    func testNewDeviceBeginsShowsTheTicketAndFinishesIntoTheKit() async {
        let backend = InMemoryRecoveryNewDeviceBackend()
        var completed: KitSaveDriver?
        let model = RecoveryNewDeviceViewModel(backend: backend, deviceName: "新しい iPhone") { completed = $0 }
        XCTAssertNil(model.ticket)

        backend.beginFailure = .invalidQr
        model.handleScannedCode("nope")
        XCTAssertEqual(model.failure, .invalidQr)
        backend.beginFailure = nil
        model.handleScannedCode("nope")
        XCTAssertNil(model.ticket, "拒んだ QR は、エラーを閉じるまで読み直さない")
        model.dismissFailure()
        model.handleScannedCode("gkx://connect?v=1")
        XCTAssertEqual(model.ticket?.words.count, 4)

        XCTAssertFalse(model.canFinish)
        model.password = "new password 1"
        model.passwordConfirm = "new password 2"
        XCTAssertFalse(model.canFinish, "確認の入力が合うまで進めない")
        model.passwordConfirm = "new password 1"

        // まだ 48 時間が過ぎていない
        await model.finish()
        XCTAssertEqual(model.failure, .notAvailableYet)
        XCTAssertEqual(model.password, "")
        XCTAssertNotNil(model.ticket, "待機中でも、始めた復旧は残す")

        // 応答を失ったときは、同じパスワードで完了の確認をやり直せる
        model.password = "new password 1"
        model.passwordConfirm = "new password 1"
        backend.finishResult = .failure(.completionUnconfirmed)
        await model.finish()
        XCTAssertEqual(model.password, "new password 1")

        backend.finishResult = .success(PlainKitSaveDriver())
        await model.finish()
        XCTAssertTrue(model.succeeded)
        XCTAssertNotNil(completed)
        XCTAssertEqual(backend.finishCalls.last?.deviceName, "新しい iPhone")
        XCTAssertEqual(model.password, "")
    }

    func testPendingTicketIsShownOnReopenAndCanBeAbandoned() {
        let backend = InMemoryRecoveryNewDeviceBackend()
        _ = backend.begin(connectQr: "gkx://connect?v=1")
        let model = RecoveryNewDeviceViewModel(backend: backend) { _ in }
        XCTAssertNotNil(model.ticket, "開き直したら続きから")
        model.abandon()
        XCTAssertNil(model.ticket)
        XCTAssertEqual(backend.abandoned, 1)
    }

    // MARK: 復旧の後のキットの保存

    func testRecoveredKitMustBeConfirmedBeforeItCloses() async {
        let driver = PlainKitSaveDriver()
        var closed = false
        let backend = RecoveredKitBackend(driver: driver) { closed = true }
        let model = OnboardingViewModel(backend: backend)
        guard case .savingKit(let p) = model.step else { return XCTFail("\(model.step)") }
        XCTAssertEqual(p.stage, .presented)
        XCTAssertFalse(model.canFinish)
        await model.finish()
        XCTAssertFalse(closed, "保存を確認するまで閉じない")

        model.markKitSaved(.other)
        model.enteredSecretKey = "wrong"
        model.enteredRecoveryCode = driver.kit.recoveryCode
        model.confirmKit()
        XCTAssertFalse(model.canFinish)
        model.enteredSecretKey = driver.kit.secretKey
        model.confirmKit()
        XCTAssertTrue(model.canFinish)
        await model.finish()
        XCTAssertTrue(closed)
    }

    func testFailureWording() {
        XCTAssertTrue(RecoveryFailure.notAvailableYet.message.contains("止められた可能性"))
        XCTAssertTrue(RecoveryFailure.materialRejected.message.contains("管理者に知らせてください"))
        XCTAssertTrue(RecoveryFailure.completionUnconfirmed.message.contains("アプリを閉じずに"))
        XCTAssertEqual(RecoveryFailure.connection(.network).message, OnboardingFailure.network.kitMessage)
    }

    // MARK: Kotlin の実体(プロセス内の模擬サーバー。48 時間は模擬サーバーの時計を進める)

    private var dirs: [URL] = []
    private let password = "correct horse battery staple"

    override func tearDown() {
        for d in dirs { try? FileManager.default.removeItem(at: d) }
        dirs = []
        super.tearDown()
    }

    private func launch(_ server: LoopbackServer) throws -> AppRuntime {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("gkx-recovery-\(UUID().uuidString)", isDirectory: true)
        dirs.append(dir)
        return try AppFactory(dataDirectory: dir.path, loopback: server).launch()
    }

    private func onboard(_ runtime: AppRuntime, invite: String, name: String) async throws -> UnlockedVault {
        let setup = try XCTUnwrap((runtime.currentState as? AppStateNotEnrolled)?.setup)
        let backend = LiveOnboardingBackend(setup: setup)
        let scan = await backend.scanInvite(invite)
        XCTAssertNil(scan)
        let submit = await backend.submitPassword(displayName: name, deviceName: "\(name)の iPhone", masterPassword: password)
        XCTAssertNil(submit)
        guard case .savingKit(let progress) = backend.step else { throw XCTSkip("キットの保存の段に進んでいない: \(backend.step)") }
        backend.markKitSaved(.printed)
        backend.confirmKit(secretKey: progress.kit.secretKey, recoveryCode: progress.kit.recoveryCode)
        _ = await backend.finish()
        return try XCTUnwrap((runtime.currentState as? AppStateUnlocked)?.vault)
    }

    /// 父(管理者)と子(メンバー)の家を作り、子が父を承認者に選ぶ。
    private func family(_ server: LoopbackServer) async throws -> (father: UnlockedVault, child: UnlockedVault, childRuntime: AppRuntime) {
        let fatherRuntime = try launch(server)
        let father = try await onboard(fatherRuntime, invite: server.issueInvite(role: "admin"), name: "父")
        _ = try await father.syncNow()
        let admin = try XCTUnwrap(KotlinAdminGateway.make(from: fatherRuntime.currentState))
        let invite = try await admin.inviteMember().get()

        let childRuntime = try launch(server)
        let child = try await onboard(childRuntime, invite: invite.qr, name: "子")
        let pending = try await admin.pendingMembers().get()
        let one = try XCTUnwrap(pending.first)
        _ = try await admin.approve(memberId: one.id, confirmedFingerprint: one.fingerprintText).get()
        _ = try await father.syncNow()
        _ = try await child.syncNow()
        return (father, child, childRuntime)
    }

    func testFamilyRecoverySetupApproveWaitFinishAndUndo() async throws {
        let server = LoopbackServer(serverId: LoopbackServer.companion.DEFAULT_SERVER_ID)
        let (father, child, childRuntime) = try await family(server)

        // 設定: 選べるのは父だけで、父はサーバーの管理者(注意を出す。禁止はしない)
        let childSetup = KotlinRecoverySetupGateway(vault: child)
        let before = try await childSetup.overview().get()
        XCTAssertTrue(before.canConfigure)
        XCTAssertFalse(before.configured)
        XCTAssertEqual(before.candidates.map(\.displayName), ["父"])
        XCTAssertEqual(before.candidates.first?.isServerAdmin, true)
        let fatherId = try XCTUnwrap(before.candidates.first?.memberId)

        let wrong = await childSetup.setApprover(memberId: fatherId, secretKey: "", masterPassword: "wrong password")
        XCTAssertEqual(wrong, .failure(.wrongCredentials))
        let configured = try await childSetup.setApprover(memberId: fatherId, secretKey: "", masterPassword: password).get()
        XCTAssertTrue(configured.configured)
        XCTAssertEqual(configured.approverName, "父")
        XCTAssertTrue(configured.approverIsServerAdmin)

        // 承認者の画面: 自分を選んでいる人と、その人の新しい端末に読ませる承認者の QR
        let fatherSetup = KotlinRecoverySetupGateway(vault: father)
        let helping = try await fatherSetup.overview().get()
        XCTAssertEqual(helping.approverFor.map(\.name), ["子"])
        let connectQr = try XCTUnwrap(helping.approverFor.first?.connectQr)

        // 新しい端末: 承認者の QR から復旧の QR と照合の語を作る(通信しない)。開き直しても残る
        let newRuntime = try launch(server)
        let newSetup = try XCTUnwrap((newRuntime.currentState as? AppStateNotEnrolled)?.setup)
        let newDevice = LiveRecoveryNewDeviceBackend(setup: newSetup)
        XCTAssertNil(newDevice.pending())
        XCTAssertEqual(newDevice.begin(connectQr: "gkx://invite?x=1"), .failure(.invalidQr))
        let ticket = try newDevice.begin(connectQr: connectQr).get()
        XCTAssertEqual(newDevice.pending(), ticket)
        XCTAssertFalse(ticket.words.isEmpty)

        // 承認者: 復旧の QR を読むと、本人の名前と同じ照合の語が出る。承認で 48 時間の待機が始まる
        let preview = try await fatherSetup.previewApproval(recoveryQr: ticket.recoveryQr).get()
        XCTAssertEqual(preview.memberName, "子")
        XCTAssertEqual(preview.words, ticket.words, "2 台の照合の語は同じ")
        let approveFailure = await fatherSetup.approve(recoveryQr: ticket.recoveryQr)
        XCTAssertNil(approveFailure)

        // 家族の端末(ここでは父): 次の同期で、子の復旧が進んでいることが分かる(ADR-004 判断 8。画面を開かなくても帯に出す)
        _ = try await father.syncNow()
        let seenByFather = father.familyRecoveriesInProgress
        XCTAssertEqual(seenByFather.count, 1)
        XCTAssertEqual(seenByFather.first?.isSelf, false)
        XCTAssertEqual(seenByFather.first?.memberDisplayName, "子")
        XCTAssertEqual(Double(seenByFather.first?.secondsUntilAvailable ?? 0), 172_800, accuracy: 60)

        // 本人の端末: 進行中の知らせが出て、止められる。残りは約 48 時間
        let childWatch = RecoveryWatchModel(gateway: { KotlinRecoveryWatchGateway(runtime: childRuntime) })
        _ = try await child.syncNow()
        await childWatch.refresh()
        XCTAssertTrue(childWatch.familyNotices.isEmpty, "自分への要求は、家族の知らせには出さない(止められる帯で出す)")
        let alert = try XCTUnwrap(childWatch.alert)
        XCTAssertEqual(alert.stage, .waiting)
        // 「進行中」と「知らせる 1 件」は Kotlin の値の写し
        let kotlin = (try await childRuntime.familyRecoveryStatus() as? RecoveryResultOk<AnyObject>)?.value as? FamilyRecoveryStatus
        XCTAssertNotNil(kotlin)
        XCTAssertEqual(kotlin?.alert?.requestId, alert.requestId)
        XCTAssertEqual(alert.inProgress, kotlin?.alert?.stage.inProgress)
        XCTAssertTrue(alert.inProgress)
        XCTAssertTrue(alert.canCancel)
        XCTAssertEqual(alert.approverName, "父")
        XCTAssertEqual(alert.remaining(0), 172_800, accuracy: 5)
        XCTAssertEqual(alert.remaining(3_600), alert.remaining(0) - 3_600)
        XCTAssertTrue(childWatch.undos.isEmpty)

        // 48 時間が過ぎる前は受け取れない
        let early = await newDevice.finish(newPassword: "brand new password 1", deviceName: "新しい iPhone")
        if case .failure(let f) = early { XCTAssertEqual(f, .notAvailableYet) } else { XCTFail("48 時間の前に完了できた") }
        XCTAssertNotNil(newDevice.pending())

        server.advanceClock(seconds: 172_801)
        await childWatch.refresh()
        XCTAssertEqual(childWatch.alert?.stage, .ready)

        // 完了: 新しい端末は解錠中になり、新しいキットを返す。キットの照合は Kotlin
        let kit = try await newDevice.finish(newPassword: "brand new password 1", deviceName: "新しい iPhone").get()
        XCTAssertTrue(newRuntime.currentState is AppStateUnlocked)
        XCTAssertNil(newDevice.pending())
        XCTAssertEqual(kit.stage, .presented)
        kit.markSaved(.other)
        kit.confirm(secretKey: "AAAAA-AAAAA", recoveryCode: kit.kit.recoveryCode)
        XCTAssertNotEqual(kit.stage, .confirmed)
        kit.confirm(secretKey: kit.kit.secretKey, recoveryCode: kit.kit.recoveryCode)
        XCTAssertEqual(kit.stage, .confirmed)

        // 本人の前からの端末: 知らせは消え、取り消せる完了が 1 件出る。復旧の前のパスワードで取り消せる
        await childWatch.refresh()
        XCTAssertNil(childWatch.alert)
        XCTAssertEqual(childWatch.undos.count, 1)
        let undo = RecoveryUndoViewModel(watch: childWatch)
        undo.oldPassword = "not the old password"
        await undo.submit()
        XCTAssertEqual(undo.failure, .wrongCredentials)
        XCTAssertFalse(undo.done)
        undo.oldPassword = password
        await undo.submit()
        XCTAssertTrue(undo.done, "\(String(describing: undo.failure))")
        XCTAssertTrue(childWatch.undos.isEmpty)
    }

    func testTheMemberCanStopARecoveryAndTheNewDeviceCannotFinish() async throws {
        let server = LoopbackServer(serverId: LoopbackServer.companion.DEFAULT_SERVER_ID)
        let (father, child, childRuntime) = try await family(server)
        let childSetup = KotlinRecoverySetupGateway(vault: child)
        let candidates = try await childSetup.overview().get().candidates
        let fatherId = try XCTUnwrap(candidates.first?.memberId)
        _ = try await childSetup.setApprover(memberId: fatherId, secretKey: "", masterPassword: password).get()

        let fatherSetup = KotlinRecoverySetupGateway(vault: father)
        let helping = try await fatherSetup.overview().get().approverFor
        let connectQr = try XCTUnwrap(helping.first?.connectQr)
        let newRuntime = try launch(server)
        let newDevice = LiveRecoveryNewDeviceBackend(setup: try XCTUnwrap((newRuntime.currentState as? AppStateNotEnrolled)?.setup))
        let ticket = try newDevice.begin(connectQr: connectQr).get()
        let approveFailure = await fatherSetup.approve(recoveryQr: ticket.recoveryQr)
        XCTAssertNil(approveFailure)

        // ロック中でも見張れて、止められる
        child.lock()
        XCTAssertTrue(childRuntime.currentState is AppStateLocked)
        let childWatch = RecoveryWatchModel(gateway: { KotlinRecoveryWatchGateway(runtime: childRuntime) })
        await childWatch.refresh()
        let alert = try XCTUnwrap(childWatch.alert)
        let stopped = await childWatch.cancel(requestId: alert.requestId)
        XCTAssertTrue(stopped)
        XCTAssertNil(childWatch.alert)
        XCTAssertEqual(childWatch.status?.incoming.first?.stage, .cancelled)

        server.advanceClock(seconds: 172_801)
        let late = await newDevice.finish(newPassword: "brand new password 1", deviceName: "新しい iPhone")
        if case .failure(let f) = late { XCTAssertEqual(f, .notAvailableYet) } else { XCTFail("止めた復旧を完了できた") }
        XCTAssertTrue(newRuntime.currentState is AppStateNotEnrolled)
    }
}
