import XCTest
@testable import GilKaxa

// Chrome 拡張の受け口と承認(T212。ADR-023)。生体と保管庫はモック、ソケットは一時ディレクトリ(利用者の置き場に触れない)。

private final class StubVault: AutoFillVault {
    var list: [AutoFillCandidateModel] = []
    var values: [String: AutoFillValue] = [:]
    var askedSites: [[String]] = []
    var askedValues: [String] = []
    var closed = 0
    var lastSyncedAt: Date?
    func candidates(for sites: [String]) -> [AutoFillCandidateModel] { askedSites.append(sites); return list }
    func value(vaultId: String, itemId: String) -> AutoFillValue? { askedValues.append(vaultId + "/" + itemId); return values[vaultId + "/" + itemId] }
    func value(recordId: String) -> AutoFillValue? { askedValues.append(recordId); return values[recordId] }
    func oneTimeCode(vaultId: String, itemId: String) -> String? { nil }
    func oneTimeCode(recordId: String) -> String? { nil }
    func passkeyCandidates(relyingParty: String, allowed: [Data]) -> [PasskeyCandidateModel] { [] }
    func passkeyAssertion(recordId: String, request: PasskeyRequest) -> PasskeyAssertionValue? { nil }
    func registerPasskey(_ request: PasskeyRegistrationRequest) -> PasskeySaveResult { .failed }
    func planSaveLogin(_ request: SaveLoginRequestModel) -> SaveLoginPlanModel { .invalid }
    func saveNewLogin(_ request: SaveLoginRequestModel) -> SaveLoginResult { .failed }
    func saveLoginUpdate(recordId: String, password: String) -> SaveLoginResult { .failed }
    func close() { closed += 1 }
}

private final class StubBackend: AutoFillBackend {
    var results: [AutoFillUnlockResult]
    var calls = 0
    /// 生体の画面が出ているあいだ(`unlock` が返るまで)を作る。
    var gate: CheckedContinuation<Void, Never>?
    var holds = false
    var cancels = 0
    func cancel() { cancels += 1 }
    init(_ results: AutoFillUnlockResult...) { self.results = results }
    func unlock() async -> AutoFillUnlockResult {
        calls += 1
        if holds { await withCheckedContinuation { gate = $0 } }
        return results.count > 1 ? results.removeFirst() : results[0]
    }
}

@MainActor
private final class StubPresenter: BridgePanelPresenting {
    var shown: [BridgeApprovalModel] = []
    var closes = 0
    var current: BridgeApprovalModel?
    func show(_ model: BridgeApprovalModel) { shown.append(model); current = model }
    func close() { closes += 1; current = nil }
}

private func candidate(_ item: String, name: String, user: String, matches: Bool = true) -> AutoFillCandidateModel {
    AutoFillCandidateModel(vaultId: "v1", itemId: item, name: name, username: user, url: "https://login.example.com", matchesSite: matches)
}

private func json(_ data: Data) -> NSDictionary? {
    (try? JSONSerialization.jsonObject(with: data)) as? NSDictionary
}

@MainActor
private func until(_ what: String = "", file: StaticString = #filePath, line: UInt = #line, _ condition: () -> Bool) async {
    for _ in 0..<400 {
        if condition() { return }
        try? await Task.sleep(nanoseconds: 5_000_000)
    }
    XCTFail("待っても成り立たない: \(what)", file: file, line: line)
}

// MARK: - メッセージの形(契約の例を読む)

final class BridgeMessagesTests: XCTestCase {
    private static func examples(prefix: String) throws -> [String] {
        let dir = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("protocol/native-messaging/examples")
        return try FileManager.default.contentsOfDirectory(atPath: dir.path).filter { $0.hasPrefix(prefix) && $0.hasSuffix(".json") }.sorted()
    }

    func testEveryValidRequestExampleIsAccepted() throws {
        let names = try Self.examples(prefix: "valid-request-")
        XCTAssertGreaterThanOrEqual(names.count, 3)
        for name in names {
            let body = try NativeHostTests.example(name)
            let expected = try XCTUnwrap(json(body))
            guard case .fill(let request) = BridgeMessages.parse(body) else { XCTFail(name); continue }
            XCTAssertEqual(request.requestId, expected["requestId"] as? String, name)
            XCTAssertEqual(request.origin, expected["origin"] as? String, name)
        }
    }

    func testEveryInvalidRequestExampleIsRejected() throws {
        let names = try Self.examples(prefix: "invalid-request-")
        XCTAssertGreaterThanOrEqual(names.count, 9)
        for name in names {
            let body = try NativeHostTests.example(name)
            if name == "invalid-request-too-large.json" {
                // 大きすぎる本体は、読む前に受け口(と中継ヘルパー)が断る
                XCTAssertGreaterThan(body.count, BridgeWire.maxRequestBytes)
                continue
            }
            guard case .rejected(let answer) = BridgeMessages.parse(body) else { XCTFail("受け付けた: \(name)"); continue }
            let reply = try XCTUnwrap(json(answer), name)
            XCTAssertEqual(reply["type"] as? String, "error", name)
            let expectedCode = name == "invalid-request-unknown-version.json" ? "unsupported_version" : "invalid_request"
            XCTAssertEqual(reply["code"] as? String, expectedCode, name)
            XCTAssertNil(reply["username"], name)
            XCTAssertNil(reply["password"], name)
        }
    }

