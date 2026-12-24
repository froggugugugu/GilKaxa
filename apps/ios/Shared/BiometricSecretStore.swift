import Foundation
import GkxApp
import LocalAuthentication

// 本体と自動入力拡張の両方のターゲットに入るファイル(`apps/ios/Shared`。ADR-018)。
// 生体の口(Face ID で守った Keychain の項目)を、本体は預けて読み、拡張は読むだけに使う。

// MARK: - 生体認証の口(LAContext)

enum BiometricAuthResult: Equatable {
    case success
    case cancelled
    case failed
    case unavailable
}

protocol BiometricAuthenticating {
    /// 生体(Face ID / Touch ID)が登録済みで使えるか。
    func canEvaluate() -> Bool
    /// 生体の登録の状態を表す不透明な値。登録の追加・削除で変わる。
    /// 判定には使わない(登録の変更による無効化は Keychain の `.biometryCurrentSet` が行う)。再設定の案内を先に出すための補助。
    func domainState() -> Data?
    /// [context] で Face ID を評価する。成功した [context] は Keychain の読み出し(`kSecUseAuthenticationContext`)にそのまま渡す。
    /// ここでの成功だけでは秘密は出てこない(OS が Keychain の項目のアクセス制御で Face ID を確かめる)。
    func authenticate(reason: String, context: LAContext) async -> BiometricAuthResult
}

struct LAContextAuthenticator: BiometricAuthenticating {
    func canEvaluate() -> Bool {
        LAContext().canEvaluatePolicy(.deviceOwnerAuthenticationWithBiometrics, error: nil)
    }

    func domainState() -> Data? {
        let context = LAContext()
        guard context.canEvaluatePolicy(.deviceOwnerAuthenticationWithBiometrics, error: nil) else { return nil }
        return context.evaluatedPolicyDomainState
    }

    func authenticate(reason: String, context: LAContext) async -> BiometricAuthResult {
        var error: NSError?
        guard context.canEvaluatePolicy(.deviceOwnerAuthenticationWithBiometrics, error: &error) else { return .unavailable }
        do {
            let ok = try await context.evaluatePolicy(.deviceOwnerAuthenticationWithBiometrics, localizedReason: reason)
            return ok ? .success : .failed
        } catch let e as LAError {
            switch e.code {
            case .userCancel, .appCancel, .systemCancel: return .cancelled
            case .biometryNotAvailable, .biometryNotEnrolled, .biometryLockout: return .unavailable
            default: return .failed
            }
        } catch {
            return .failed
        }
    }
}

// MARK: - 鍵の置き場(Keychain)

/// Keychain からの読み出しの結果。
enum BiometricSecretRead: Equatable {
    case data(Data)
    /// 項目が無い、または OS が無効にした(生体の登録の変更。`.biometryCurrentSet`)。設定し直すしかない。
    case invalidated
    /// 利用者が OS の Face ID の画面を取り消した。
    case cancelled
    /// Face ID が通らなかった・その他の失敗。項目は残す(もう一度試せる)。
    case failed
}

protocol BiometricSecretStore {
    func exists(account: String) -> Bool
    /// 生体で守って保存する。端末にパスコードや生体の登録が無いなどで守れないときは保存せず false。
    func write(_ data: Data, account: String) -> Bool
    /// [context] を `kSecUseAuthenticationContext` に渡して読む。Face ID を確かめるのは OS(項目のアクセス制御)。
    func read(account: String, context: LAContext) -> BiometricSecretRead
    func delete(account: String)
    /// 読めた秘密が拡張と共有する置き場に無ければ、そこへ置き直す(M1 で預けた項目の移行)。既定は何もしない。
    func shareIfNeeded(_ data: Data, account: String)
}

extension BiometricSecretStore {
    func shareIfNeeded(_ data: Data, account: String) {}
}

/// 生体解錠の秘密の置き場。項目には `SecAccessControl`(`WhenPasscodeSetThisDeviceOnly` + `.biometryCurrentSet`)を付ける。
/// - 読み出しは OS が Face ID を要求する(アプリの `evaluatePolicy` の真偽値を書き換えても、`SecItemCopyMatching` を直接呼んでも出てこない)
/// - 生体の登録を追加・削除すると OS が項目を無効にする
/// - パスコードを外すと OS が項目を消す
/// 暫定の強化(ADR-003 の代替案「Keychain のアクセス制御のみ」)。Secure Enclave で包む本命は T32。
struct KeychainSecretStore: BiometricSecretStore {
    var service: String = "app.gilkaxa.biometric-secrets"
    /// 自動入力拡張と共有するアクセスグループ(App Group の名前。ADR-018)。nil なら本体だけの項目にする。
    var accessGroup: String? = SharedContainer.appGroup

