import XCTest
@testable import GilKaxa

private actor SpyStore: CredentialIdentityStoring {
    private var enabled = true
    private var failing = false
    private(set) var sets: [CredentialIdentitySet] = []
    var replaced: [[CredentialIdentity]] { sets.map(\.logins) }
    private(set) var removed = 0
    func setEnabled(_ v: Bool) { enabled = v }
    func setFailing(_ v: Bool) { failing = v }
    func isEnabled() async -> Bool { enabled }
    func replaceAll(_ set: CredentialIdentitySet) async -> Bool {
        if failing { return false }
        sets.append(set)
        return true
    }
    func removeAll() async { removed += 1 }
}

/// OS の候補ストアへの登録(T110)。差し替えた候補ストアで、保管庫の中身とそろうことを確かめる。
@MainActor
final class CredentialIdentitySyncTests: XCTestCase {
    private let a = CredentialIdentity(recordId: "v/1", site: "https://a.example", username: "hanako")
    private let b = CredentialIdentity(recordId: "v/2", site: "https://b.example", username: "taro")

    func testSendsOnlyWhenContentsChange() async {
        let store = SpyStore()
        let sync = CredentialIdentitySync(store: store)
        sync.update([a])
        sync.update([a]) // 同じ中身は送らない(同期のたびに呼ばれる)
        sync.update([a, b])
        sync.update([b]) // 削除の後
        await sync.settle()
        let replaced = await store.replaced
        XCTAssertEqual(replaced, [[a], [a, b], [b]])
    }

    func testNothingIsSentWhileAutoFillIsOffAndItCatchesUpLater() async {
        let store = SpyStore()
        await store.setEnabled(false)
        let sync = CredentialIdentitySync(store: store)
        sync.update([a])
        await sync.settle()
        var replaced = await store.replaced
        XCTAssertTrue(replaced.isEmpty)
        // 設定でオンにした後の次の機会に、同じ中身でも送る
        await store.setEnabled(true)
        sync.update([a])
        await sync.settle()
        replaced = await store.replaced
        XCTAssertEqual(replaced, [[a]])
    }

    func testFailedReplaceIsRetriedNextTime() async {
        let store = SpyStore()
        await store.setFailing(true)
        let sync = CredentialIdentitySync(store: store)
        sync.update([a])
        await sync.settle()
        await store.setFailing(false)
        sync.update([a])
        await sync.settle()
        let replaced = await store.replaced
        XCTAssertEqual(replaced, [[a]])
    }

    func testClearRemovesEverythingAndTheNextUpdateSendsAgain() async {
        let store = SpyStore()
        let sync = CredentialIdentitySync(store: store)
        sync.update([a])
        sync.clear() // 端末の無効化・未導入に戻ったとき
        sync.update([a])
        await sync.settle()
        let removed = await store.removed
        let replaced = await store.replaced
        XCTAssertEqual(removed, 1)
        XCTAssertEqual(replaced, [[a], [a]])
    }

    /// パスキーの候補(T119)。ログインと一緒に全部を入れ替え、パスキーだけが変わっても送る。
    func testPasskeysAreSentTogetherAndAChangeInPasskeysAloneIsSent() async {
        let p1 = PasskeyCredentialIdentity(recordId: "v/9", relyingParty: "example.com", username: "hanako", credentialId: Data([1, 2]), userHandle: Data([3]))
        let p2 = PasskeyCredentialIdentity(recordId: "v/8", relyingParty: "example.com", username: "taro", credentialId: Data([4]), userHandle: Data([5]))
        let store = SpyStore()
        let sync = CredentialIdentitySync(store: store)
        sync.update([a], passkeys: [p1])
        sync.update([a], passkeys: [p1]) // 同じ中身は送らない
        sync.update([a], passkeys: [p1, p2]) // 拡張で作ったパスキーを取り込んだ後
        sync.update([a], passkeys: [])
        await sync.settle()
        let sets = await store.sets
        XCTAssertEqual(sets, [
            CredentialIdentitySet(logins: [a], passkeys: [p1]),
            CredentialIdentitySet(logins: [a], passkeys: [p1, p2]),
            CredentialIdentitySet(logins: [a], passkeys: []),
        ])
    }
}