    func testUnknownVersionIsEchoedWithTheRequestId() throws {
        let answer = BridgeMessages.parse(try NativeHostTests.example("invalid-request-unknown-version.json"))
        guard case .rejected(let data) = answer else { return XCTFail() }
        XCTAssertEqual(json(data), ["version": 2, "type": "error", "code": "unsupported_version", "requestId": "0f8b4c1e-2a7d-4e5b-9c3a-6d1f0b2a4c8e"])
        // 整数でない版は 1 で返す
        for raw in [#"{"version":"1","type":"fill"}"#, #"{"version":true,"type":"fill"}"#, #"{"version":1.5,"type":"fill"}"#, #"{"type":"fill"}"#] {
            guard case .rejected(let other) = BridgeMessages.parse(Data(raw.utf8)) else { XCTFail(raw); continue }
            XCTAssertEqual(json(other), ["version": 1, "type": "error", "code": "unsupported_version"], raw)
        }
    }

    func testThingsThatAreNotRequestsAreRejected() throws {
        var bodies = [Data(), Data("[]".utf8), Data("null".utf8), Data("{".utf8), Data([0xff, 0xfe])]
        // 応答の形のものを要求として受け付けない
        for name in try Self.examples(prefix: "valid-response-") { bodies.append(try NativeHostTests.example(name)) }
        // 改行で式の末尾をすり抜けない・大文字・末尾の `/`・長すぎる origin
        let id = "0f8b4c1e-2a7d-4e5b-9c3a-6d1f0b2a4c8e"
        for origin in ["https://example.com\n", "https://example.com\r", "https://example.com\u{2028}", "https://example.com\u{2029}", "https://example.com\u{85}", "\nhttps://example.com", "https://example.com\nhttps://evil.example", "https://Example.com", "https://example.com/", "file:///etc/passwd", "https://" + String(repeating: "a", count: 300)] {
            bodies.append(try JSONSerialization.data(withJSONObject: ["version": 1, "type": "fill", "requestId": id, "origin": origin]))
        }
        for suffix in ["\n", "\u{2028}", "\u{85}"] {
            bodies.append(try JSONSerialization.data(withJSONObject: ["version": 1, "type": "fill", "requestId": id + suffix, "origin": "https://example.com"]))
        }
        for body in bodies {
            guard case .rejected(let answer) = BridgeMessages.parse(body) else { XCTFail(String(decoding: body, as: UTF8.self)); continue }
            XCTAssertEqual(json(answer)?["code"] as? String, "invalid_request")
        }
    }

    func testResponsesMatchTheContractExamples() throws {
        let request = BridgeRequest(requestId: "0f8b4c1e-2a7d-4e5b-9c3a-6d1f0b2a4c8e", origin: "https://login.example.com")
        let credential = try XCTUnwrap(BridgeMessages.credential(for: request, username: "taro@example.com", password: "synthetic-password"))
        XCTAssertEqual(json(credential), json(try NativeHostTests.example("valid-response-credential.json")))
        XCTAssertLessThanOrEqual(credential.count, BridgeWire.maxResponseBytes)
        for (code, name) in [(BridgeErrorCode.cancelled, "cancelled"), (.noMatch, "no-match"), (.notReady, "not-ready"), (.busy, "busy")] {
            let example = try XCTUnwrap(json(try NativeHostTests.example("valid-response-error-\(name).json")))
            let exampleRequest = BridgeRequest(requestId: try XCTUnwrap(example["requestId"] as? String), origin: request.origin)
            XCTAssertEqual(json(BridgeMessages.error(code, for: exampleRequest)), example, name)
        }
        guard case .rejected(let invalid) = BridgeMessages.parse(Data("{}".utf8).dropLast()) else { return XCTFail() }
        XCTAssertEqual(json(invalid), json(try NativeHostTests.example("valid-response-error-invalid-request.json")))
    }

    func testPatternsAndLimitsAreTheOnesInTheSchema() throws {
        let url = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("protocol/native-messaging/messages.schema.json")
        let schema = try XCTUnwrap(json(try Data(contentsOf: url)))
        let defs = try XCTUnwrap(schema["$defs"] as? [String: [String: Any]])
        XCTAssertEqual(defs["requestId"]?["pattern"] as? String, BridgeMessages.requestIdPattern)
        XCTAssertEqual(defs["origin"]?["pattern"] as? String, BridgeMessages.originPattern)
        XCTAssertEqual(defs["origin"]?["maxLength"] as? Int, BridgeMessages.maxOriginLength)
        XCTAssertEqual(defs["version"]?["const"] as? Int, BridgeMessages.version)
        let credential = try XCTUnwrap(defs["credential"]?["properties"] as? [String: [String: Any]])
        XCTAssertEqual(credential["username"]?["maxLength"] as? Int, BridgeMessages.maxFieldLength)
        XCTAssertEqual(credential["password"]?["maxLength"] as? Int, BridgeMessages.maxFieldLength)
        XCTAssertEqual(Set(try XCTUnwrap(defs["fill"]?["required"] as? [String])), ["version", "type", "requestId", "origin"])
        let codes = Set(try XCTUnwrap(defs["requestError"]?["properties"] as? [String: [String: Any]])["code"]?["enum"] as? [String] ?? [])
        XCTAssertEqual(codes, ["cancelled", "no_match", "not_ready", "busy"])
    }

