import Foundation
import GkxApp
import LocalAuthentication

// 生体の口の部品(認証・Keychain の置き場・保存形式)は、自動入力拡張と共有するので `apps/ios/Shared/BiometricSecretStore.swift` にある(ADR-018)。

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
        reason: String = BiometryWording.unlockReason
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
