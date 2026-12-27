import XCTest
@testable import GilKaxa

/// 導入の後半の案内(FR-031)。次の段は Kotlin が決めた値(ここでは差し替えの口の値)をそのまま使う。
@MainActor
final class SetupGuideTests: XCTestCase {
    private func model(_ next: SetupStepModel, _ approver: ApproverSetupModel, autoFill: Bool = false) -> SetupGuideModel {
        SetupGuideModel(next: next, approver: approver, autoFillEnabled: autoFill)
    }

    func testGuideOpensAfterOnboardingOnlyWhenSomethingIsLeft() async {
        let gateway = InMemorySetupGuideGateway(model(.chooseApprover, .choose))
        let c = SetupGuideCoordinator { gateway }
        await c.startAfterOnboarding()
        XCTAssertTrue(c.presented)
        XCTAssertEqual(c.model?.next, .chooseApprover)

        let done = InMemorySetupGuideGateway(model(.done, .configured, autoFill: true))
        let c2 = SetupGuideCoordinator { done }
        await c2.startAfterOnboarding()
        XCTAssertFalse(c2.presented, "することが残っていなければ出さない")
    }

    func testGuideStaysClosedWhenItCannotBeRead() async {
        let c = SetupGuideCoordinator { InMemorySetupGuideGateway(nil) }
        await c.startAfterOnboarding()
        XCTAssertFalse(c.presented)
        XCTAssertNil(c.model)
    }

    /// 読み直しのあいだにロックされたら(clear)、遅れて届いた応答で案内を立てない。古い応答で新しい内容も上書きしない。
    func testAStaleReadNeitherReopensAfterLockNorOverwritesANewerRead() async {
        @MainActor final class SlowFirst: SetupGuideGateway {
            var calls = 0
            func guide() async -> SetupGuideModel? {
                calls += 1
                if calls == 1 {
                    try? await Task.sleep(nanoseconds: 200_000_000)
                    return SetupGuideModel(next: .chooseApprover, approver: .choose, autoFillEnabled: false)
                }
                return SetupGuideModel(next: .done, approver: .configured, autoFillEnabled: true)
            }
        }
        let locked = SlowFirst()
        let c = SetupGuideCoordinator { locked }
        let start = Task { await c.startAfterOnboarding() }
        while locked.calls == 0 { await Task.yield() }
        c.clear() // ロック
        await start.value
        XCTAssertNil(c.model)
        XCTAssertFalse(c.presented, "ロックの後に案内を出さない")

        let gateway = SlowFirst()
        let c2 = SetupGuideCoordinator { gateway }
        let first = Task { await c2.refresh() }
        while gateway.calls == 0 { await Task.yield() }
        await c2.refresh()
        await first.value
        XCTAssertEqual(c2.model?.next, .done, "後から読んだ内容が残る")
    }

    func testDisabledCoordinatorNeverReads() async {
        let gateway = InMemorySetupGuideGateway(model(.chooseApprover, .choose))
        let c = SetupGuideCoordinator(enabled: false) { gateway }
        await c.startAfterOnboarding()
        await c.refresh()
        XCTAssertFalse(c.presented)
        XCTAssertEqual(gateway.reads, 0)
    }

    func testReminderShowsOnlyWhileAnApproverCanBeChosenAndTheGuideIsClosed() async {
        let gateway = InMemorySetupGuideGateway(model(.chooseApprover, .choose))
        let c = SetupGuideCoordinator { gateway }
        await c.startAfterOnboarding()
        XCTAssertFalse(c.showsApproverReminder, "案内を出しているあいだは重ねて出さない")
        c.close()
        XCTAssertTrue(c.showsApproverReminder)

        for approver in [ApproverSetupModel.configured, .waitingForApproval, .noOneToChoose, .unknown] {
            gateway.model = model(.enableAutoFill, approver)
            await c.refresh()
            XCTAssertFalse(c.showsApproverReminder, "\(approver)")
        }
    }

    func testClearDropsTheGuide() async {
        let c = SetupGuideCoordinator { InMemorySetupGuideGateway(self.model(.chooseApprover, .choose)) }
        await c.startAfterOnboarding()
        c.clear()
        XCTAssertFalse(c.presented)
        XCTAssertNil(c.model)
    }

    // MARK: 未接続の案内(Tailscale)

    func testTailscaleHintFollowsTheKotlinDecisionOnEveryStateChange() {
        let src = ManualSyncSource(.idle(lastSyncedAt: Date()))
        var hint = false
        let m = SyncStatusViewModel(source: src, gateway: InMemoryItemsGateway(), tailscaleHint: { hint })
        m.start()
        XCTAssertFalse(m.showsTailscaleHint)
        hint = true
        src.emit(.offline(reason: "network_error"))
        XCTAssertTrue(m.showsTailscaleHint)
        hint = false
        src.emit(.idle(lastSyncedAt: Date()))
        XCTAssertFalse(m.showsTailscaleHint)
        m.stop()
    }

    func testNetworkMonitorReportsOnlineUntilAPathSaysOtherwise() {
        let monitor = NetworkMonitor {}
        XCTAssertTrue(monitor.isOnline, "まだ分からないあいだは、オンラインとして扱う(案内を出す側に倒す)")
        monitor.update(satisfied: false)
        XCTAssertFalse(monitor.isOnline)
        monitor.update(satisfied: true)
        XCTAssertTrue(monitor.isOnline)
    }
}