    func testPatternMustMatchTheWholeString() {
        XCTAssertTrue(BridgeMessages.matches("https://example.com", BridgeMessages.originPattern))
        for tail in ["\n", "\r", "\r\n", "\u{2028}", "\u{2029}", "\u{85}", "\u{0B}", "\u{0C}"] {
            XCTAssertFalse(BridgeMessages.matches("https://example.com" + tail, BridgeMessages.originPattern), "末尾の行の区切り \(Array(tail.unicodeScalars))")
        }
    }

    func testHostShownToTheUserIsCutFromTheValidatedOriginAsIs() {
        func host(_ origin: String) -> String { BridgeRequest(requestId: "", origin: origin).host }
        XCTAssertEqual(host("https://login.example.com"), "login.example.com")
        XCTAssertEqual(host("https://login.example.com:8443"), "login.example.com")
        XCTAssertEqual(host("http://localhost:3000"), "localhost")
        XCTAssertEqual(host("https://[::1]:8443"), "[::1]")
        XCTAssertEqual(host("https://[2001:db8::1]"), "[2001:db8::1]")
        // 国際化ドメインは punycode のまま(見た目の似た文字に戻さない)
        XCTAssertEqual(host("https://xn--pple-43d.com"), "xn--pple-43d.com")
        XCTAssertEqual(host("https://xn--eckwd4c7c.xn--zckzah:443"), "xn--eckwd4c7c.xn--zckzah")
    }

    func testFieldsOverTheContractLimitAreNotSent() {
        let request = BridgeRequest(requestId: "0f8b4c1e-2a7d-4e5b-9c3a-6d1f0b2a4c8e", origin: "https://login.example.com")
        let limit = String(repeating: "あ", count: 4096)
        let atLimit = BridgeMessages.credential(for: request, username: limit, password: limit)
        XCTAssertNotNil(atLimit)
        XCTAssertLessThanOrEqual(atLimit?.count ?? .max, BridgeWire.maxResponseBytes)
        XCTAssertNil(BridgeMessages.credential(for: request, username: "a", password: limit + "a"))
        XCTAssertNil(BridgeMessages.credential(for: request, username: limit + "a", password: "a"))
    }
}

// MARK: - 承認(受け入れ条件)

@MainActor
final class BridgeCoordinatorTests: XCTestCase {
    private let requestId = "0f8b4c1e-2a7d-4e5b-9c3a-6d1f0b2a4c8e"
    private var presenter: StubPresenter!
    private var clock = Date(timeIntervalSince1970: 1_800_000_000)
    private var answers: [NSDictionary] = []

    override func setUp() async throws {
        presenter = StubPresenter()
        answers = []
    }

    private func fill(origin: String = "https://login.example.com", id: String? = nil) -> Data {
        try! JSONSerialization.data(withJSONObject: ["version": 1, "type": "fill", "requestId": id ?? requestId, "origin": origin])
    }

    private func coordinator(_ backend: StubBackend, timeout: TimeInterval = 120) -> BridgeCoordinator {
        BridgeCoordinator(backend: { _ in backend }, presenter: presenter, timeout: timeout, cooldown: 3, now: { [unowned self] in self.clock })
    }

    /// 要求を送る。戻り値(切断の通知)を使うときは `sendKeepingDisconnect` を使う
    /// (関数を返す関数は、`@discardableResult` を付けても、古い Swift では捨てるとエラーになる)。
    private func send(_ c: BridgeCoordinator, _ body: Data) {
        _ = sendKeepingDisconnect(c, body)
    }

    private func sendKeepingDisconnect(_ c: BridgeCoordinator, _ body: Data) -> () -> Void {
        c.receive(body) { [unowned self] data in self.answers.append(json(data) ?? [:]) }
    }

    func testApprovingReturnsOnlyTheChosenLogin() async throws {
        let vault = StubVault()
        vault.list = [candidate("a", name: "銀行", user: "taro"), candidate("b", name: "銀行(家族)", user: "hanako"), candidate("z", name: "別のサイト", user: "x", matches: false)]
        vault.values = ["v1/a": AutoFillValue(username: "taro", password: "pw-a"), "v1/b": AutoFillValue(username: "hanako", password: "pw-b"), "v1/z": AutoFillValue(username: "x", password: "pw-z")]
        let c = coordinator(StubBackend(.unlocked(vault)))
        send(c, fill())
        XCTAssertEqual(presenter.shown.count, 1, "パネルを出す")
        let model = try XCTUnwrap(presenter.current)
        XCTAssertEqual(model.host, "login.example.com")
        XCTAssertEqual(model.state, .unlocking, "生体が通るまで候補を出さない")
        XCTAssertEqual(model.candidates, [])
        await until("候補") { model.state == .choose }
        XCTAssertEqual(vault.askedSites, [["https://login.example.com"]], "照合は Kotlin に origin を渡して任せる")
        XCTAssertEqual(model.candidates.map(\.itemId), ["a", "b"], "この origin に合う候補だけ")
        XCTAssertEqual(answers, [], "選ぶまで何も返さない")
        XCTAssertEqual(vault.askedValues, [], "選ぶまで値を取り出さない")

        model.select(model.candidates[1])
        XCTAssertEqual(answers, [["version": 1, "type": "credential", "requestId": requestId, "origin": "https://login.example.com", "username": "hanako", "password": "pw-b"]])
        XCTAssertEqual(vault.askedValues, ["v1/b"], "取り出すのは選んだ 1 件だけ")
        XCTAssertEqual(vault.closed, 1, "終わったら閉じる(鍵をゼロ化)")
        XCTAssertNil(presenter.current, "パネルを閉じる")
        // 終わった後の操作では、何も起きない
        model.select(model.candidates.first ?? candidate("a", name: "", user: ""))
        model.cancel()
        XCTAssertEqual(answers.count, 1)
    }

