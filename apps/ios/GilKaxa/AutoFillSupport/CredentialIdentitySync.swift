import AuthenticationServices
import Foundation
import GkxApp

// OS の候補ストアへの登録(FR-019。T110)。
// キーボードの上の候補(QuickType バー)に出すには、サイトとユーザー名を OS に預けておく必要がある。
// 預けるのはサイトとユーザー名だけで、端末の中に平文で置かれる(2026-12-06 人間の決定 Q-M2-3)。パスワードは預けない。
// 何を載せるかは Kotlin(`UnlockedVault.autoFillIdentities`)が決め、ここは OS へ写すだけにする。

/// 候補の 1 件(Kotlin の `AutoFillIdentity` の写し)。`recordId` は拡張へ戻ってくる識別子。
struct CredentialIdentity: Equatable {
    let recordId: String
    let site: String
    let username: String
    /// ワンタイムコードの設定があるか(コードの欄の候補にも載せる。iOS 18 以降)。
    var hasOneTimeCode = false
}

/// パスキーの候補の 1 件(Kotlin の `PasskeyIdentity` の写し。FR-017)。秘密鍵は含まない。
/// サイトは RP ID(URL ではない)。`recordId` は拡張へ戻ってくる識別子。
struct PasskeyCredentialIdentity: Equatable {
    let recordId: String
    let relyingParty: String
    let username: String
    let credentialId: Data
    let userHandle: Data
}

/// OS の候補ストアに預ける一式(入れ替えは全部まとめて行う)。
struct CredentialIdentitySet: Equatable {
    var logins: [CredentialIdentity] = []
    var passkeys: [PasskeyCredentialIdentity] = []
}

/// OS の候補ストアの口(テストでは差し替える)。
protocol CredentialIdentityStoring {
    /// 設定アプリで GilKaxa が自動入力に選ばれているか(選ばれていなければ、預けても使われない)。
    func isEnabled() async -> Bool
    /// 全部を入れ替える。失敗したら false。
    func replaceAll(_ set: CredentialIdentitySet) async -> Bool
    func removeAll() async
}

struct SystemCredentialIdentityStore: CredentialIdentityStoring {
    func isEnabled() async -> Bool { await ASCredentialIdentityStore.shared.state().isEnabled }

    func replaceAll(_ set: CredentialIdentitySet) async -> Bool {
        let identities = set.logins
        var list: [any ASCredentialIdentity] = identities.map {
            ASPasswordCredentialIdentity(
                serviceIdentifier: ASCredentialServiceIdentifier(identifier: $0.site, type: .URL),
                user: $0.username, recordIdentifier: $0.recordId
            )
        }
        if #available(iOS 18.0, macOS 15.0, *) {
            // コードの欄の候補(FR-016)。預けるのはサイトと表示用の名前だけで、コードの設定は預けない
            list += identities.filter(\.hasOneTimeCode).map {
                ASOneTimeCodeCredentialIdentity(
                    serviceIdentifier: ASCredentialServiceIdentifier(identifier: $0.site, type: .URL),
                    label: $0.username.isEmpty ? $0.site : $0.username, recordIdentifier: $0.recordId
                )
            }
        }
        // パスキーの候補(FR-017)。預けるのはサイト(RP ID)・ユーザー名・クレデンシャル ID・ユーザーハンドルで、秘密鍵は預けない
        list += set.passkeys.map {
            ASPasskeyCredentialIdentity(
                relyingPartyIdentifier: $0.relyingParty, userName: $0.username,
                credentialID: $0.credentialId, userHandle: $0.userHandle, recordIdentifier: $0.recordId
            )
        }
        do {
            try await ASCredentialIdentityStore.shared.replaceCredentialIdentities(list)
            return true
        } catch {
            return false
        }
    }

    func removeAll() async { try? await ASCredentialIdentityStore.shared.removeAllCredentialIdentities() }
}

#if DEBUG && os(macOS)
/// 何もしない口(macOS の単体テストのホスト用。`CredentialIdentitySync.systemStore`)。
struct InertCredentialIdentityStore: CredentialIdentityStoring {
    func isEnabled() async -> Bool { false }
    func replaceAll(_ set: CredentialIdentitySet) async -> Bool { false }
    func removeAll() async {}
}
#endif

/// 保管庫の中身と OS の候補ストアをそろえる。
/// - 解錠中に、同期の状態が変わるたび(編集・同期・取り込みの後)に呼ぶ。中身が前回と同じなら OS へは送らない
/// - ロックでは消さない(ロック中も候補は出て、選ぶと拡張が生体を求める)
/// - 端末がこの保管庫を使えなくなったとき(未導入・端末鍵が無い・端末の無効化)は全部消す
@MainActor
final class CredentialIdentitySync {
    private let store: CredentialIdentityStoring
    private var lastSent: CredentialIdentitySet?
    private var running: Task<Void, Never>?

    init(store: CredentialIdentityStoring = CredentialIdentitySync.systemStore()) { self.store = store }

    /// 本番の口(OS の候補ストア)。macOS の単体テストのホストでは、利用者の Mac の候補ストアに触れない口にする。
    nonisolated static func systemStore() -> CredentialIdentityStoring {
        #if DEBUG && os(macOS)
        if DebugLaunch.isHostingTests { return InertCredentialIdentityStore() }
        #endif
        return SystemCredentialIdentityStore()
    }

    /// 設定アプリで GilKaxa が自動入力に選ばれているか(導入の後半の案内が Kotlin に渡す)。
    func isEnabled() async -> Bool { await store.isEnabled() }

    /// 前の反映が終わってから次を行う(順序が入れ替わらないようにする)。
    private func enqueue(_ work: @escaping @MainActor () async -> Void) {
        let previous = running
        running = Task { @MainActor in
            await previous?.value
            await work()
        }
    }

    func update(_ identities: [CredentialIdentity], passkeys: [PasskeyCredentialIdentity] = []) {
        let set = CredentialIdentitySet(logins: identities, passkeys: passkeys)
        enqueue { [self] in
            guard set != lastSent, await store.isEnabled() else { return }
            if await store.replaceAll(set) { lastSent = set }
        }
    }

    func clear() {
        enqueue { [self] in
            await store.removeAll()
            lastSent = nil
        }
    }

    /// 積んだ反映が終わるのを待つ(テスト用)。
    func settle() async { await running?.value }
}

extension UnlockedVault {
    /// OS の候補ストアに載せる一覧(Kotlin が決める)。
    var credentialIdentities: [CredentialIdentity] {
        autoFillIdentities().map { CredentialIdentity(recordId: $0.recordId, site: $0.site, username: $0.username, hasOneTimeCode: $0.hasOneTimeCode) }
    }

    /// OS の候補ストアに載せるパスキーの一覧(Kotlin が決める。拡張から取り込んだものを含む)。
    var passkeyCredentialIdentities: [PasskeyCredentialIdentity] {
        passkeyIdentities().map {
            PasskeyCredentialIdentity(
                recordId: $0.recordId, relyingParty: $0.relyingParty, username: $0.username,
                credentialId: $0.credentialId.toData(), userHandle: $0.userHandle.toData()
            )
        }
    }
}
