import XCTest
@testable import GilKaxa

/// 中継ヘルパー(T211。ADR-023 (a))。ビルドした本体に同梱された実行ファイルを起動し、stdin に契約の例を流して、
/// テスト用のソケットに同じバイト列が届くこと・応答が stdout に返ること・知らない呼び出し元と上限超えを断ることを確かめる。
/// ソケットは一時ディレクトリに作る(利用者の共有の置き場に触れない。アプリも起動しない)。
final class NativeHostTests: XCTestCase {
    private static let extensionId = "abcdefghijklmnopabcdefghijklmnop"
    private static let origin = "chrome-extension://\(extensionId)/"

    private var directory: URL!

    override func setUpWithError() throws {
        signal(SIGPIPE, SIG_IGN) // 先に終わったヘルパーへ書いても、テストのプロセスを落とさない
        // sun_path(104 バイト)に入る短い場所
        directory = URL(fileURLWithPath: "/tmp/gkx-nh-\(UUID().uuidString.prefix(8))", isDirectory: true)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
    }

    override func tearDownWithError() throws {
        try? FileManager.default.removeItem(at: directory)
    }

    // MARK: 中継

    func testRelaysTheExampleUnchangedAndReturnsTheResponse() throws {
        let request = try Self.example("valid-request-fill.json")
        let response = try Self.example("valid-response-credential.json")
        let server = try TestSocketServer(path: socketPath) { _ in response }
        let result = try runHost(stdin: BridgeWire.frame(request))
        XCTAssertEqual(result.status, 0)
        XCTAssertEqual(server.received, [request], "ソケットに届くのは、stdin に流したのと同じバイト列")
        XCTAssertEqual(result.stdout, BridgeWire.frame(response), "応答は枠ごとそのまま stdout に返る")
        XCTAssertEqual(result.stderr, Data(), "中身をどこにも書かない")
    }

    func testDoesNotInspectTheBody() throws {
        // JSON でない本体もそのまま渡す(形の検査はアプリの受け口の仕事)
        let request = Data([0x00, 0xff, 0x7b, 0x0a])
        let response = try Self.example("valid-response-error-invalid-request.json")
        let server = try TestSocketServer(path: socketPath) { _ in response }
        let result = try runHost(stdin: BridgeWire.frame(request))
        XCTAssertEqual(result.status, 0)
        XCTAssertEqual(server.received, [request])
        XCTAssertEqual(result.stdout, BridgeWire.frame(response))
    }

    func testRequestAtTheLimitIsRelayed() throws {
        let request = Data(repeating: UInt8(ascii: "a"), count: BridgeWire.maxRequestBytes)
        let server = try TestSocketServer(path: socketPath) { _ in Data("{}".utf8) }
        let result = try runHost(stdin: BridgeWire.frame(request))
        XCTAssertEqual(result.status, 0)
        XCTAssertEqual(server.received, [request])
    }

    // MARK: 断る

    func testUnknownCallerIsRefusedBeforeAnythingIsRead() throws {
        let request = try Self.example("valid-request-fill.json")
        let server = try TestSocketServer(path: socketPath) { _ in Data("{}".utf8) }
        for caller in ["chrome-extension://ponmlkjihgfedcbaponmlkjihgfedcba/", "chrome-extension://\(Self.extensionId)", "https://example.com/", ""] {
            let result = try runHost(arguments: caller.isEmpty ? [] : [caller], stdin: BridgeWire.frame(request))
            XCTAssertEqual(result.status, 2, caller)
            XCTAssertEqual(result.stdout, Data(), caller)
        }
        XCTAssertEqual(server.received, [], "アプリへは何も届かない")
    }

    func testNoConfiguredExtensionIdMeansNobodyIsAllowed() throws {
        // テスト用の上書きが無ければ、ビルド設定の ID(いまは空)を使う = 誰も通さない
        let request = try Self.example("valid-request-fill.json")
        let result = try runHost(stdin: BridgeWire.frame(request), environment: ["GKX_NATIVE_HOST_TEST_SOCKET": socketPath])
        XCTAssertEqual(result.status, 2)
        XCTAssertEqual(result.stdout, Data())
    }

    func testOversizedRequestIsNotRelayed() throws {
        let request = try Self.example("invalid-request-too-large.json")
        XCTAssertGreaterThan(request.count, BridgeWire.maxRequestBytes)
        let server = try TestSocketServer(path: socketPath) { _ in Data("{}".utf8) }
        let result = try runHost(stdin: BridgeWire.frame(request))
        XCTAssertEqual(result.status, 3)
        XCTAssertEqual(result.stdout, Data())
        XCTAssertEqual(server.received, [])
    }

    func testOversizedResponseIsNotRelayed() throws {
        let request = try Self.example("valid-request-fill.json")
        let server = try TestSocketServer(path: socketPath) { _ in Data(repeating: UInt8(ascii: "a"), count: BridgeWire.maxResponseBytes + 1) }
        let result = try runHost(stdin: BridgeWire.frame(request))
        XCTAssertEqual(result.status, 3)
        XCTAssertEqual(result.stdout, Data())
        XCTAssertEqual(server.received, [request])
    }