    func testACandidateThatWasNotOfferedCannotBeSelected() async throws {
        let vault = StubVault()
        vault.list = [candidate("a", name: "銀行", user: "taro"), candidate("z", name: "別のサイト", user: "x", matches: false)]
        vault.values = ["v1/z": AutoFillValue(username: "x", password: "pw-z")]
        let c = coordinator(StubBackend(.unlocked(vault)))
        send(c, fill())
        let model = try XCTUnwrap(presenter.current)
        await until { model.state == .choose }
        model.select(vault.list[1])
        XCTAssertEqual(answers, [])
        XCTAssertEqual(vault.askedValues, [])
    }

    func testCancellingReturnsCancelled() async throws {
        let vault = StubVault()
        vault.list = [candidate("a", name: "銀行", user: "taro")]
        vault.values = ["v1/a": AutoFillValue(username: "taro", password: "pw-a")]
        let c = coordinator(StubBackend(.unlocked(vault)))
        send(c, fill())
        let model = try XCTUnwrap(presenter.current)
        await until { model.state == .choose }
        model.cancel()
        XCTAssertEqual(answers, [["version": 1, "type": "error", "requestId": requestId, "code": "cancelled"]])
        XCTAssertEqual(vault.askedValues, [])
        XCTAssertEqual(vault.closed, 1)
        XCTAssertNil(presenter.current)
    }

    func testNoLoginForTheOriginReturnsNoMatch() async throws {
        let vault = StubVault()
        vault.list = [candidate("z", name: "別のサイト", user: "x", matches: false)]
        vault.values = ["v1/z": AutoFillValue(username: "x", password: "pw-z")]
        let c = coordinator(StubBackend(.unlocked(vault)))
        send(c, fill())
        await until { !self.answers.isEmpty }
        XCTAssertEqual(answers, [["version": 1, "type": "error", "requestId": requestId, "code": "no_match"]])
        XCTAssertEqual(vault.askedValues, [])
        XCTAssertEqual(vault.closed, 1)
        XCTAssertNil(presenter.current)
    }

    func testSecondRequestWhileOneIsPendingGetsBusy() async throws {
        let vault = StubVault()
        vault.list = [candidate("a", name: "銀行", user: "taro")]
        vault.values = ["v1/a": AutoFillValue(username: "taro", password: "pw-a")]
        let backend = StubBackend(.unlocked(vault))
        let c = coordinator(backend)
        send(c, fill())
        let first = try XCTUnwrap(presenter.current)
        let second = "11111111-2222-4333-8444-555555555555"
        send(c, fill(origin: "https://other.example.com", id: second))
        XCTAssertEqual(answers, [["version": 1, "type": "error", "requestId": second, "code": "busy"]])
        XCTAssertEqual(presenter.shown.count, 1, "2 件目のパネルは出さない")
        // 1 件目はそのまま続く
        await until { first.state == .choose }
        first.select(first.candidates[0])
        XCTAssertEqual(answers.last?["type"] as? String, "credential")
        XCTAssertEqual(answers.last?["requestId"] as? String, requestId)
        XCTAssertEqual(backend.calls, 1)
    }

    func testBiometricFailureReturnsNoValue() async throws {
        let vault = StubVault()
        vault.list = [candidate("a", name: "銀行", user: "taro")]
        vault.values = ["v1/a": AutoFillValue(username: "taro", password: "pw-a")]
        let backend = StubBackend(.failed, .failed)
        let c = coordinator(backend)
        send(c, fill())
        let model = try XCTUnwrap(presenter.current)
        await until { model.state == .retry }
        XCTAssertEqual(model.candidates, [])
        model.select(vault.list[0])
        XCTAssertEqual(answers, [], "生体が通っていないあいだは、何も返さない")
        await model.retry()
        XCTAssertEqual(model.state, .retry)
        XCTAssertEqual(backend.calls, 2)
        model.cancel() // 生体に失敗して閉じた
        XCTAssertEqual(answers, [["version": 1, "type": "error", "requestId": requestId, "code": "cancelled"]])
        XCTAssertEqual(vault.askedValues, [])
    }

    func testRetryAfterABiometricFailureCanStillSucceed() async throws {
        let vault = StubVault()
        vault.list = [candidate("a", name: "銀行", user: "taro")]
        vault.values = ["v1/a": AutoFillValue(username: "taro", password: "pw-a")]
        let c = coordinator(StubBackend(.failed, .unlocked(vault)))
        send(c, fill())
        let model = try XCTUnwrap(presenter.current)
        await until { model.state == .retry }
        await model.retry()
        XCTAssertEqual(model.state, .choose)
        model.select(model.candidates[0])
        XCTAssertEqual(answers.last?["password"] as? String, "pw-a")
    }

    func testCancellingTheBiometricPromptReturnsCancelledAndNotReadyWhenItCannotOpen() async throws {
        let c1 = coordinator(StubBackend(.cancelled))
        send(c1, fill())
        await until { !self.answers.isEmpty }
        XCTAssertEqual(answers, [["version": 1, "type": "error", "requestId": requestId, "code": "cancelled"]])

        answers = []
        let c2 = coordinator(StubBackend(.needsApp))
        send(c2, fill())
        await until { !self.answers.isEmpty }
        XCTAssertEqual(answers, [["version": 1, "type": "error", "requestId": requestId, "code": "not_ready"]])
        XCTAssertNil(presenter.current)
    }

