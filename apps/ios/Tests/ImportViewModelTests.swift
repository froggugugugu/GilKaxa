import AuthenticationServices
import GkxApp
import XCTest
@testable import GilKaxa

@MainActor
private final class MockGateway: ImportGateway {
    var planResult: Result<ImportPreview, ImportError> = .success(ImportPreview(importCount: 2))
    var applyResult: Result<Int, ImportError> = .success(2)
    var planned: [ImportBatch] = []
    var applied = 0
    func plan(_ batch: ImportBatch) -> Result<ImportPreview, ImportError> { planned.append(batch); return planResult }
    func apply() -> Result<Int, ImportError> { applied += 1; return applyResult }
}

private struct FixedSource: ImportSource {
    var batch: ImportBatch? = ImportBatch(sourceName: "テスト", items: [], diagnostics: ["d"])
    struct Boom: Error {}
    func load() async throws -> ImportBatch {
        guard let batch else { throw Boom() }
        return batch
    }
}

/// 取り込みの確認画面(T113)。承認するまで書かない。値はすべて合成。
@MainActor
final class ImportViewModelTests: XCTestCase {
    func testLoadsThenWaitsForApproval() async {
        let g = MockGateway()
        let m = ImportViewModel(source: FixedSource(), gateway: g)
        XCTAssertEqual(m.state, .loading)
        await m.start()
        XCTAssertEqual(m.state, .confirm(ImportPreview(importCount: 2)))
        XCTAssertEqual(m.diagnostics, ["d"])
        XCTAssertEqual(g.applied, 0, "確認を出しただけでは書かない")
        await m.start()
        XCTAssertEqual(g.planned.count, 1, "受け取りは 1 回だけ")
        m.approve()
        XCTAssertEqual(m.state, .done(count: 2))
        m.approve()
        XCTAssertEqual(g.applied, 1, "承認は 1 回だけ効く")
    }

    func testFailuresAreShownAndNothingIsWritten() async {
        let g = MockGateway()
        let unreadable = ImportViewModel(source: FixedSource(batch: nil), gateway: g)
        await unreadable.start()
        guard case .failed = unreadable.state else { return XCTFail("受け取れないときは失敗") }
        unreadable.approve()
        XCTAssertEqual(g.applied, 0)

        g.planResult = .failure(.tooLarge)
        let tooLarge = ImportViewModel(source: FixedSource(), gateway: g)
        await tooLarge.start()
        XCTAssertEqual(tooLarge.state, .failed(ImportError.tooLarge.message))

        g.planResult = .success(ImportPreview(importCount: 1))
        g.applyResult = .failure(.locked)
        let locked = ImportViewModel(source: FixedSource(), gateway: g)
        await locked.start()
        locked.approve()
        XCTAssertEqual(locked.state, .failed(ImportError.locked.message))
    }

    func testCoordinatorHoldsTheRequestUntilItIsShown() {
        let c = ImportCoordinator()
        XCTAssertNil(c.pending)
        c.receive(FixedSource())
        XCTAssertNotNil(c.pending)
    }

    /// iOS の受け渡しの型 → 中立モデル → 計画(Kotlin)。秘密鍵は Kotlin へ渡らず、パスキーは再登録の案内になる。
    func testCredentialExchangeTypesMapToTheNeutralModel() throws {
        guard #available(iOS 26.4, *) else { throw XCTSkip("テストで使う初期化子が iOS 26.4 以降") }
        func field(_ v: String) -> ASImportableEditableField { ASImportableEditableField(id: nil, fieldType: .string, value: v) }
        let scope = ASImportableCredentialScope(urls: [URL(string: "https://bank.example/login")!])
        let secret = Data("12345678901234567890123456789012".utf8) // RFC 6238 付録 B(SHA-256)の秘密
        let items = [
            ASImportableItem(id: Data([1]), created: Date(timeIntervalSince1970: 10), lastModified: Date(timeIntervalSince1970: 300), title: "銀行", scope: scope, credentials: [
                .basicAuthentication(.init(userName: field("hanako"), password: field("pw"))),
                .totp(.init(secret: secret, period: 30, digits: 6, userName: nil, algorithm: .sha256, issuer: nil)),
                .note(.init(content: field("メモ"))),
                .passkey(.init(credentialID: Data([9]), relyingPartyIdentifier: "bank.example", userName: "hanako", userDisplayName: "花子", userHandle: Data([8]), key: Data([0x30, 1, 2]), fido2Extensions: nil)),
            ], tags: []),
            ASImportableItem(id: Data([2]), created: Date(timeIntervalSince1970: 10), lastModified: Date(timeIntervalSince1970: 20), title: "カード", credentials: [
                .creditCard(.init(number: field("4111 1111 1111 1111"), fullName: field("TARO"), cardType: nil, verificationNumber: field("123"), pin: nil, expiryDate: field("2031-07"), validFrom: nil)),
            ], tags: []),
            ASImportableItem(id: Data([3]), created: Date(timeIntervalSince1970: 10), lastModified: Date(timeIntervalSince1970: 20), title: "自宅", credentials: [
                .wifi(.init(ssid: field("home"), networkSecurityType: nil, passphrase: field("x"), hidden: nil)),
            ], tags: []),
        ]
        let data = ASExportedCredentialData(
            accounts: [ASImportableAccount(id: Data([7]), userName: "u", email: "", collections: [], items: items)],
            formatVersion: .v1, exporterRelyingPartyIdentifier: "exporter.example", exporterDisplayName: "書き出し元", timestamp: Date()
        )
        let batch = CredentialExchangeMapper.batch(from: data)
        XCTAssertEqual(batch.sourceName, "書き出し元")
        XCTAssertEqual(batch.items.count, 3)
        XCTAssertEqual(batch.items[0].modifiedAt?.int64Value, 300)
        XCTAssertFalse(batch.diagnostics.joined().contains("pw"), "形の記録に秘密を入れない")
        XCTAssertTrue(batch.diagnostics.contains { $0.contains("passkey key: len=3 head=30") }, "\(batch.diagnostics)")

        let planned = try XCTUnwrap(ImportPlanner.shared.plan(input: batch.items) as? ImportPlanResultPlanned).plan
        let s = planned.summary()
        XCTAssertEqual(s.importCount, 2)
        XCTAssertEqual(s.passkeyLabels, ["bank.example / hanako"])
        XCTAssertEqual(s.unsupportedKinds, ["wifi"])
        let forms = ItemForm.companion.ofPlan(plan: planned)
        XCTAssertEqual(forms.first?.username, "hanako")
        XCTAssertEqual(forms.first?.url, "https://bank.example/login")
        XCTAssertEqual(forms.first?.notes, "メモ")
        XCTAssertEqual(forms.first?.totpCode(unixSeconds: 59)?.code, "119246") // 8 桁 46119246 の下 6 桁
        XCTAssertEqual(forms.last?.cardNumber, "4111111111111111")
        XCTAssertEqual(forms.last?.cardExpiry, "2031-07")
    }
}