    func testTruncatedRequestIsNotRelayed() throws {
        let request = try Self.example("valid-request-fill.json")
        let server = try TestSocketServer(path: socketPath) { _ in Data("{}".utf8) }
        let result = try runHost(stdin: BridgeWire.frame(request).dropLast(3), closeStdinEarly: true)
        XCTAssertEqual(result.status, 4)
        XCTAssertEqual(result.stdout, Data())
        XCTAssertEqual(server.received, [])
    }

    func testSecondMessageOnTheSameConnectionEndsTheRelay() throws {
        let request = try Self.example("valid-request-fill.json")
        let closed = expectation(description: "アプリの側で接続が閉じる")
        let server = try TestSocketServer(path: socketPath, waitForPeerToClose: { closed.fulfill() }) { _ in nil }
        let result = try runHost(stdin: BridgeWire.frame(request) + BridgeWire.frame(request))
        wait(for: [closed], timeout: 10)
        XCTAssertEqual(result.status, 4)
        XCTAssertEqual(result.stdout, Data())
        XCTAssertEqual(server.received, [request], "2 件目は中継しない")
    }

    // MARK: アプリにつながらない・拡張が先に切る

    func testWithoutTheAppItAnswersAppUnavailable() throws {
        let request = try Self.example("valid-request-fill.json")
        let result = try runHost(stdin: BridgeWire.frame(request)) // 待ち受けが無い
        XCTAssertEqual(result.status, 0)
        XCTAssertEqual(result.stdout, BridgeWire.frame(BridgeWire.appUnavailableBody))
    }

    func testAppClosingWithoutAnAnswerBecomesAppUnavailable() throws {
        let request = try Self.example("valid-request-fill.json")
        let server = try TestSocketServer(path: socketPath) { _ in nil }
        let result = try runHost(stdin: BridgeWire.frame(request))
        XCTAssertEqual(result.status, 0)
        XCTAssertEqual(server.received, [request])
        XCTAssertEqual(result.stdout, BridgeWire.frame(BridgeWire.appUnavailableBody))
    }

    func testWhenTheExtensionDisconnectsFirstTheSocketIsClosed() throws {
        let request = try Self.example("valid-request-fill.json")
        let closed = expectation(description: "アプリの側で接続が閉じる")
        let server = try TestSocketServer(path: socketPath, waitForPeerToClose: { closed.fulfill() }) { _ in nil }
        // stdin は要求の後すぐ EOF(拡張が応答を待たずに切断した)
        let result = try runHost(stdin: BridgeWire.frame(request), closeStdinEarly: true)
        wait(for: [closed], timeout: 10)
        XCTAssertEqual(result.status, 0)
        XCTAssertEqual(result.stdout, Data(), "何も返さない")
        XCTAssertEqual(server.received, [request])
    }

    // MARK: 契約との一致・同梱

    func testFixedAppUnavailableBodyMatchesTheContractExample() throws {
        let example = try JSONSerialization.jsonObject(with: Self.example("valid-response-error-app-unavailable.json")) as? NSDictionary
        let fixed = try JSONSerialization.jsonObject(with: BridgeWire.appUnavailableBody) as? NSDictionary
        XCTAssertNotNil(fixed)
        XCTAssertEqual(fixed, example)
    }

    func testWireConstantsMatchTheAppAndTheContract() {
        XCTAssertEqual(BridgeWire.appGroup, SharedContainer.appGroup)
        XCTAssertEqual(BridgeWire.hostName, "app.gilkaxa.host")
        XCTAssertEqual(BridgeWire.maxRequestBytes, 4096)
        XCTAssertEqual(BridgeWire.maxResponseBytes, 65536)
        XCTAssertNil(BridgeWire.socketPath(), "署名なしのテストのホストは、共有の置き場のソケットを使わない")
        XCTAssertNil(BridgeWire.extensionOrigin(id: ""))
        XCTAssertNil(BridgeWire.extensionOrigin(id: "abcdefghijklmnopabcdefghijklmnoq"))
        XCTAssertEqual(BridgeWire.extensionOrigin(id: Self.extensionId), Self.origin)
    }

    func testHelperIsBundledAsASandboxedBackgroundAppThatLinksNoSharedCode() throws {
        let helper = Self.helperBundle
        let info = try XCTUnwrap(NSDictionary(contentsOf: helper.appendingPathComponent("Contents/Info.plist")))
        XCTAssertEqual(info["CFBundleIdentifier"] as? String, try XCTUnwrap(Bundle.main.bundleIdentifier) + ".nativehost")
        XCTAssertEqual(info["LSUIElement"] as? Bool, true)
        XCTAssertEqual(info["GKXChromeExtensionID"] as? String, "", "拡張 ID が決まるまでは空(誰も通さない)。決まったらこの検査を ID の形の検査に変える")
        XCTAssertFalse(FileManager.default.fileExists(atPath: helper.appendingPathComponent("Contents/Frameworks").path))
        // リンクしているライブラリに共通部(GkxApp)と sqlite が無い
        let otool = Process()
        otool.executableURL = URL(fileURLWithPath: "/usr/bin/otool")
        otool.arguments = ["-L", Self.helperExecutable.path]
        let out = Pipe()
        otool.standardOutput = out
        try otool.run()
        let listing = String(decoding: out.fileHandleForReading.readDataToEndOfFile(), as: UTF8.self)
        otool.waitUntilExit()
        try XCTSkipIf(otool.terminationStatus != 0, "otool が使えない")
        XCTAssertFalse(listing.contains("GkxApp"), listing)
        XCTAssertFalse(listing.contains("sqlite"), listing)
    }