    func testNoApprovalWithinTheTimeLimitReturnsCancelled() async throws {
        let vault = StubVault()
        vault.list = [candidate("a", name: "銀行", user: "taro")]
        let c = coordinator(StubBackend(.unlocked(vault)), timeout: 0.05)
        send(c, fill())
        await until { !self.answers.isEmpty }
        XCTAssertEqual(answers, [["version": 1, "type": "error", "requestId": requestId, "code": "cancelled"]])
        XCTAssertEqual(vault.closed, 1)
        XCTAssertNil(presenter.current)
    }

    func testRightAfterACancelTheNextRequestGetsBusyForAWhile() async throws {
        let vault = StubVault()
        vault.list = [candidate("a", name: "銀行", user: "taro")]
        vault.values = ["v1/a": AutoFillValue(username: "taro", password: "pw-a")]
        let c = coordinator(StubBackend(.unlocked(vault)))
        send(c, fill())
        let model = try XCTUnwrap(presenter.current)
        await until { model.state == .choose }
        model.cancel()
        clock += 2
        send(c, fill())
        XCTAssertEqual(answers.last?["code"] as? String, "busy")
        XCTAssertEqual(presenter.shown.count, 1)
        clock += 2 // 取り消しから 4 秒
        send(c, fill())
        XCTAssertEqual(presenter.shown.count, 2, "待ち時間が過ぎたら受け付ける")
        // 承認して終わった後は、待ち時間なしで次を受け付ける
        let next = try XCTUnwrap(presenter.current)
        await until { next.state == .choose }
        next.select(next.candidates[0])
        send(c, fill())
        XCTAssertEqual(presenter.shown.count, 3)
    }

    func testWhenTheExtensionDisconnectsThePanelClosesAndNothingIsReturned() async throws {
        let vault = StubVault()
        vault.list = [candidate("a", name: "銀行", user: "taro")]
        vault.values = ["v1/a": AutoFillValue(username: "taro", password: "pw-a")]
        let c = coordinator(StubBackend(.unlocked(vault)))
        let disconnected = sendKeepingDisconnect(c, fill())
        let model = try XCTUnwrap(presenter.current)
        await until { model.state == .choose }
        disconnected()
        XCTAssertNil(presenter.current)
        XCTAssertEqual(vault.closed, 1)
        model.select(vault.list[0])
        XCTAssertEqual(answers, [])
        XCTAssertEqual(vault.askedValues, [])
    }

    func testDisconnectDuringTheBiometricPromptClosesWhatGetsOpenedLater() async throws {
        let vault = StubVault()
        vault.list = [candidate("a", name: "銀行", user: "taro")]
        let backend = StubBackend(.unlocked(vault))
        backend.holds = true
        let c = coordinator(backend)
        let disconnected = sendKeepingDisconnect(c, fill())
        await until { backend.gate != nil }
        disconnected()
        backend.gate?.resume() // 切断の後で生体が通った
        await until { vault.closed == 1 }
        XCTAssertEqual(answers, [])
        XCTAssertEqual(vault.askedSites, [], "開いても候補を読まない")
    }

    func testEveryEndingWithdrawsTheBiometricPrompt() async throws {
        // 取り消し・切断・時間切れ・承認のどれで終わっても、OS の生体の確認を取り下げる(出たままにしない)
        let endings: [(String, (BridgeApprovalModel, () -> Void) -> Void)] = [
            ("取り消し", { model, _ in model.cancel() }),
            ("切断", { _, disconnected in disconnected() }),
        ]
        for (name, end) in endings {
            let vault = StubVault()
            vault.list = [candidate("a", name: "銀行", user: "taro")]
            let backend = StubBackend(.unlocked(vault))
            backend.holds = true // 生体の確認が出たまま
            let c = coordinator(backend)
            let disconnected = sendKeepingDisconnect(c, fill())
            let model = try XCTUnwrap(presenter.current)
            await until { backend.gate != nil }
            XCTAssertEqual(backend.cancels, 0, name)
            end(model, disconnected)
            XCTAssertEqual(backend.cancels, 1, name)
            backend.gate?.resume()
            await until { vault.closed == 1 }
            XCTAssertEqual(vault.askedSites, [], name)
            clock += 10
        }
        let vault = StubVault()
        vault.list = [candidate("a", name: "銀行", user: "taro")]
        let backend = StubBackend(.unlocked(vault))
        backend.holds = true
        let c = coordinator(backend, timeout: 0.05)
        send(c, fill())
        await until { backend.cancels == 1 } // 時間切れ
        backend.gate?.resume()
        await until { vault.closed == 1 }
    }

