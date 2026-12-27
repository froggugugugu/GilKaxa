#if os(iOS)
import AuthenticationServices
import Foundation
import GkxApp

/// iOS の資格情報の受け渡し(iOS 26 以降)から受け取る。OS が本体を起動して渡した引き換えの番号で、データを取り出す。
/// データは OS が仲介し、ファイルには書かれない。受け取るのは OS の型で、ここで中立モデルへ写す。
@available(iOS 26.0, *)
struct CredentialExchangeSource: ImportSource {
    let token: UUID

    func load() async throws -> ImportBatch {
        let data = try await ASCredentialImportManager().importCredentials(token: token)
        return CredentialExchangeMapper.batch(from: data)
    }

    /// OS から届いた活動(`ASCredentialExchangeActivity`)から引き換えの番号を取り出す。
    static func token(from activity: NSUserActivity) -> UUID? {
        guard activity.activityType == ASCredentialExchangeActivity else { return nil }
        let value = activity.userInfo?[ASCredentialImportToken]
        return value as? UUID ?? (value as? String).flatMap(UUID.init(uuidString:))
    }
}

/// OS の型 → 中立モデル。判断(変換の規則・重複・除外)はここでは行わず、種類ごとに値を写すだけにする。
@available(iOS 26.0, *)
enum CredentialExchangeMapper {
    static func batch(from data: ASExportedCredentialData) -> ImportBatch {
        let all = data.accounts.flatMap(\.items)
        return ImportBatch(sourceName: data.exporterDisplayName, items: all.map(item), diagnostics: diagnostics(data, all))
    }

    static func item(_ i: ASImportableItem) -> ImportedItem {
        let urls = (i.scope?.urls ?? []).map(\.absoluteString)
        let modified = (i.lastModified ?? i.created).map { KotlinLong(value: Int64($0.timeIntervalSince1970)) }
        return ImportedItem(title: i.title, modifiedAt: modified, credentials: i.credentials.map { credential($0, urls: urls) })
    }

    static func credential(_ c: ASImportableCredential, urls: [String]) -> ImportedCredential {
        switch c {
        case .basicAuthentication(let b):
            return ImportedCredentialPassword(username: b.userName?.value ?? "", password: b.password?.value ?? "", urls: urls)
        case .totp(let t):
            return ImportedCredentialTotp(
                secret: KotlinByteArray(data: t.secret), algorithmName: t.algorithm.rawValue,
                digits: Int32(t.digits), periodSeconds: Int32(t.period)
            )
        case .note(let n):
            return ImportedCredentialNote(text: n.content.value)
        case .creditCard(let k):
            return ImportedCredentialCard(
                number: k.number?.value ?? "", holder: k.fullName?.value ?? "",
                expiry: k.expiryDate?.value ?? "", code: k.verificationNumber?.value ?? ""
            )
        case .passkey(let p):
            // 秘密鍵は Kotlin へ渡さない(取り込まずに再登録の案内に入れる。鍵の形式は実機で確かめてから決める)
            return ImportedCredentialPasskey(relyingParty: p.relyingPartyIdentifier, username: p.userName)
        case .address: return ImportedCredentialUnsupported(kind: "address")
        case .apiKey: return ImportedCredentialUnsupported(kind: "apiKey")
        case .customFields: return ImportedCredentialUnsupported(kind: "customFields")
        case .driversLicense: return ImportedCredentialUnsupported(kind: "driversLicense")
        case .generatedPassword: return ImportedCredentialUnsupported(kind: "generatedPassword")
        case .identityDocument: return ImportedCredentialUnsupported(kind: "identityDocument")
        case .itemReference: return ImportedCredentialUnsupported(kind: "itemReference")
        case .passport: return ImportedCredentialUnsupported(kind: "passport")
        case .personName: return ImportedCredentialUnsupported(kind: "personName")
        case .sshKey: return ImportedCredentialUnsupported(kind: "sshKey")
        case .wifi: return ImportedCredentialUnsupported(kind: "wifi")
        @unknown default: return ImportedCredentialUnsupported(kind: "unknown")
        }
    }

    /// 受け取ったデータの形の記録(実機での確認 S-7 用)。件数・版・長さ・先頭の 1 バイトだけで、秘密そのものは入れない。
    static func diagnostics(_ data: ASExportedCredentialData, _ items: [ASImportableItem]) -> [String] {
        var kinds: [String: Int] = [:]
        var passkeyKeys: [String: Int] = [:]
        var totps: [String: Int] = [:]
        var expiries: [String: Int] = [:]
        var withURLs = 0
        var multi = 0
        for i in items {
            if !(i.scope?.urls ?? []).isEmpty { withURLs += 1 }
            if i.credentials.count > 1 { multi += 1 }
            for c in i.credentials {
                kinds[kindName(c), default: 0] += 1
                switch c {
                case .passkey(let p):
                    let head = p.key.first.map { String(format: "%02x", $0) } ?? "--"
                    passkeyKeys["len=\(p.key.count) head=\(head)", default: 0] += 1
                case .totp(let t):
                    totps["\(t.algorithm.rawValue)/\(t.digits)/\(t.period) secret=\(t.secret.count)B", default: 0] += 1
                case .creditCard(let k):
                    let e = k.expiryDate
                    expiries["\(e?.fieldType.rawValue ?? "nil") len=\(e?.value.count ?? 0)", default: 0] += 1
                default: break
                }
            }
        }
        func line(_ title: String, _ d: [String: Int]) -> String? {
            d.isEmpty ? nil : title + ": " + d.sorted { $0.key < $1.key }.map { "\($0.key)×\($0.value)" }.joined(separator: ", ")
        }
        return [
            "format=\(data.formatVersion.rawValue) accounts=\(data.accounts.count) items=\(items.count)",
            "items with urls=\(withURLs) with 2+ credentials=\(multi)",
            line("kinds", kinds), line("passkey key", passkeyKeys), line("totp", totps), line("card expiry", expiries),
        ].compactMap { $0 }
    }

    private static func kindName(_ c: ASImportableCredential) -> String {
        if case .unsupported(let u) = Kind(c) { return u }
        return String(describing: Kind(c))
    }

    private enum Kind {
        case password, totp, note, card, passkey, unsupported(String)

        init(_ c: ASImportableCredential) {
            switch CredentialExchangeMapper.credential(c, urls: []) {
            case is ImportedCredentialPassword: self = .password
            case is ImportedCredentialTotp: self = .totp
            case is ImportedCredentialNote: self = .note
            case is ImportedCredentialCard: self = .card
            case is ImportedCredentialPasskey: self = .passkey
            case let u as ImportedCredentialUnsupported: self = .unsupported(u.kind)
            default: self = .unsupported("unknown")
            }
        }
    }
}
#endif
