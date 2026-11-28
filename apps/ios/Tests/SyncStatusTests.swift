import XCTest
@testable import GilKaxa

final class SyncStatusTests: XCTestCase {
    func testParserCoversKotlinStatuses() {
        XCTAssertEqual(SyncStatusParser.parse("NeverSynced"), .neverSynced)
        XCTAssertEqual(SyncStatusParser.parse("Syncing"), .syncing)
        XCTAssertEqual(SyncStatusParser.parse("Idle(lastSyncedAtMillis=1700000000000)"), .idle(lastSyncedAt: Date(timeIntervalSince1970: 1_700_000_000)))
        XCTAssertEqual(SyncStatusParser.parse("Incomplete(lastSyncedAtMillis=1000, rejected=2, deferred=1)"), .incomplete(lastSyncedAt: Date(timeIntervalSince1970: 1), rejected: 2, deferred: 1))
        XCTAssertEqual(SyncStatusParser.parse("Offline(reason=network, timeout)"), .offline(reason: "network, timeout"))
        XCTAssertEqual(SyncStatusParser.parse("AwaitingApproval"), .awaitingApproval)
        XCTAssertEqual(SyncStatusParser.parse("MemberDisabled"), .memberDisabled)
        XCTAssertEqual(SyncStatusParser.parse("UpdateRequired(kind=SERVER, serverProto=3, minProto=1)"), .updateRequired(serverIsTooOld: true, serverProto: 3, minProto: 1))
        XCTAssertEqual(SyncStatusParser.parse("UpdateRequired(kind=APP, serverProto=3, minProto=2)"), .updateRequired(serverIsTooOld: false, serverProto: 3, minProto: 2))
        XCTAssertEqual(SyncStatusParser.parse("TlsPinMismatch"), .tlsPinMismatch)
        XCTAssertEqual(SyncStatusParser.parse("AuthFailed(code=bad_sig)"), .authFailed(code: "bad_sig"))
        XCTAssertEqual(SyncStatusParser.parse("RollbackSuspected(reason=a, b, kind=BAD_SIGNATURE)"), .rollbackSuspected(kind: .badSignature, reason: "a, b"))
        XCTAssertEqual(SyncStatusParser.parse("RestorePending"), .restorePending)
        XCTAssertEqual(SyncStatusParser.parse("Failed(message=boom)"), .failed(message: "boom"))
        XCTAssertEqual(SyncStatusParser.parse("???"), .failed(message: "unknown_status"))
    }

    func testMessages() {
        let off = SyncPresentation.make(.offline(reason: "x"))
        XCTAssertTrue(off.message.contains("オフラインでも使えます"))
        XCTAssertTrue(off.barText.contains("オフラインでも使えます"))
        XCTAssertEqual(SyncPresentation.make(.updateRequired(serverIsTooOld: true, serverProto: 2, minProto: 1)).title, "サーバーの更新が必要です")
        XCTAssertEqual(SyncPresentation.make(.updateRequired(serverIsTooOld: true, serverProto: 2, minProto: 1)).barText, "サーバーの更新が必要")
        XCTAssertEqual(SyncPresentation.make(.updateRequired(serverIsTooOld: false, serverProto: 2, minProto: 2)).title, "アプリの更新が必要です")
        var titles = Set<String>()
        let states: [SyncState] = [.neverSynced, .syncing, .idle(lastSyncedAt: Date()), .incomplete(lastSyncedAt: Date(), rejected: 1, deferred: 0), .offline(reason: ""),
            .awaitingApproval, .memberDisabled, .tlsPinMismatch, .authFailed(code: "c"), .restorePending, .failed(message: "")]
        for s in states { titles.insert(SyncPresentation.make(s).title) }
        XCTAssertEqual(titles.count, states.count, "状態ごとに文言が違う")
        let reasons = Set(RollbackKind.allCases.map { SyncPresentation.rollbackMessage($0) })
        XCTAssertEqual(reasons.count, RollbackKind.allCases.count, "理由の種類ごとに文言が違う")
        XCTAssertFalse(SyncPresentation.make(.tlsPinMismatch).canSyncNow)
    }
}
