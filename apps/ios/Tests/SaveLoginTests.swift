import XCTest
@testable import GilKaxa

/// 拡張でのログインの保存(FR-047)。何を出すかは Kotlin の計画(ここでは差し替えの値)のまま。承認するまで書かない。
@MainActor
final class SaveLoginTests: XCTestCase {
    private final class Vault: AutoFillVault {
        var plan: SaveLoginPlanModel = .invalid
        var result: SaveLoginResult = .saved
        var savedNew: [SaveLoginRequestModel] = []
        var updates: [(recordId: String, password: String)] = []
        var closed = 0
        var lastSyncedAt: Date?
        func candidates(for sites: [String]) -> [AutoFillCandidateModel] { [] }
        func value(vaultId: String, itemId: String) -> AutoFillValue? { nil }
        func value(recordId: String) -> AutoFillValue? { nil }
        func oneTimeCode(vaultId: String, itemId: String) -> String? { nil }
        func oneTimeCode(recordId: String) -> String? { nil }
        func passkeyCandidates(relyingParty: String, allowed: [Data]) -> [PasskeyCandidateModel] { [] }
        func passkeyAssertion(recordId: String, request: PasskeyRequest) -> PasskeyAssertionValue? { nil }
        func registerPasskey(_ request: PasskeyRegistrationRequest) -> PasskeySaveResult { .failed }
        func planSaveLogin(_ request: SaveLoginRequestModel) -> SaveLoginPlanModel { plan }
        func saveNewLogin(_ request: SaveLoginRequestModel) -> SaveLoginResult { savedNew.append(request); return result }
        func saveLoginUpdate(recordId: String, password: String) -> SaveLoginResult { updates.append((recordId, password)); return result }
        func close() { closed += 1 }
    }

    private struct Backend: AutoFillBackend {
        let result: AutoFillUnlockResult
        func unlock() async -> AutoFillUnlockResult { result }
    }

    private let request = SaveLoginRequestModel(service: .domain, identifier: "example.com", displayName: "", username: "hanako", password: "new-secret")
    private let new = SaveLoginNewModel(name: "example.com", url: "https://example.com", username: "hanako")
    private let target = SaveLoginTargetModel(recordId: "v/i", name: "Example", username: "hanako", url: "https://example.com")

    private func model(_ vault: Vault) -> SaveLoginViewModel { SaveLoginViewModel(backend: Backend(result: .unlocked(vault))) }

    func testNothingIsWrittenUntilTheUserApprovesANewLogin() async {
        let vault = Vault()
        vault.plan = .new(new)
        let m = model(vault)
        await m.prepare(request)
        XCTAssertEqual(m.state, .confirm(.new(new)))
        XCTAssertTrue(vault.savedNew.isEmpty, "確認を出しただけでは書かない")
        XCTAssertTrue(m.saveNew())
        XCTAssertEqual(vault.savedNew, [request])
        XCTAssertEqual(vault.closed, 1, "保存したら鍵を閉じる")
    }

    func testUpdateSendsOnlyTheOfferedTargetAndTheNewPassword() async {
        let vault = Vault()
        vault.plan = .update(target)
        let m = model(vault)
        await m.prepare(request)
        XCTAssertFalse(m.saveNew(), "更新の計画では、新規の保存はしない")
        let other = SaveLoginTargetModel(recordId: "v/other", name: "Other", username: "x", url: "")
        XCTAssertFalse(m.update(other), "Kotlin が挙げていない相手は更新しない")
        XCTAssertTrue(vault.updates.isEmpty)
        XCTAssertTrue(m.update(target))
        XCTAssertEqual(vault.updates.map(\.recordId), ["v/i"])
        XCTAssertEqual(vault.updates.map(\.password), ["new-secret"])
    }

    func testChooseAllowsEitherAnUpdateOrANewLogin() async {
        let second = SaveLoginTargetModel(recordId: "v/2", name: "Example 2", username: "hanako", url: "https://login.example.com")
        let vault = Vault()
        vault.plan = .choose(asNew: new, targets: [target, second])
        let m = model(vault)
        await m.prepare(request)
        XCTAssertTrue(m.update(second))
        XCTAssertEqual(vault.updates.map(\.recordId), ["v/2"])

        let vault2 = Vault()
        vault2.plan = .choose(asNew: new, targets: [target])
        let m2 = model(vault2)
        await m2.prepare(request)
        XCTAssertTrue(m2.saveNew())
        XCTAssertEqual(vault2.savedNew.count, 1)
    }

    func testAlreadySavedInvalidAndUnavailablePlansWriteNothingAndCloseTheKeys() async {
        for (plan, expected) in [(SaveLoginPlanModel.alreadySaved, SaveLoginViewModel.State.alreadySaved), (.invalid, .invalid), (.unavailable, .needsApp)] {
            let vault = Vault()
            vault.plan = plan
            let m = model(vault)
            await m.prepare(request)
            XCTAssertEqual(m.state, expected)
            XCTAssertFalse(m.saveNew())
            XCTAssertFalse(m.update(target))
            XCTAssertTrue(vault.savedNew.isEmpty && vault.updates.isEmpty)
            XCTAssertEqual(vault.closed, 1)
        }
    }

    func testFailedSaveIsReportedAndNotTreatedAsSaved() async {
        let vault = Vault()
        vault.plan = .new(new)
        vault.result = .failed
        let m = model(vault)
        await m.prepare(request)
        XCTAssertFalse(m.saveNew())
        XCTAssertEqual(m.state, .failed)

        let vault2 = Vault()
        vault2.plan = .new(new)
        vault2.result = .unavailable
        let m2 = model(vault2)
        await m2.prepare(request)
        XCTAssertFalse(m2.saveNew())
        XCTAssertEqual(m2.state, .needsApp)
    }

    func testWithoutBiometricsNothingIsPlanned() async {
        let needsApp = SaveLoginViewModel(backend: Backend(result: .needsApp))
        await needsApp.prepare(request)
        XCTAssertEqual(needsApp.state, .needsApp)
        let cancelled = SaveLoginViewModel(backend: Backend(result: .cancelled))
        await cancelled.prepare(request)
        XCTAssertEqual(cancelled.state, .retry)
        XCTAssertFalse(cancelled.saveNew())
    }
}
