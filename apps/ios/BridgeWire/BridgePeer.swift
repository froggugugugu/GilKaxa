import Foundation
import Security

/// ソケットの相手が GilKaxa のプロセスかを、接続の監査トークンとコード署名で確かめる(ADR-023 (a))。
/// 受け口(アプリ)は相手が中継ヘルパーかを、ヘルパーは相手が本体かを確かめる。
/// 確かめるのは 3 つ: Apple の発行した署名で改ざんされていない・識別子が期待どおり・**Team ID が自分と同じ**。
/// Team ID は署名の情報(`kSecCodeInfoTeamIdentifier`)で比べる(証明書の OU には頼らない。App Store の署名し直しで変わるため)。
/// 署名なし・その場かぎりの署名のビルドでは自分の Team が分からないので、誰も通さない。
enum BridgePeer {
    /// 本体の識別子(ヘルパーの中で呼ばれたときは、末尾の `.nativehost` を除く)。
    static var appIdentifier: String {
        let own = Bundle.main.bundleIdentifier ?? "app.gilkaxa.ios"
        return own.hasSuffix(helperSuffix) ? String(own.dropLast(helperSuffix.count)) : own
    }

    static var helperIdentifier: String { appIdentifier + helperSuffix }
    private static let helperSuffix = ".nativehost"

    static func isOurHelper(fd: Int32) -> Bool { isOurs(fd: fd, identifier: helperIdentifier) }
    static func isOurApp(fd: Int32) -> Bool { isOurs(fd: fd, identifier: appIdentifier) }

    static func isOurs(fd: Int32, identifier: String) -> Bool {
        guard let team = ownTeamIdentifier, isPlainIdentifier(identifier) else { return false }
        var token = audit_token_t()
        var length = socklen_t(MemoryLayout<audit_token_t>.size)
        guard getsockopt(fd, SOL_LOCAL, LOCAL_PEERTOKEN, &token, &length) == 0 else { return false }
        let tokenData = Data(bytes: &token, count: MemoryLayout<audit_token_t>.size)
        var code: SecCode?
        guard SecCodeCopyGuestWithAttributes(nil, [kSecGuestAttributeAudit: tokenData] as CFDictionary, [], &code) == errSecSuccess,
              let code
        else { return false }
        var requirement: SecRequirement?
        let text = "anchor apple generic and identifier \"\(identifier)\""
        guard SecRequirementCreateWithString(text as CFString, [], &requirement) == errSecSuccess, let requirement,
              SecCodeCheckValidity(code, [], requirement) == errSecSuccess
        else { return false }
        var staticCode: SecStaticCode?
        guard SecCodeCopyStaticCode(code, [], &staticCode) == errSecSuccess, let staticCode else { return false }
        return teamIdentifier(of: staticCode) == team
    }

    /// このプロセスの署名の Team ID(署名なし・その場かぎりの署名では nil)。
    static let ownTeamIdentifier: String? = {
        var me: SecCode?
        guard SecCodeCopySelf([], &me) == errSecSuccess, let me else { return nil }
        var staticCode: SecStaticCode?
        guard SecCodeCopyStaticCode(me, [], &staticCode) == errSecSuccess, let staticCode else { return nil }
        return teamIdentifier(of: staticCode)
    }()

    private static func teamIdentifier(of code: SecStaticCode) -> String? {
        var info: CFDictionary?
        guard SecCodeCopySigningInformation(code, SecCSFlags(rawValue: kSecCSSigningInformation), &info) == errSecSuccess,
              let team = (info as? [String: Any])?[kSecCodeInfoTeamIdentifier as String] as? String,
              !team.isEmpty
        else { return nil }
        return team
    }

    /// 要件の文字列に埋めてよい識別子(英数字と `.`・`-` だけ)。
    static func isPlainIdentifier(_ text: String) -> Bool {
        !text.isEmpty && text.unicodeScalars.allSatisfy { $0.isASCII && (CharacterSet.alphanumerics.contains($0) || $0 == "." || $0 == "-") }
    }
}
