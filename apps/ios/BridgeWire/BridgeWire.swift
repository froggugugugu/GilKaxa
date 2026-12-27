import Foundation
import Security

/// Chrome 拡張とのやり取りの枠と置き場(契約は `protocol/native-messaging/README.md`。ADR-023)。
/// 中継ヘルパー(`GilKaxaNativeHost`)と Mac アプリの受け口の両方に入る。共通部も `Shared/` も使わない(ヘルパーはそれらをリンクしない)。
/// ここでは本体の JSON を読まない(形の検査は受け口の仕事)。
enum BridgeWire {
    /// ホスト名(ホストのマニフェストの `name`)。
    static let hostName = "app.gilkaxa.host"
    static let appGroup = "group.app.gilkaxa"
    static let socketFileName = "host.sock"
    /// 本体のバイト数の上限(拡張 → アプリ / アプリ → 拡張)。
    static let maxRequestBytes = 4096
    static let maxResponseBytes = 65536
    /// アプリにつながらないときにヘルパーが返す固定の本体。
    static let appUnavailableBody = Data(#"{"version":1,"type":"error","code":"app_unavailable"}"#.utf8)

    // MARK: 置き場

    /// ソケットのパス(App Group のコンテナの直下)。App Group のエンタイトルメントが無い署名(署名なしのビルド)や、
    /// パスが長すぎる(`sun_path` に入らない)ときは nil。
    static func socketPath(fileManager: FileManager = .default) -> String? {
        // macOS の containerURL はエンタイトルメントが無くても場所を返すので、先に確かめる(利用者の共有の置き場に触れない。ADR-022 (b))
        guard hasAppGroupEntitlement,
              let container = fileManager.containerURL(forSecurityApplicationGroupIdentifier: appGroup)
        else { return nil }
        let path = container.appendingPathComponent(socketFileName).path
        return fitsSocketAddress(path) ? path : nil
    }

    static func fitsSocketAddress(_ path: String) -> Bool {
        let capacity = MemoryLayout.size(ofValue: sockaddr_un().sun_path)
        return !path.isEmpty && path.utf8.count < capacity
    }

    private static let hasAppGroupEntitlement: Bool = {
        guard let task = SecTaskCreateFromSelf(nil),
              let value = SecTaskCopyValueForEntitlement(task, "com.apple.security.application-groups" as CFString, nil)
        else { return false }
        return (value as? [String])?.contains(appGroup) ?? false
    }()

    // MARK: 拡張の origin

    /// Chrome がホストの第 1 引数に渡す呼び出し元(`chrome-extension://<拡張 ID>/`)。拡張 ID は a〜p の 32 文字。
    static func extensionOrigin(id: String) -> String? {
        guard id.utf8.count == 32, id.utf8.allSatisfy({ $0 >= UInt8(ascii: "a") && $0 <= UInt8(ascii: "p") }) else { return nil }
        return "chrome-extension://\(id)/"
    }

    // MARK: 枠(長さ 4 バイト(リトルエンディアン)+ 本体)

    enum Frame: Equatable {
        case body(Data)
        /// 枠の先頭の前で相手が閉じた。
        case closed
        /// 長さが上限を超える(本体は読まない)。
        case tooLarge
        /// 途中で切れた・読めなかった。
        case broken
    }

    /// `deadline` があれば、枠の全体がその時刻までに届かなければ `.broken`。
    static func readFrame(fd: Int32, limit: Int, deadline: Date? = nil) -> Frame {
        var header = [UInt8](repeating: 0, count: 4)
        switch readFully(fd: fd, into: &header, deadline: deadline) {
        case 0: return .closed
        case 4: break
        default: return .broken
        }
        let length = Int(header[0]) | Int(header[1]) << 8 | Int(header[2]) << 16 | Int(header[3]) << 24
        guard length <= limit else { return .tooLarge }
        var body = [UInt8](repeating: 0, count: length)
        guard readFully(fd: fd, into: &body, deadline: deadline) == length else { return .broken }
        return .body(Data(body))
    }

    static func frame(_ body: Data) -> Data {
        let n = UInt32(body.count)
        return Data([UInt8(n & 0xff), UInt8((n >> 8) & 0xff), UInt8((n >> 16) & 0xff), UInt8((n >> 24) & 0xff)]) + body
    }

    @discardableResult
    static func writeFrame(fd: Int32, body: Data) -> Bool {
        let bytes = [UInt8](frame(body))
        var offset = 0
        while offset < bytes.count {
            let n = bytes[offset...].withUnsafeBytes { write(fd, $0.baseAddress, $0.count) }
            if n < 0 && errno == EINTR { continue }
            guard n > 0 else { return false }
            offset += n
        }
        return true
    }

    /// 読めたバイト数(先頭で閉じていれば 0、途中で切れれば途中までの数)。
    private static func readFully(fd: Int32, into buffer: inout [UInt8], deadline: Date?) -> Int {
        var offset = 0
        let count = buffer.count
        while offset < count {
            if let deadline {
                let left = deadline.timeIntervalSinceNow
                var waiting = [pollfd(fd: fd, events: Int16(POLLIN), revents: 0)]
                guard left > 0, poll(&waiting, 1, Int32(min(left * 1000, 60_000).rounded(.up))) > 0 else { break }
            }
            let n = buffer.withUnsafeMutableBytes { read(fd, $0.baseAddress! + offset, count - offset) }
            if n < 0 && errno == EINTR { continue }
            guard n > 0 else { break }
            offset += n
        }
        return offset
    }

    // MARK: ソケット

    static func address(path: String) -> sockaddr_un? {
        guard fitsSocketAddress(path) else { return nil }
        var addr = sockaddr_un()
        addr.sun_family = sa_family_t(AF_UNIX)
        withUnsafeMutableBytes(of: &addr.sun_path) { raw in
            raw.copyBytes(from: path.utf8)
        }
        return addr
    }

    /// つながったソケット(失敗は nil)。
    static func connect(path: String) -> Int32? {
        guard var addr = address(path: path) else { return nil }
        let fd = socket(AF_UNIX, SOCK_STREAM, 0)
        guard fd >= 0 else { return nil }
        let ok = withUnsafePointer(to: &addr) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                Darwin.connect(fd, $0, socklen_t(MemoryLayout<sockaddr_un>.size)) == 0
            }
        }
        guard ok else { close(fd); return nil }
        return fd
    }
}
