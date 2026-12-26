import AppKit
import Foundation

// Chrome が起動する中継ヘルパー(ADR-023 (a))。拡張(Native Messaging の stdin / stdout)と Mac アプリ(UNIX ドメインソケット)の
// あいだで、枠(長さ 4 バイト + 本体)を 1 往復だけ中継する。本体の JSON は読まない・記録しない・保存しない。鍵も状態も持たない。
// 共通部(GkxApp)と Shared/ はリンクしない。
//
// 終了コード: 0 = 応答を返した(`app_unavailable` を含む)・拡張が先に切断した / 2 = 呼び出し元が GilKaxa の拡張でない /
//            3 = 上限を超える枠 / 4 = 枠が壊れている・1 接続に 2 件目が来た

signal(SIGPIPE, SIG_IGN)

enum Exit {
    static let ok: Int32 = 0
    static let unknownOrigin: Int32 = 2
    static let tooLarge: Int32 = 3
    static let broken: Int32 = 4
}

/// 呼んでよい拡張の origin。拡張 ID はビルド設定 `GKX_CHROME_EXTENSION_ID`(Info.plist の `GKXChromeExtensionID`)。未設定なら誰も通さない。
func allowedOrigin() -> String? {
    #if DEBUG
    if let id = ProcessInfo.processInfo.environment["GKX_NATIVE_HOST_TEST_EXTENSION_ID"] { return BridgeWire.extensionOrigin(id: id) }
    #endif
    guard let id = Bundle.main.object(forInfoDictionaryKey: "GKXChromeExtensionID") as? String else { return nil }
    return BridgeWire.extensionOrigin(id: id)
}

/// テスト用のソケット(DEBUG だけ)。指定があるときはアプリを起動しない(利用者の Mac でアプリを立ち上げない)。
func testSocketPath() -> String? {
    #if DEBUG
    return ProcessInfo.processInfo.environment["GKX_NATIVE_HOST_TEST_SOCKET"]
    #else
    return nil
    #endif
}

/// このヘルパーを同梱している本体(`GilKaxa.app/Contents/Helpers/GilKaxaNativeHost.app` の 3 つ上)。
func enclosingApp() -> URL? {
    let url = Bundle.main.bundleURL.deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
    return url.pathExtension == "app" ? url : nil
}

/// アプリの受け口につなぐ。待ち受けが無ければ本体を起動して、受け口ができるまで待つ(10 秒まで)。
func connectToApp() -> Int32? {
    // テスト用のソケット(DEBUG だけ)は相手を確かめない。本番のソケットは、相手が本体(同じ Team の署名)のときだけ使う
    if let path = testSocketPath() { return BridgeWire.connect(path: path) }
    guard let path = BridgeWire.socketPath() else { return nil }
    func connectVerified() -> Int32? {
        guard let fd = BridgeWire.connect(path: path) else { return nil }
        guard BridgePeer.isOurApp(fd: fd) else { close(fd); return nil }
        return fd
    }
    if let fd = connectVerified() { return fd }
    guard let app = enclosingApp() else { return nil }
    let configuration = NSWorkspace.OpenConfiguration()
    configuration.addsToRecentItems = false
    NSWorkspace.shared.openApplication(at: app, configuration: configuration, completionHandler: nil)
    for _ in 0..<50 {
        usleep(200_000)
        if let fd = connectVerified() { return fd }
    }
    return nil
}

func replyUnavailable() -> Never {
    BridgeWire.writeFrame(fd: STDOUT_FILENO, body: BridgeWire.appUnavailableBody)
    exit(Exit.ok)
}

guard CommandLine.arguments.count >= 2, let allowed = allowedOrigin(), CommandLine.arguments[1] == allowed else {
    exit(Exit.unknownOrigin)
}

let request: Data
switch BridgeWire.readFrame(fd: STDIN_FILENO, limit: BridgeWire.maxRequestBytes) {
case .body(let body): request = body
case .closed: exit(Exit.ok)
case .tooLarge: exit(Exit.tooLarge)
case .broken: exit(Exit.broken)
}

guard let app = connectToApp() else { replyUnavailable() }
guard BridgeWire.writeFrame(fd: app, body: request) else { replyUnavailable() }

// 応答か、拡張の切断(stdin の EOF)を待つ。拡張が先に切断したらソケットを閉じる(アプリは承認パネルを閉じる)
var fds = [pollfd(fd: app, events: Int16(POLLIN), revents: 0), pollfd(fd: STDIN_FILENO, events: Int16(POLLIN), revents: 0)]
while true {
    let n = poll(&fds, 2, -1)
    if n < 0 && errno == EINTR { continue }
    guard n > 0 else { close(app); exit(Exit.broken) }
    if fds[0].revents != 0 { break }
    if fds[1].revents != 0 {
        var byte: UInt8 = 0
        let got = read(STDIN_FILENO, &byte, 1)
        close(app)
        exit(got == 0 ? Exit.ok : Exit.broken) // 0 = 拡張が切断した。それ以外 = 1 接続に 2 件目
    }
}

switch BridgeWire.readFrame(fd: app, limit: BridgeWire.maxResponseBytes) {
case .body(let body):
    close(app)
    BridgeWire.writeFrame(fd: STDOUT_FILENO, body: body)
    exit(Exit.ok)
case .tooLarge:
    close(app)
    exit(Exit.tooLarge)
case .closed, .broken:
    // アプリが何も返さずに閉じた(受け付けなかった・終了した)
    close(app)
    replyUnavailable()
}
