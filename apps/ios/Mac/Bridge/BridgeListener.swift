import Foundation
import Security

// Chrome 拡張の中継ヘルパーからの接続の受け口(ADR-023 (a))。UNIX ドメインソケット(モード 0600)で待ち受け、
// 接続元を確かめ、要求の枠を 1 つ読んで渡し、応答の枠を 1 つ返して閉じる。中身は読まない・記録しない。

final class BridgeListener {
    /// 要求の本体を受け取る処理(メインスレッドで呼ぶ)。返り値は、相手が先に切断したときに呼ぶ処理。
    typealias Handler = @MainActor (_ body: Data, _ respond: @escaping (Data) -> Void) -> () -> Void

    private let path: String
    private let isAllowedPeer: (Int32) -> Bool
    private let handler: Handler
    private let lock = NSLock()
    private var listener: Int32 = -1
    private var connections = 0

    /// 同時につなげる数(承認は 1 件ずつで、ほかは `busy` をすぐ返して閉じる。それを超える接続は受けない)。
    static let maxConnections = 8
    /// 要求の枠を待つ時間(秒)と、応答を待つ時間の上限(秒。承認の期限 120 秒より長い)。
    static let requestTimeout = 5
    static let responseTimeout: TimeInterval = 150

    init(path: String, isAllowedPeer: @escaping (Int32) -> Bool, handler: @escaping Handler) {
        self.path = path
        self.isAllowedPeer = isAllowedPeer
        self.handler = handler
    }

    /// 待ち受けを始める。ほかのプロセス(もう 1 つの GilKaxa)が待ち受けているとき・作れないときは false。
    func start() -> Bool {
        guard listener < 0, var addr = BridgeWire.address(path: path) else { return false }
        if let existing = BridgeWire.connect(path: path) {
            close(existing)
            return false // 動いている受け口を奪わない
        }
        unlink(path) // 前回の残り
        let fd = socket(AF_UNIX, SOCK_STREAM, 0)
        guard fd >= 0 else { return false }
        let previous = umask(0o177) // 作る時点から 0600
        let bound = withUnsafePointer(to: &addr) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { bind(fd, $0, socklen_t(MemoryLayout<sockaddr_un>.size)) == 0 }
        }
        umask(previous)
        guard bound, chmod(path, 0o600) == 0, listen(fd, 8) == 0 else {
            close(fd)
            return false
        }
        listener = fd
        Thread.detachNewThread { [weak self] in
            while true {
                let peer = accept(fd, nil, nil)
                if peer < 0 {
                    if errno == EINTR { continue }
                    return // 待ち受けを閉じた
                }
                guard let self, self.reserve() else { close(peer); continue }
                Thread.detachNewThread {
                    self.serve(peer)
                    close(peer)
                    self.release()
                }
            }
        }
        return true
    }

    func stop() {
        guard listener >= 0 else { return }
        close(listener)
        listener = -1
        unlink(path)
    }

    private func reserve() -> Bool {
        lock.lock(); defer { lock.unlock() }
        guard connections < Self.maxConnections else { return false }
        connections += 1
        return true
    }

    private func release() {
        lock.lock(); connections -= 1; lock.unlock()
    }

    private func serve(_ peer: Int32) {
        var on: Int32 = 1
        setsockopt(peer, SOL_SOCKET, SO_NOSIGPIPE, &on, socklen_t(MemoryLayout<Int32>.size))
        guard isAllowedPeer(peer) else { return }
        var wait = timeval(tv_sec: Self.requestTimeout, tv_usec: 0)
        setsockopt(peer, SOL_SOCKET, SO_RCVTIMEO, &wait, socklen_t(MemoryLayout<timeval>.size))
        // 上限を超える・途中で切れた枠は、受け付けずに閉じる
        guard case .body(let body) = BridgeWire.readFrame(fd: peer, limit: BridgeWire.maxRequestBytes) else { return }

        let exchange = Exchange()
        let handler = self.handler
        DispatchQueue.main.async {
            MainActor.assumeIsolated {
                exchange.setAbandon(handler(body) { exchange.setResponse($0) })
            }
        }
        // 応答か、相手の切断を待つ
        let deadline = Date().addingTimeInterval(Self.responseTimeout)
        var fds = [pollfd(fd: peer, events: Int16(POLLIN), revents: 0)]
        while Date() < deadline {
            if let response = exchange.response {
                if response.count <= BridgeWire.maxResponseBytes { BridgeWire.writeFrame(fd: peer, body: response) }
                return
            }
            fds[0].revents = 0
            let ready = poll(&fds, 1, 50)
            if ready > 0 {
                // 1 接続で要求は 1 件。切断でも 2 件目でも、この要求は捨てる
                break
            }
        }
        DispatchQueue.main.async { exchange.abandon() }
    }

    /// 接続 1 本ぶんのやり取り(応答と、切断の知らせ)。
    private final class Exchange: @unchecked Sendable {
        private let lock = NSLock()
        private var answer: Data?
        private var onAbandon: (() -> Void)?

        var response: Data? {
            lock.lock(); defer { lock.unlock() }
            return answer
        }

        func setResponse(_ data: Data) {
            lock.lock(); defer { lock.unlock() }
            if answer == nil { answer = data }
        }

        func setAbandon(_ work: @escaping () -> Void) {
            lock.lock(); onAbandon = work; lock.unlock()
        }

        func abandon() {
            lock.lock(); let work = onAbandon; onAbandon = nil; lock.unlock()
            work?()
        }
    }
}