    func testScreenLockCancelsThePendingRequestAndDropsWhatWasOpened() async throws {
        let vault = StubVault()
        vault.list = [candidate("a", name: "銀行", user: "taro")]
        vault.values = ["v1/a": AutoFillValue(username: "taro", password: "pw-a")]
        let c = coordinator(StubBackend(.unlocked(vault)))
        let workspace = NotificationCenter(), distributed = NotificationCenter()
        let service = BridgeService()
        service.configure(start: { true }, stop: {}, cancelActive: { c.cancelActive() })
        service.watchLock(workspaceCenter: workspace, distributedCenter: distributed)
        defer { service.stop() }

        let all: [(NotificationCenter, Notification.Name)] =
            MacLockMonitor.workspaceLockNotifications.map { (workspace, $0) } + [(distributed, MacLockMonitor.screenIsLocked)]
        XCTAssertEqual(all.count, 4)
        for (center, name) in all {
            answers = []
            send(c, fill())
            let model = try XCTUnwrap(presenter.current, name.rawValue)
            await until { model.state == .choose }
            let closedBefore = vault.closed
            center.post(name: name, object: nil)
            XCTAssertEqual(answers, [["version": 1, "type": "error", "requestId": requestId, "code": "cancelled"]], name.rawValue)
            XCTAssertEqual(vault.closed, closedBefore + 1, "開いた保管庫を閉じる")
            XCTAssertEqual(model.candidates, [], "候補を捨てる")
            XCTAssertNil(presenter.current)
            model.select(vault.list[0])
            XCTAssertEqual(answers.count, 1)
            clock += 10
        }
        XCTAssertEqual(vault.askedValues, [])
        // 進行中の要求が無いときの通知では、何も起きない
        answers = []
        workspace.post(name: NSWorkspace.willSleepNotification, object: nil)
        XCTAssertEqual(answers, [])
    }

    func testAfterNoMatchOrNotReadyTheNextRequestGetsBusyBriefly() async throws {
        let empty = StubVault()
        for backend in [StubBackend(.unlocked(empty)), StubBackend(.needsApp)] {
            answers = []
            let shownBefore = presenter.shown.count
            let c = coordinator(backend)
            send(c, fill())
            await until { !self.answers.isEmpty }
            XCTAssertTrue(["no_match", "not_ready"].contains(answers[0]["code"] as? String ?? ""))
            clock += 0.5
            send(c, fill())
            XCTAssertEqual(answers.last?["code"] as? String, "busy", "すぐの次は受けない(パネルを出し続けさせない)")
            XCTAssertEqual(presenter.shown.count, shownBefore + 1)
            clock += 0.6 // 合わせて 1.1 秒
            send(c, fill())
            XCTAssertEqual(presenter.shown.count, shownBefore + 2, "短い待ち時間の後は受け付ける")
            await until { self.answers.count == 3 }
            clock += 10
        }
    }

    func testMalformedRequestsAreAnsweredWithoutAPanel() {
        let c = coordinator(StubBackend(.needsApp))
        send(c, Data("{}".utf8))
        send(c, try! JSONSerialization.data(withJSONObject: ["version": 2, "type": "fill", "requestId": requestId, "origin": "https://login.example.com"]))
        XCTAssertEqual(answers.map { $0["code"] as? String }, ["unsupported_version", "unsupported_version"])
        send(c, fill(origin: "https://login.example.com/path"))
        XCTAssertEqual(answers.last?["code"] as? String, "invalid_request")
        XCTAssertEqual(presenter.shown.count, 0)
    }
}

// MARK: - ソケットの受け口

final class BridgeListenerTests: XCTestCase {
    private var directory: URL!
    private var path: String { directory.appendingPathComponent("host.sock").path }
    private var listeners: [BridgeListener] = []

    override func setUpWithError() throws {
        signal(SIGPIPE, SIG_IGN)
        directory = URL(fileURLWithPath: "/tmp/gkx-bl-\(UUID().uuidString.prefix(8))", isDirectory: true)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
    }

    override func tearDownWithError() throws {
        listeners.forEach { $0.stop() }
        try? FileManager.default.removeItem(at: directory)
    }

    private func listen(allow: Bool = true, handler: @escaping BridgeListener.Handler) throws -> BridgeListener {
        let listener = BridgeListener(path: path, isAllowedPeer: { _ in allow }, handler: handler)
        XCTAssertTrue(listener.start())
        listeners.append(listener)
        return listener
    }

