import Foundation
import GkxApp
import LocalAuthentication

/// 拡張の本番の口: 共有の置き場を読み取り専用で開き、生体の口(Keychain)の鍵で解錠する(ADR-018)。
/// パスワードの KDF は回さず、通信もしない。開けないときは理由を問わず「本体を開いて解錠」に倒す。
struct KotlinAutoFillBackend: AutoFillBackend {
    var directory: () -> URL? = {
        #if DEBUG
        // S-4 の計測用の置き場があるあいだは、そこ(合成のログイン)を読む(`SpikeS4.swift`)
        if SpikeS4.isActive { return SpikeS4.directory() }
        #endif
        return SharedContainer.directory()
    }
    var authenticator: BiometricAuthenticating = LAContextAuthenticator()
    var store: BiometricSecretStore = KeychainSecretStore()
    var reason = "保管庫を解錠して自動入力します"

    func unlock() async -> AutoFillUnlockResult {
        guard let dir = directory(), let ready = Self.measured("DB を開く", { AutoFillReader.companion.open(dataDirectory: dir.path) }) as? AutoFillOpenResultReady else { return .needsApp }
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
        let read = await Task.detached { Self.measured("生体の口から読む", { store.read(account: account, context: context) }) }.value
        context.invalidate()
        switch read {
        case .data(let data):
            guard let parts = SecretPayload.decode(data),
                  let session = Self.measured("鍵で開く", { reader.unlock(personalSecretKey: KotlinByteArray(data: parts.personal)) })
            else { reader.close(); return .needsApp }
            return .unlocked(KotlinAutoFillVault(reader: reader, session: session))
        case .invalidated: reader.close(); return .needsApp // 生体の登録が変わった。本体でパスワードから預け直す
        case .cancelled: reader.close(); return .cancelled
        case .failed: reader.close(); return .failed
        }
    }

    /// DEBUG では時間を S-4 の記録に残す(`SpikeS4.swift`)。Release ではそのまま実行するだけ。
    static func measured<T>(_ name: String, _ work: () -> T) -> T {
        #if DEBUG
        return SpikeS4.Recorder.shared.time(name, work)
        #else
        return work()
        #endif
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
        let list = KotlinAutoFillBackend.measured("候補の一覧を作る(全件の復号)") {
            session.candidates(serviceIdentifiers: sites).map {
                AutoFillCandidateModel(vaultId: $0.vaultId, itemId: $0.itemId, name: $0.name, username: $0.username, url: $0.url, matchesSite: $0.matchesSite, hasOneTimeCode: $0.hasOneTimeCode)
            }
        }
        #if DEBUG
        SpikeS4.Recorder.shared.set("候補の件数", "\(list.count)")
        SpikeS4.Recorder.shared.memory("一覧の後")
        #endif
        return list
    }

    func value(vaultId: String, itemId: String) -> AutoFillValue? {
        KotlinAutoFillBackend.measured("選んだ 1 件の値を出す") {
            session.credential(vaultId: vaultId, itemId: itemId).map { AutoFillValue(username: $0.username, password: $0.password) }
        }
    }

    func value(recordId: String) -> AutoFillValue? {
        session.credential(recordId: recordId).map { AutoFillValue(username: $0.username, password: $0.password) }
    }

    func oneTimeCode(vaultId: String, itemId: String) -> String? { session.oneTimeCode(vaultId: vaultId, itemId: itemId) }

    func oneTimeCode(recordId: String) -> String? { session.oneTimeCode(recordId: recordId) }

    func passkeyCandidates(relyingParty: String, allowed: [Data]) -> [PasskeyCandidateModel] {
        session.passkeyCandidates(rpId: relyingParty, allowedCredentialIds: allowed.map { KotlinByteArray(data: $0) }).map {
            PasskeyCandidateModel(recordId: $0.recordId, name: $0.name, username: $0.username, relyingParty: $0.relyingParty)
        }
    }

    func passkeyAssertion(recordId: String, request: PasskeyRequest) -> PasskeyAssertionValue? {
        // サイト(RP ID)と clientDataHash は OS が渡した値のまま Kotlin へ渡す。署名は Kotlin が行う
        session.passkeyAssertion(recordId: recordId, rpId: request.relyingParty, clientDataHash: KotlinByteArray(data: request.clientDataHash)).map {
            PasskeyAssertionValue(
                userHandle: $0.userHandle.toData(), relyingParty: request.relyingParty, signature: $0.signature.toData(),
                clientDataHash: request.clientDataHash, authenticatorData: $0.authenticatorData.toData(), credentialId: $0.credentialId.toData()
            )
        }
    }

    func registerPasskey(_ request: PasskeyRegistrationRequest) -> PasskeySaveResult {
        // サイト(RP ID)・ユーザー名・ユーザーハンドルは OS が渡した値のまま Kotlin へ渡す。鍵を作るのも置くのも Kotlin
        let outcome = session.registerPasskey(
            rpId: request.relyingParty, userName: request.userName, userHandle: KotlinByteArray(data: request.userHandle),
            excludedCredentialIds: request.excludedCredentialIds.map { KotlinByteArray(data: $0) }
        )
        switch outcome {
        case let ok as PasskeyRegistrationOutcomeRegistered:
            return .registered(PasskeyRegistrationValue(
                recordId: ok.result.recordId, relyingParty: request.relyingParty, userName: request.userName, userHandle: request.userHandle,
                clientDataHash: request.clientDataHash, credentialId: ok.result.credentialId.toData(), attestationObject: ok.result.attestationObject.toData()
            ))
        case is PasskeyRegistrationOutcomeExcluded: return .excluded
        case is PasskeyRegistrationOutcomeUnavailable: return .unavailable
        default: return .failed
        }
    }

    var lastSyncedAt: Date? {
        reader.lastSyncedAtMillis.map { Date(timeIntervalSince1970: TimeInterval($0.int64Value) / 1000) }
    }

    func close() {
        session.close()
        reader.close()
    }
}