    /// どの問い合わせにも data protection keychain の指定を付ける(ADR-022 (a))。
    /// macOS は指定が無いと利用者のログイン Keychain を使い、生体のアクセス制御とアクセスグループが効かない。iOS は無視する。
    private func query(_ account: String) -> [String: Any] {
        [
            kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service, kSecAttrAccount as String: account,
            kSecUseDataProtectionKeychain as String: true,
        ]
    }

    func exists(account: String) -> Bool {
        // 属性だけを問い合わせる。Face ID の画面は出さない(出す必要があれば失敗させる)
        let silent = LAContext()
        silent.interactionNotAllowed = true
        var q = query(account)
        q[kSecReturnAttributes as String] = true
        q[kSecUseAuthenticationContext as String] = silent
        let status = SecItemCopyMatching(q as CFDictionary, nil)
        return status == errSecSuccess || status == errSecInteractionNotAllowed
    }

    func write(_ data: Data, account: String) -> Bool {
        // 既存の項目のアクセス制御は書き換えられないので、消してから足す
        delete(account: account)
        var error: Unmanaged<CFError>?
        guard let access = SecAccessControlCreateWithFlags(
            nil, kSecAttrAccessibleWhenPasscodeSetThisDeviceOnly, .biometryCurrentSet, &error
        ) else { return false }
        var q = query(account)
        q[kSecValueData as String] = data
        q[kSecAttrAccessControl as String] = access
        if let accessGroup {
            var sharedQuery = q
            sharedQuery[kSecAttrAccessGroup as String] = accessGroup
            let status = SecItemAdd(sharedQuery as CFDictionary, nil)
            if status == errSecSuccess { return true }
            // App Group のエンタイトルメントが無い署名では共有の置き場に書けない。本体だけの項目として置く(拡張からは使えない)
            guard status == errSecMissingEntitlement else { return false }
        }
        return SecItemAdd(q as CFDictionary, nil) == errSecSuccess
    }

    /// 共有の置き場にこの項目があるか(属性だけ。Face ID の画面は出さない)。
    private func existsInSharedGroup(account: String) -> Bool {
        guard let accessGroup else { return true }
        let silent = LAContext()
        silent.interactionNotAllowed = true
        var q = query(account)
        q[kSecAttrAccessGroup as String] = accessGroup
        q[kSecReturnAttributes as String] = true
        q[kSecUseAuthenticationContext as String] = silent
        let status = SecItemCopyMatching(q as CFDictionary, nil)
        return status == errSecSuccess || status == errSecInteractionNotAllowed
    }

    func shareIfNeeded(_ data: Data, account: String) {
        if !existsInSharedGroup(account: account) { _ = write(data, account: account) }
    }

    func read(account: String, context: LAContext) -> BiometricSecretRead {
        var q = query(account)
        q[kSecReturnData as String] = true
        q[kSecMatchLimit as String] = kSecMatchLimitOne
        q[kSecUseAuthenticationContext as String] = context
        var out: CFTypeRef?
        switch SecItemCopyMatching(q as CFDictionary, &out) {
        case errSecSuccess:
            guard let data = out as? Data else { return .failed }
            return .data(data)
        case errSecItemNotFound: return .invalidated
        case errSecUserCanceled: return .cancelled
        default: return .failed // errSecAuthFailed(顔の不一致)・errSecInteractionNotAllowed など
        }
    }

    func delete(account: String) { SecItemDelete(query(account) as CFDictionary) }
}

// MARK: - 保存形式と ByteArray の変換

/// `[版 1][個人鍵の長さ][個人鍵][管理者シードの長さ(0 = 無し)][管理者シード]`。
enum SecretPayload {
    static func encode(personal: Data, admin: Data?) -> Data {
        var out = Data([1, UInt8(personal.count)])
        out.append(personal)
        out.append(UInt8(admin?.count ?? 0))
        if let admin { out.append(admin) }
        return out
    }

    static func decode(_ data: Data) -> (personal: Data, admin: Data?)? {
        let b = [UInt8](data)
        guard b.count >= 3, b[0] == 1 else { return nil }
        let pl = Int(b[1])
        guard pl > 0, b.count >= 2 + pl + 1 else { return nil }
        let personal = Data(b[2..<(2 + pl)])
        let al = Int(b[2 + pl])
        guard b.count == 3 + pl + al else { return nil }
        return (personal, al == 0 ? nil : Data(b[(3 + pl)...]))
    }
}

extension KotlinByteArray {
    convenience init(data: Data) {
        self.init(size: Int32(data.count))
        for (i, byte) in data.enumerated() { set(index: Int32(i), value: Int8(bitPattern: byte)) }
    }

    func toData() -> Data {
        Data((0..<Int(size)).map { UInt8(bitPattern: get(index: Int32($0))) })
    }
}