    /// つないで枠を送り、応答の枠(相手が何も返さずに閉じたら `.closed`)を受け取る。
    private func exchange(_ bytes: Data) throws -> BridgeWire.Frame {
        let fd = try XCTUnwrap(BridgeWire.connect(path: path))
        defer { close(fd) }
        var wait = timeval(tv_sec: 10, tv_usec: 0)
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &wait, socklen_t(MemoryLayout<timeval>.size))
        _ = bytes.withUnsafeBytes { write(fd, $0.baseAddress, $0.count) }
        return BridgeWire.readFrame(fd: fd, limit: 1 << 20)
    }

    func testSocketIsOwnerOnlyAndOneRequestGetsOneResponse() throws {
        var bodies: [Data] = []
        _ = try listen { body, respond in
            bodies.append(body)
            respond(Data("answer".utf8))
            return {}
        }
        let mode = try XCTUnwrap(FileManager.default.attributesOfItem(atPath: path)[.posixPermissions] as? NSNumber)
        XCTAssertEqual(mode.intValue & 0o777, 0o600)
        let request = try NativeHostTests.example("valid-request-fill.json")
        let frame = Task.detached { try self.exchange(BridgeWire.frame(request)) }
        let answer = try awaitValue(frame)
        XCTAssertEqual(answer, .body(Data("answer".utf8)))
        XCTAssertEqual(bodies, [request])
    }

    func testOversizedAndTruncatedRequestsAreClosedWithoutReachingTheApp() throws {
        var calls = 0
        _ = try listen { _, respond in calls += 1; respond(Data("x".utf8)); return {} }
        let tooLarge = try NativeHostTests.example("invalid-request-too-large.json")
        XCTAssertEqual(try awaitValue(Task.detached { try self.exchange(BridgeWire.frame(tooLarge)) }), .closed)
        let truncated = BridgeWire.frame(Data("{}".utf8)).dropLast(1)
        let fd = try XCTUnwrap(BridgeWire.connect(path: path))
        _ = truncated.withUnsafeBytes { write(fd, $0.baseAddress, $0.count) }
        shutdown(fd, SHUT_WR)
        XCTAssertEqual(BridgeWire.readFrame(fd: fd, limit: 1 << 20), .closed)
        close(fd)
        XCTAssertEqual(calls, 0)
    }

    func testAPeerThatIsNotOurHelperIsClosedBeforeAnythingIsRead() throws {
        var calls = 0
        _ = try listen(allow: false) { _, respond in calls += 1; respond(Data("x".utf8)); return {} }
        let request = try NativeHostTests.example("valid-request-fill.json")
        XCTAssertEqual(try awaitValue(Task.detached { try self.exchange(BridgeWire.frame(request)) }), .closed)
        XCTAssertEqual(calls, 0)
    }

    func testUnsignedBuildsTrustNoPeer() throws {
        // 署名なしのテストのホストには Team が無い。本番の確認は、誰も通さない側に倒れる
        try XCTSkipIf(BridgePeer.ownTeamIdentifier != nil, "署名した版では S-10 で確かめる")
        _ = try listen { _, _ in {} }
        let fd = try XCTUnwrap(BridgeWire.connect(path: path))
        defer { close(fd) }
        XCTAssertFalse(BridgePeer.isOurHelper(fd: fd))
        XCTAssertFalse(BridgePeer.isOurApp(fd: fd))
        XCTAssertEqual(BridgePeer.appIdentifier, "app.gilkaxa.ios")
        XCTAssertEqual(BridgePeer.helperIdentifier, "app.gilkaxa.ios.nativehost")
        XCTAssertTrue(BridgePeer.isPlainIdentifier("app.gilkaxa.ios.nativehost"))
        for bad in ["", "a\" or anchor apple", "a b", "あ", "a\nb"] { XCTAssertFalse(BridgePeer.isPlainIdentifier(bad), bad) }
    }

    func testWhenThePeerDisconnectsTheAppIsTold() throws {
        let told = expectation(description: "切断の知らせ")
        let received = expectation(description: "要求")
        _ = try listen { _, _ in
            received.fulfill()
            return { told.fulfill() }
        }
        let fd = try XCTUnwrap(BridgeWire.connect(path: path))
        BridgeWire.writeFrame(fd: fd, body: try NativeHostTests.example("valid-request-fill.json"))
        wait(for: [received], timeout: 5)
        close(fd)
        wait(for: [told], timeout: 5)
    }

    func testARequestThatTricklesInIsClosedAtTheDeadline() throws {
        let before = BridgeListener.requestTimeout
        BridgeListener.requestTimeout = 1
        defer { BridgeListener.requestTimeout = before }
        var calls = 0
        _ = try listen { _, respond in calls += 1; respond(Data("x".utf8)); return {} }
        let fd = try XCTUnwrap(BridgeWire.connect(path: path))
        defer { close(fd) }
        // 1 バイトずつ、期限より短い間隔で送り続ける(読み取りごとの時間切れには掛からない)
        let bytes = [UInt8](BridgeWire.frame(try NativeHostTests.example("valid-request-fill.json")))
        let started = Date()
        var closedByPeer = false
        for byte in bytes.prefix(12) {
            var b = byte
            if write(fd, &b, 1) != 1 { closedByPeer = true; break }
            usleep(300_000)
        }
        var wait = timeval(tv_sec: 2, tv_usec: 0)
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &wait, socklen_t(MemoryLayout<timeval>.size))
        var one: UInt8 = 0
        let got = read(fd, &one, 1)
        XCTAssertTrue(closedByPeer || got == 0, "期限で閉じられている")
        XCTAssertLessThan(Date().timeIntervalSince(started), 6)
        XCTAssertEqual(calls, 0)
    }

    func testStoppingRemovesTheSocketFile() throws {
        let listener = try listen { _, _ in {} }
        XCTAssertTrue(FileManager.default.fileExists(atPath: path))
        listener.stop()
        XCTAssertFalse(FileManager.default.fileExists(atPath: path))
        XCTAssertNil(BridgeWire.connect(path: path))
    }

    func testARunningListenerIsNotReplacedAndAStaleSocketIs() throws {
        let first = try listen { _, respond in respond(Data("first".utf8)); return {} }
        let second = BridgeListener(path: path, isAllowedPeer: { _ in true }) { _, respond in respond(Data("second".utf8)); return {} }
        XCTAssertFalse(second.start(), "動いている受け口を奪わない")
        XCTAssertEqual(try awaitValue(Task.detached { try self.exchange(BridgeWire.frame(Data("{}".utf8))) }), .body(Data("first".utf8)))
        // 前回の残り(だれも待ち受けていないソケットのファイル)は置き換える
        first.stop()
        var addr = try XCTUnwrap(BridgeWire.address(path: path))
        let stale = socket(AF_UNIX, SOCK_STREAM, 0)
        _ = withUnsafePointer(to: &addr) { $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { Darwin.bind(stale, $0, socklen_t(MemoryLayout<sockaddr_un>.size)) } }
        close(stale)
        XCTAssertTrue(FileManager.default.fileExists(atPath: path))
        XCTAssertTrue(second.start())
        listeners.append(second)
        XCTAssertEqual(try awaitValue(Task.detached { try self.exchange(BridgeWire.frame(Data("{}".utf8))) }), .body(Data("second".utf8)))
    }

    /// 実際の中継ヘルパー → 受け口 → 承認(モックの生体と保管庫)まで通す。返るのは選んだ 1 件だけ。
    @MainActor
    func testHelperToListenerToApprovalReturnsTheChosenLogin() async throws {
        final class AutoApprove: BridgePanelPresenting {
            func show(_ model: BridgeApprovalModel) {
                Task { @MainActor in
                    await until { model.state == .choose }
                    if let first = model.candidates.first { model.select(first) }
                }
            }
            func close() {}
        }
        let vault = StubVault()
        vault.list = [candidate("a", name: "銀行", user: "taro@example.com"), candidate("z", name: "別のサイト", user: "x", matches: false)]
        vault.values = ["v1/a": AutoFillValue(username: "taro@example.com", password: "synthetic-password"), "v1/z": AutoFillValue(username: "x", password: "other-password")]
        let coordinator = BridgeCoordinator(backend: { _ in StubBackend(.unlocked(vault)) }, presenter: AutoApprove())
        _ = try listen { body, respond in coordinator.receive(body, respond: respond) }

        let helper = Bundle.main.bundleURL.appendingPathComponent("Contents/Helpers/GilKaxaNativeHost.app/Contents/MacOS/GilKaxaNativeHost")
        let id = "abcdefghijklmnopabcdefghijklmnop"
        let process = Process()
        process.executableURL = helper
        process.arguments = ["chrome-extension://\(id)/"]
        process.environment = ["GKX_NATIVE_HOST_TEST_EXTENSION_ID": id, "GKX_NATIVE_HOST_TEST_SOCKET": path]
        let input = Pipe(), output = Pipe(), errors = Pipe()
        process.standardInput = input
        process.standardOutput = output
        process.standardError = errors
        try process.run()
        let watchdog = DispatchWorkItem { if process.isRunning { process.terminate() } }
        DispatchQueue.global().asyncAfter(deadline: .now() + 20, execute: watchdog)
        try input.fileHandleForWriting.write(contentsOf: BridgeWire.frame(try NativeHostTests.example("valid-request-fill.json")))
        let stdout = await Task.detached { output.fileHandleForReading.readDataToEndOfFile() }.value
        let stderr = errors.fileHandleForReading.readDataToEndOfFile()
        process.waitUntilExit()
        watchdog.cancel()
        try? input.fileHandleForWriting.close()

        XCTAssertEqual(process.terminationStatus, 0)
        XCTAssertGreaterThan(stdout.count, 4)
        XCTAssertEqual(json(stdout.dropFirst(4)), json(try NativeHostTests.example("valid-response-credential.json")))
        XCTAssertEqual(stdout, BridgeWire.frame(Data(stdout.dropFirst(4))))
        XCTAssertFalse(String(decoding: stdout, as: UTF8.self).contains("other-password"))
        XCTAssertEqual(stderr, Data(), "値をログに出さない")
        XCTAssertEqual(vault.askedValues, ["v1/a"])
        XCTAssertEqual(vault.closed, 1)
    }

    /// 別スレッドの結果を、メインの実行ループを回しながら待つ(受け口はメインスレッドで処理する)。
    private func awaitValue<T: Sendable>(_ task: Task<T, Error>, timeout: TimeInterval = 15) throws -> T {
        let done = expectation(description: "結果")
        var result: Result<T, Error>?
        Task { result = await task.result; done.fulfill() }
        wait(for: [done], timeout: timeout)
        return try XCTUnwrap(result).get()
    }
}

