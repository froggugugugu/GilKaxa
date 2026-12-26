import XCTest
@testable import GilKaxa

/// Mac の単体テストは利用者の Mac の上で動く。テストのホストとして起動したアプリが、実データの置き場・候補ストアに触れないことを確かめる。
@MainActor
final class MacHostSafetyTests: XCTestCase {
    func testAppKnowsItIsHostingTests() {
        XCTAssertTrue(DebugLaunch.isHostingTests, "テストのホストでは、アプリは本物の組み立てを作らない(GilKaxaApp)")
    }

    func testUnsignedBuildDoesNotUseTheSharedContainer() throws {
        // 署名なしのビルドには App Group のエンタイトルメントが無い。macOS の containerURL は場所を返してしまうので、使わないこと
        try XCTSkipIf(SharedContainer.hasAppGroupEntitlement, "署名した版(App Group あり)では対象外")
        XCTAssertNil(SharedContainer.directory())
    }

    func testCredentialIdentityStoreIsInertWhileHostingTests() async {
        let store = CredentialIdentitySync.systemStore()
        XCTAssertTrue(store is InertCredentialIdentityStore)
        let enabled = await store.isEnabled()
        XCTAssertFalse(enabled)
    }
}