/// 接続元が GilKaxa の中継ヘルパーか(同じ Team の署名で、識別子がヘルパーのもの)を、接続の監査トークンで確かめる。
/// 署名なしのビルドでは自分の Team が分からないので、誰も通さない。
enum BridgePeer {
    static var helperIdentifier: String { (Bundle.main.bundleIdentifier ?? "app.gilkaxa.ios") + ".nativehost" }

    static func isOurHelper(fd: Int32) -> Bool {
        guard let team = ownTeamIdentifier else { return false }
        var token = audit_token_t()
        var length = socklen_t(MemoryLayout<audit_token_t>.size)
        guard getsockopt(fd, SOL_LOCAL, LOCAL_PEERTOKEN, &token, &length) == 0 else { return false }
        let tokenData = Data(bytes: &token, count: MemoryLayout<audit_token_t>.size)
        var code: SecCode?
        guard SecCodeCopyGuestWithAttributes(nil, [kSecGuestAttributeAudit: tokenData] as CFDictionary, [], &code) == errSecSuccess,
              let code
        else { return false }
        let text = "anchor apple generic and identifier \"\(helperIdentifier)\" and certificate leaf[subject.OU] = \"\(team)\""
        var requirement: SecRequirement?
        guard SecRequirementCreateWithString(text as CFString, [], &requirement) == errSecSuccess, let requirement else { return false }
        return SecCodeCheckValidity(code, [], requirement) == errSecSuccess
    }

    /// このアプリの署名の Team ID(署名なし・その場かぎりの署名では nil)。
    static let ownTeamIdentifier: String? = {
        var me: SecCode?
        guard SecCodeCopySelf([], &me) == errSecSuccess, let me else { return nil }
        var staticCode: SecStaticCode?
        guard SecCodeCopyStaticCode(me, [], &staticCode) == errSecSuccess, let staticCode else { return nil }
        var info: CFDictionary?
        guard SecCodeCopySigningInformation(staticCode, SecCSFlags(rawValue: kSecCSSigningInformation), &info) == errSecSuccess,
              let team = (info as? [String: Any])?[kSecCodeInfoTeamIdentifier as String] as? String,
              !team.isEmpty, team.unicodeScalars.allSatisfy({ CharacterSet.alphanumerics.contains($0) && $0.isASCII })
        else { return nil }
        return team
    }()
}