// MARK: - 受け口の状態(始められないときに黙らない)

@MainActor
final class BridgeServiceTests: XCTestCase {
    func testWhenListeningCannotStartItSaysSoAndKeepsRetrying() async {
        let service = BridgeService()
        XCTAssertEqual(service.state, .off)
        service.start() // 組み立てていなければ何もしない
        XCTAssertEqual(service.state, .off)

        var attempts = 0
        var stops = 0
        service.configure(start: { attempts += 1; return attempts >= 3 }, stop: { stops += 1 }, cancelActive: {}, retryAfter: 0.02)
        service.start()
        XCTAssertEqual(service.state, .failed, "黙って諦めない")
        XCTAssertEqual(attempts, 1)
        await until("試し直して始まる") { service.state == .listening }
        XCTAssertEqual(attempts, 3)
        service.start() // 始まった後は、もう試さない
        try? await Task.sleep(nanoseconds: 80_000_000)
        XCTAssertEqual(attempts, 3)
        service.stop()
        XCTAssertEqual(stops, 1)
        XCTAssertEqual(service.state, .off)
    }

    func testRetryNowFromTheSettingsScreen() {
        let service = BridgeService()
        var ok = false
        service.configure(start: { ok }, stop: {}, cancelActive: {}, retryAfter: 600)
        service.start()
        XCTAssertEqual(service.state, .failed)
        ok = true
        service.start() // 設定の「再試行」
        XCTAssertEqual(service.state, .listening)
        service.stop()
    }
}
