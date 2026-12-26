import Foundation

// Chrome 拡張とのメッセージの形(契約は `protocol/native-messaging/`。ADR-023 (d))。
// ここで確かめるのは形だけ。どのアイテムが origin に合うかは Kotlin(`UrlMatch`)だけが決める。
// 未知の欄・型・版は拒む(読み飛ばさない)。中身(特にユーザー名とパスワード)はログにも保存領域にも残さない。

/// 拡張からの要求(`fill`)。
struct BridgeRequest: Equatable {
    let requestId: String
    /// `http:` / `https:` の origin(拡張がブラウザから得た値)。
    let origin: String

    /// 画面と OS の確認の文に出すホスト。検査済みの origin の文字列から、そのまま切り出す
    ///(国際化ドメインは punycode のまま出す。見た目の似た文字に戻さない)。
    var host: String {
        var rest = Substring(origin)
        if let scheme = rest.range(of: "://") { rest = rest[scheme.upperBound...] }
        if rest.hasPrefix("["), let close = rest.firstIndex(of: "]") { return String(rest[...close]) }
        if let colon = rest.lastIndex(of: ":") { rest = rest[..<colon] }
        return String(rest)
    }
}

enum BridgeErrorCode: String {
    case cancelled
    case noMatch = "no_match"
    case notReady = "not_ready"
    case busy
    case unsupportedVersion = "unsupported_version"
    case invalidRequest = "invalid_request"
}

enum BridgeMessages {
    static let version = 1
    static let maxOriginLength = 300
    static let maxFieldLength = 4096

    enum Parsed: Equatable {
        case fill(BridgeRequest)
        /// 受け付けない。返す本体(`unsupported_version` / `invalid_request`)。
        case rejected(Data)
    }

    /// 要求の本体を読む。
    static func parse(_ body: Data) -> Parsed {
        guard let object = try? JSONSerialization.jsonObject(with: body), let message = object as? [String: Any] else {
            return .rejected(protocolError(.invalidRequest, version: version, requestId: nil))
        }
        let requestId = (message["requestId"] as? String).flatMap { matches($0, requestIdPattern) ? $0 : nil }
        // 版を先に見る: 知らない版は、ほかの欄の形が分からない
        guard let requested = integer(message["version"]) else {
            return .rejected(protocolError(.unsupportedVersion, version: version, requestId: requestId))
        }
        guard requested == version else {
            return .rejected(protocolError(.unsupportedVersion, version: requested, requestId: requestId))
        }
        guard Set(message.keys) == ["version", "type", "requestId", "origin"],
              message["type"] as? String == "fill",
              let requestId,
              let origin = message["origin"] as? String,
              origin.unicodeScalars.count <= maxOriginLength, matches(origin, originPattern)
        else {
            return .rejected(protocolError(.invalidRequest, version: version, requestId: requestId))
        }
        return .fill(BridgeRequest(requestId: requestId, origin: origin))
    }

    /// 選ばれた 1 件。欄が契約の上限を超えるときは nil(返さない)。
    static func credential(for request: BridgeRequest, username: String, password: String) -> Data? {
        guard username.unicodeScalars.count <= maxFieldLength, password.unicodeScalars.count <= maxFieldLength else { return nil }
        return encode([
            "version": version, "type": "credential", "requestId": request.requestId, "origin": request.origin,
            "username": username, "password": password,
        ])
    }

    static func error(_ code: BridgeErrorCode, for request: BridgeRequest) -> Data {
        encode(["version": version, "type": "error", "requestId": request.requestId, "code": code.rawValue])
    }

    private static func protocolError(_ code: BridgeErrorCode, version: Int, requestId: String?) -> Data {
        var message: [String: Any] = ["version": version, "type": "error", "code": code.rawValue]
        if let requestId { message["requestId"] = requestId }
        return encode(message)
    }

    private static func encode(_ message: [String: Any]) -> Data {
        (try? JSONSerialization.data(withJSONObject: message, options: [.sortedKeys, .withoutEscapingSlashes])) ?? Data()
    }

    // スキーマ(`messages.schema.json`)の `$defs.requestId` と `$defs.origin` と同じ式(テストがスキーマの文字列と比べる)
    static let requestIdPattern = "^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$"
    static let originPattern = #"^https?://(\[[0-9a-f:.]+\]|[a-z0-9_-]+(\.[a-z0-9_-]+)*\.?)(:[0-9]{1,5})?$"#

    /// 式が文字列の全体に一致するか。`$` は末尾の行の区切り(改行・U+2028・U+0085 など)の手前にも合うので、
    /// 一致した範囲が文字列全体であることを確かめる。
    static func matches(_ text: String, _ pattern: String) -> Bool {
        guard let range = text.range(of: pattern, options: .regularExpression) else { return false }
        return range == text.startIndex..<text.endIndex
    }

    /// JSON の整数(真偽値と小数は整数として扱わない)。
    private static func integer(_ value: Any?) -> Int? {
        guard let number = value as? NSNumber, CFGetTypeID(number) != CFBooleanGetTypeID() else { return nil }
        let double = number.doubleValue
        guard double == double.rounded(), abs(double) < 1e15 else { return nil }
        return number.intValue
    }
}
