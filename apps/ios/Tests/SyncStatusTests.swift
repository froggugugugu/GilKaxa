import GkxApp
import XCTest
@testable import GilKaxa

final class SyncStatusTests: XCTestCase {
    private func info(
        _ kind: SyncStatusKind, last: Int64? = nil, rejected: Int32 = 0, deferred: Int32 = 0, rollback: String? = nil,
        target: UpdateTarget? = nil, serverProto: Int32 = 0, minProto: Int32 = 0, detail: String? = nil
    ) -> SyncStatusInfo {
        SyncStatusInfo(
            kind: kind, lastSyncedAtMillis: last.map { KotlinLong(value: $0) }, rejected: rejected, deferred: deferred,
            rollbackReason: rollback, updateTarget: target, serverProto: serverProto, minProto: minProto, detail: detail
        )
    }

    /// Kotlin の平坦な形(`SyncStatusInfo`)から全 case を写す(`toString()` の解析はしない)。
    func testMapsEveryKotlinStatus() {
        XCTAssertEqual(SyncState(kotlin: info(.neverSynced)), .neverSynced)
        XCTAssertEqual(SyncState(kotlin: info(.syncing)), .syncing)
        XCTAssertEqual(SyncState(kotlin: info(.idle, last: 1_700_000_000_000)), .idle(lastSyncedAt: Date(timeIntervalSince1970: 1_700_000_000)))
        XCTAssertEqual(SyncState(kotlin: info(.incomplete, last: 1000, rejected: 2, deferred: 1)), .incomplete(lastSyncedAt: Date(timeIntervalSince1970: 1), rejected: 2, deferred: 1))
        XCTAssertEqual(SyncState(kotlin: info(.offline, detail: "network, timeout")), .offline(reason: "network, timeout"))
        XCTAssertEqual(SyncState(kotlin: info(.awaitingApproval)), .awaitingApproval)
        XCTAssertEqual(SyncState(kotlin: info(.memberDisabled)), .memberDisabled)
        XCTAssertEqual(SyncState(kotlin: info(.updateRequired, target: .server, serverProto: 3, minProto: 1)), .updateRequired(serverIsTooOld: true, serverProto: 3, minProto: 1))
        XCTAssertEqual(SyncState(kotlin: info(.updateRequired, target: .app, serverProto: 3, minProto: 2)), .updateRequired(serverIsTooOld: false, serverProto: 3, minProto: 2))
        XCTAssertEqual(SyncState(kotlin: info(.tlsPinMismatch)), .tlsPinMismatch)
        XCTAssertEqual(SyncState(kotlin: info(.authFailed, detail: "bad_sig")), .authFailed(code: "bad_sig"))
        for k in RollbackKind.allCases {
            XCTAssertEqual(SyncState(kotlin: info(.rollbackSuspected, rollback: k.rawValue, detail: "a, b")), .rollbackSuspected(kind: k, reason: "a, b"))
        }
        XCTAssertEqual(SyncState(kotlin: info(.rollbackSuspected, rollback: "unknown", detail: "x")), .rollbackSuspected(kind: .headSeqRegress, reason: "x"))
        XCTAssertEqual(SyncState(kotlin: info(.restorePending)), .restorePending)
        XCTAssertEqual(SyncState(kotlin: info(.failed, detail: "boom")), .failed(message: "boom"))
        // 欠けた値は「同期済み」と出さない
        XCTAssertEqual(SyncState(kotlin: info(.idle)), .failed(message: "missing_last_synced"))
    }

    /// 復元の確認待ちのとき、管理者にだけ宣言の画面へのリンクを出す。
    func testRestoreDeclarationLinkOnlyForAdminWhenRestorePending() {
        XCTAssertTrue(SyncStatusDetailContent.showsRestoreDeclarationLink(state: .restorePending, isAdmin: true))
        XCTAssertFalse(SyncStatusDetailContent.showsRestoreDeclarationLink(state: .restorePending, isAdmin: false))
        XCTAssertFalse(SyncStatusDetailContent.showsRestoreDeclarationLink(state: .idle(lastSyncedAt: Date()), isAdmin: true))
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