    // MARK: 道具

    private var socketPath: String { directory.appendingPathComponent("host.sock").path }

    private static var helperBundle: URL {
        Bundle.main.bundleURL.appendingPathComponent("Contents/Helpers/GilKaxaNativeHost.app")
    }

    private static var helperExecutable: URL {
        helperBundle.appendingPathComponent("Contents/MacOS/GilKaxaNativeHost")
    }

    /// 契約の例(`protocol/native-messaging/examples/`)。拡張のテスト(`apps/extensions/chrome/test/`)と同じファイルを読む。
    static func example(_ name: String, file: StaticString = #filePath) throws -> Data {
        let root = URL(fileURLWithPath: "\(file)") // …/apps/ios/MacTests/NativeHostTests.swift
            .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
        return try Data(contentsOf: root.appendingPathComponent("protocol/native-messaging/examples/\(name)"))
    }

    private struct HostResult {
        let status: Int32
        let stdout: Data
        let stderr: Data
    }

    /// ヘルパーを起動し、stdin に流して、終了を待つ。stdin は、Chrome と同じく応答が返るまで開けておく(`closeStdinEarly` = 拡張が先に切断した)。
    private func runHost(
        arguments: [String]? = nil, stdin: Data, environment: [String: String]? = nil, closeStdinEarly: Bool = false
    ) throws -> HostResult {
        let process = Process()
        process.executableURL = Self.helperExecutable
        process.arguments = arguments ?? [Self.origin]
        process.environment = environment ?? [
            "GKX_NATIVE_HOST_TEST_EXTENSION_ID": Self.extensionId,
            "GKX_NATIVE_HOST_TEST_SOCKET": socketPath,
        ]
        let input = Pipe(), output = Pipe(), errors = Pipe()
        process.standardInput = input
        process.standardOutput = output
        process.standardError = errors
        try process.run()
        // 止まったままにしない(応答が来ない不具合でもテストが終わる)
        let watchdog = DispatchWorkItem { if process.isRunning { process.terminate() } }
        DispatchQueue.global().asyncAfter(deadline: .now() + 20, execute: watchdog)
        try? input.fileHandleForWriting.write(contentsOf: stdin)
        if closeStdinEarly { try? input.fileHandleForWriting.close() }
        let stdout = output.fileHandleForReading.readDataToEndOfFile()
        let stderr = errors.fileHandleForReading.readDataToEndOfFile()
        process.waitUntilExit()
        try? input.fileHandleForWriting.close()
        watchdog.cancel()
        XCTAssertEqual(process.terminationReason, .exit, "時間切れで止めた")
        return HostResult(status: process.terminationStatus, stdout: stdout, stderr: stderr)
    }
}

/// テスト用の受け口。接続ごとに枠を 1 つ読み、`respond` の返す本体を枠にして返す(nil なら何も返さずに閉じる)。
private final class TestSocketServer {
    private let listener: Int32
    private let lock = NSLock()
    private var bodies: [Data] = []

    var received: [Data] {
        lock.lock(); defer { lock.unlock() }
        return bodies
    }

    /// `waitForPeerToClose` があるときは、応答せずに相手が閉じるのを待ってから呼ぶ。
    init(path: String, waitForPeerToClose: (() -> Void)? = nil, respond: @escaping (Data) -> Data?) throws {
        var addr = try XCTUnwrap(BridgeWire.address(path: path))
        listener = socket(AF_UNIX, SOCK_STREAM, 0)
        let bound = withUnsafePointer(to: &addr) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { bind(listener, $0, socklen_t(MemoryLayout<sockaddr_un>.size)) == 0 }
        }
        guard bound, listen(listener, 4) == 0 else { throw POSIXError(.init(rawValue: errno) ?? .EIO) }
        let fd = listener
        Thread.detachNewThread { [weak self] in
            while true {
                let peer = accept(fd, nil, nil)
                guard peer >= 0 else { return }
                if case .body(let body) = BridgeWire.readFrame(fd: peer, limit: 1 << 20) {
                    self?.lock.lock(); self?.bodies.append(body); self?.lock.unlock()
                    if let waitForPeerToClose {
                        var byte: UInt8 = 0
                        _ = read(peer, &byte, 1) // 0 = 相手が閉じた
                        waitForPeerToClose()
                    } else if let answer = respond(body) {
                        BridgeWire.writeFrame(fd: peer, body: answer)
                    }
                }
                close(peer)
            }
        }
    }

    deinit { close(listener) }
}
