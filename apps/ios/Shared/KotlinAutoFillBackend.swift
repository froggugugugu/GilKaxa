import Foundation
import GkxApp
import LocalAuthentication

/// 拡張の本番の口: 共有の置き場を読み取り専用で開き、生体の口(Keychain)の鍵で解錠する(ADR-018)。
/// パスワードの KDF は回さず、通信もしない。開けないときは理由を問わず「本体を開いて解錠」に倒す。
struct KotlinAutoFillBackend: AutoFillBackend {
    var directory: () -> URL? = { SharedContainer.directory() }
    var authenticator: BiometricAuthenticating = LAContextAuthenticator()
    var store: BiometricSecretStore = KeychainSecretStore()
    var reason = "保管庫を解錠して自動入力します"

    func unlock() async -> AutoFillUnlockResult {
        guard let dir = directory(), let ready = AutoFillReader.companion.open(dataDirectory: dir.path) as? AutoFillOpenResultReady else { return .needsApp }
        let reader = ready.reader
        let account = reader.memberId
        // 本体でまだ生体の口に預けていない(M1 の項目が共有の置き場に移っていない場合を含む)・生体が使えない
        guard authenticator.canEvaluate(), store.exists(account: account) else {
            reader.close()
            return .needsApp
        }
        let context = LAContext()
        context.localizedFallbackTitle = "" // パスワードでの解錠は本体でだけ行う
        context.localizedReason = reason
        switch await authenticator.authenticate(reason: reason, context: context) {
        case .success: break
        case .cancelled: reader.close(); return .cancelled
        case .unavailable: reader.close(); return .needsApp
        case .failed: reader.close(); return .failed
        }
        let store = self.store
        let read = await Task.detached { store.read(account: account, context: context) }.value
        context.invalidate()
        switch read {
        case .data(let data):
            guard let parts = SecretPayload.decode(data),
                  let session = reader.unlock(personalSecretKey: KotlinByteArray(data: parts.personal))
            else { reader.close(); return .needsApp }
            return .unlocked(KotlinAutoFillVault(reader: reader, session: session))
        case .invalidated: reader.close(); return .needsApp // 生体の登録が変わった。本体でパスワードから預け直す
        case .cancelled: reader.close(); return .cancelled
        case .failed: reader.close(); return .failed
        }
    }
}

final class KotlinAutoFillVault: AutoFillVault {
    private let reader: AutoFillReader
    private let session: AutoFillSession

    init(reader: AutoFillReader, session: AutoFillSession) {
        self.reader = reader
        self.session = session
    }

    func candidates(for sites: [String]) -> [AutoFillCandidateModel] {
        session.candidates(serviceIdentifiers: sites).map {
            AutoFillCandidateModel(vaultId: $0.vaultId, itemId: $0.itemId, name: $0.name, username: $0.username, url: $0.url, matchesSite: $0.matchesSite)
        }
    }

    func value(vaultId: String, itemId: String) -> AutoFillValue? {
        session.credential(vaultId: vaultId, itemId: itemId).map { AutoFillValue(username: $0.username, password: $0.password) }
    }

    func value(recordId: String) -> AutoFillValue? {
        session.credential(recordId: recordId).map { AutoFillValue(username: $0.username, password: $0.password) }
    }

    var lastSyncedAt: Date? {
        reader.lastSyncedAtMillis.map { Date(timeIntervalSince1970: TimeInterval($0.int64Value) / 1000) }
    }

    func close() {
        session.close()
        reader.close()
    }
}
