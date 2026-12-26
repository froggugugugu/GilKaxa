import XCTest

/// 実サーバーの XCUITest 用: ホストで動く操作口(`apps/ios/scripts/uitest-server-control.py`)に HTTP で頼む。
/// 口の URL は環境変数 `GKX_UITEST_CONTROL`(xcodebuild に `TEST_RUNNER_GKX_UITEST_CONTROL` で渡す)。無ければ Skip する。
///
/// - `POST /server/new`: 新しい gilkaxad(一時ボリューム・固定の一時ポート)を起動し、初代管理者の招待 QR の文字列を返す
/// - `POST /server/stop` / `POST /server/start`: 今のサーバーを止める / 同じボリューム・ポートで起動し直す(オフラインの再現)
struct ServerControl {
    let base: URL

    static func fromEnvironment() throws -> ServerControl {
        guard let raw = ProcessInfo.processInfo.environment["GKX_UITEST_CONTROL"], let url = URL(string: raw) else {
            throw XCTSkip("GKX_UITEST_CONTROL が無い(make ios-uitest-server が Docker の実サーバーと操作口を用意して渡す)")
        }
        return ServerControl(base: url)
    }

    /// 新しいサーバーを起動し、招待 QR の文字列を返す。
    func newServer() throws -> String {
        let body = try post("server/new", timeout: 180)
        guard let json = try JSONSerialization.jsonObject(with: body) as? [String: Any], let invite = json["invite"] as? String else {
            throw NSError(domain: "ServerControl", code: 1, userInfo: [NSLocalizedDescriptionKey: String(decoding: body, as: UTF8.self)])
        }
        return invite
    }

    func stop() throws { _ = try post("server/stop", timeout: 90) }
    func start() throws { _ = try post("server/start", timeout: 90) }

    private func post(_ path: String, timeout: TimeInterval) throws -> Data {
        var req = URLRequest(url: base.appendingPathComponent(path), timeoutInterval: timeout)
        req.httpMethod = "POST"
        let done = expectationResult()
        var result: Result<Data, Error> = .failure(NSError(domain: "ServerControl", code: 2))
        URLSession.shared.dataTask(with: req) { data, resp, error in
            if let error {
                result = .failure(error)
            } else if let http = resp as? HTTPURLResponse, http.statusCode == 200, let data {
                result = .success(data)
            } else {
                let text = data.map { String(decoding: $0, as: UTF8.self) } ?? ""
                result = .failure(NSError(domain: "ServerControl", code: (resp as? HTTPURLResponse)?.statusCode ?? 3,
                                          userInfo: [NSLocalizedDescriptionKey: "\(path): \(text)"]))
            }
            done.signal()
        }.resume()
        guard done.wait(timeout: .now() + timeout + 5) == .success else { throw NSError(domain: "ServerControl", code: 4) }
        return try result.get()
    }

    private func expectationResult() -> DispatchSemaphore { DispatchSemaphore(value: 0) }
}
