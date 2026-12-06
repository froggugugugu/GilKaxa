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

    private func query(_ account: String) -> [String: Any] {
        [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: service, kSecAttrAccount as String: account]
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

/// 生体で個人鍵を開ける口(shared/app の `BiometricUnlock`)。秘密は Keychain の項目のアクセス制御(`.biometryCurrentSet`)で守り、
/// 読み出しのときに OS が Face ID を確かめる。アプリ側の `evaluatePolicy` は、取り消し・ロックアウトを区別して
/// プロンプトを 1 回にするための前段で、その成功だけでは鍵を返さない。
/// 失敗・取り消し・生体登録の変更では nil を返し、呼び出し側(`UnlockGate`)は解錠しない。
/// 生体登録の変更は OS が項目を無効にする(読み出しが `errSecItemNotFound`)。`evaluatedPolicyDomainState` の比較は、
/// 認証の前に再設定の案内を出すための補助。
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

    /// 保存時と今で生体の登録が違うか(案内のための補助。OS も同じ変更で項目を無効にしている)。違えば鍵を捨てて記録する。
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

    /// 端末にパスコードが無い・生体が未登録などで守れないときは保存しない(次回は `isAvailable` が false になり、パスワードでの解錠になる)。
    func save(memberId: String, personalSecretKey: KotlinByteArray, adminSignSeed: KotlinByteArray?) {
        guard authenticator.canEvaluate(), let state = authenticator.domainState() else { return }
        let payload = SecretPayload.encode(personal: personalSecretKey.toData(), admin: adminSignSeed?.toData())
        guard store.write(payload, account: memberId) else {
            defaults.removeObject(forKey: domainKey(memberId))
            return
        }
        defaults.set(state, forKey: domainKey(memberId))
        BiometricInvalidation.set(false, memberId: memberId, defaults: defaults)
    }

    func load(memberId: String) async throws -> BiometricSecrets? {
        guard store.exists(account: memberId), !discardIfEnrollmentChanged(memberId: memberId) else { return nil }
        let context = LAContext()
        context.localizedFallbackTitle = "" // パスワードでの解錠は画面側に用意してある
        context.localizedReason = reason // 評価済みの context が切れていて OS が改めて求める場合の文言
        guard await authenticator.authenticate(reason: reason, context: context) == .success else { return nil }
        // 評価済みの context を渡すので通常は画面が二重に出ない。OS が項目のアクセス制御で Face ID を確かめる。
        // SecItemCopyMatching は OS の画面を待つ間スレッドを止めうるので、呼び出し元のスレッドの外で行う
        let store = self.store
        let read = await Task.detached { store.read(account: memberId, context: context) }.value
        context.invalidate()
        switch read {
        case .data(let data):
            guard let parts = SecretPayload.decode(data) else { return nil }
            // M1 で預けた項目は本体だけの置き場にある。読めたこの機会に、拡張と共有する置き場へ置き直す(ADR-018)
            store.shareIfNeeded(data, account: memberId)
            return BiometricSecrets(
                personalSecretKey: KotlinByteArray(data: parts.personal),
                adminSignSeed: parts.admin.map { KotlinByteArray(data: $0) }
            )
        case .invalidated:
            invalidate(memberId: memberId)
            return nil
        case .cancelled, .failed:
            return nil
        }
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
