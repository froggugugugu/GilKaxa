import Foundation
import GkxApp
import LocalAuthentication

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
    /// 生体の登録の状態を表す不透明な値。登録の追加・削除で変わる(`.biometryCurrentSet` 相当の検知)。
    func domainState() -> Data?
    func authenticate(reason: String) async -> BiometricAuthResult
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

    func authenticate(reason: String) async -> BiometricAuthResult {
        let context = LAContext()
        context.localizedFallbackTitle = "" // パスワードでの解錠は画面側に用意してある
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

protocol BiometricSecretStore {
    func exists(account: String) -> Bool
    func write(_ data: Data, account: String) -> Bool
    func read(account: String) -> Data?
    func delete(account: String)
}

struct KeychainSecretStore: BiometricSecretStore {
    var service: String = "app.gilkaxa.biometric-secrets"

    private func query(_ account: String) -> [String: Any] {
        [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service, kSecAttrAccount as String: account]
    }

    func exists(account: String) -> Bool {
        var q = query(account)
        q[kSecReturnData as String] = false
        return SecItemCopyMatching(q as CFDictionary, nil) == errSecSuccess
    }

    func write(_ data: Data, account: String) -> Bool {
        delete(account: account)
        var q = query(account)
        q[kSecValueData as String] = data
        q[kSecAttrAccessible as String] = kSecAttrAccessibleWhenUnlockedThisDeviceOnly
        return SecItemAdd(q as CFDictionary, nil) == errSecSuccess
    }

    func read(account: String) -> Data? {
        var q = query(account)
        q[kSecReturnData as String] = true
        q[kSecMatchLimit as String] = kSecMatchLimitOne
        var out: CFTypeRef?
        guard SecItemCopyMatching(q as CFDictionary, &out) == errSecSuccess else { return nil }
        return out as? Data
    }

    func delete(account: String) { SecItemDelete(query(account) as CFDictionary) }
}

// MARK: - 生体登録の変更の記録

/// 生体の登録が変わって鍵を捨てたことの記録。解錠画面が「再設定の案内」を出すのに使う(アプリを閉じても残る)。
enum BiometricInvalidation {
    private static func key(_ memberId: String) -> String { "gkx.biometricInvalidated.\(memberId)" }
    static func isInvalidated(memberId: String, defaults: UserDefaults = .standard) -> Bool { defaults.bool(forKey: key(memberId)) }
    static func set(_ value: Bool, memberId: String, defaults: UserDefaults = .standard) {
        if value { defaults.set(true, forKey: key(memberId)) } else { defaults.removeObject(forKey: key(memberId)) }
    }
}

// MARK: - BiometricUnlock の Swift 実装

/// 生体で個人鍵を開ける口(shared/app の `BiometricUnlock`)。Face ID(LAContext)に成功したときだけ鍵を返す。
/// 失敗・取り消し・生体登録の変更では nil を返し、呼び出し側(`UnlockGate`)は解錠しない。
/// 鍵の置き場は Keychain。生体登録の変更は `evaluatedPolicyDomainState` の変化で検知して鍵を捨てる。
final class FaceIDBiometricUnlock: NSObject, BiometricUnlock {
    static let shared = FaceIDBiometricUnlock()

    private let authenticator: BiometricAuthenticating
    private let store: BiometricSecretStore
    private let defaults: UserDefaults
    private let reason: String

    init(
        authenticator: BiometricAuthenticating = LAContextAuthenticator(),
        store: BiometricSecretStore = KeychainSecretStore(),
        defaults: UserDefaults = .standard,
        reason: String = "保管庫を解錠します"
    ) {
        self.authenticator = authenticator
        self.store = store
        self.defaults = defaults
        self.reason = reason
    }

    private func domainKey(_ memberId: String) -> String { "gkx.biometricDomain.\(memberId)" }

    /// 保存時と今で生体の登録が違うか。違えば鍵を捨てて記録する。
    /// 今の状態が取れないとき(ロックアウトなど一時的に使えない)は、登録が変わったとは判断しない。
    private func discardIfEnrollmentChanged(memberId: String) -> Bool {
        guard store.exists(account: memberId), let current = authenticator.domainState() else { return false }
        if defaults.data(forKey: domainKey(memberId)) == current { return false }
        invalidate(memberId: memberId)
        return true
    }

    private func invalidate(memberId: String) {
        store.delete(account: memberId)
        defaults.removeObject(forKey: domainKey(memberId))
        BiometricInvalidation.set(true, memberId: memberId, defaults: defaults)
    }

    // MARK: BiometricUnlock

    func isAvailable(memberId: String) -> Bool {
        store.exists(account: memberId) && !discardIfEnrollmentChanged(memberId: memberId) && authenticator.canEvaluate()
    }

    func save(memberId: String, personalSecretKey: KotlinByteArray, adminSignSeed: KotlinByteArray?) {
        guard authenticator.canEvaluate(), let state = authenticator.domainState() else { return }
        let payload = SecretPayload.encode(personal: personalSecretKey.toData(), admin: adminSignSeed?.toData())
        guard store.write(payload, account: memberId) else { return }
        defaults.set(state, forKey: domainKey(memberId))
        BiometricInvalidation.set(false, memberId: memberId, defaults: defaults)
    }

    func load(memberId: String) async throws -> BiometricSecrets? {
        guard store.exists(account: memberId), !discardIfEnrollmentChanged(memberId: memberId) else { return nil }
        guard await authenticator.authenticate(reason: reason) == .success else { return nil }
        // 認証の最中に登録が変わった場合に備えて、もう一度確かめる
        if discardIfEnrollmentChanged(memberId: memberId) { return nil }
        guard let data = store.read(account: memberId), let parts = SecretPayload.decode(data) else { return nil }
        return BiometricSecrets(
            personalSecretKey: KotlinByteArray(data: parts.personal),
            adminSignSeed: parts.admin.map { KotlinByteArray(data: $0) }
        )
    }

    func remove(memberId: String) {
        store.delete(account: memberId)
        defaults.removeObject(forKey: domainKey(memberId))
    }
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
