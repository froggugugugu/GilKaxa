import GkxApp
import XCTest
@testable import GilKaxa

/// Swift から shared/app の組み立ての入口(`AppFactory`。T50)を呼べることの確認。DB は一時ディレクトリに置く。
@MainActor
final class AppFactoryBridgeTests: XCTestCase {
    private var dirs: [URL] = []

    private func tempDir() -> String {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("gkx-\(UUID().uuidString)", isDirectory: true)
        dirs.append(url)
        return url.path
    }

    override func tearDown() {
        for d in dirs { try? FileManager.default.removeItem(at: d) }
        dirs = []
        super.tearDown()
    }

    /// 空のディレクトリで起動すると未導入と判定され、導入フローが招待 QR の読み取り待ちから始まる。
    func testFreshDirectoryIsNotEnrolled() throws {
        let dir = tempDir()
        let factory = AppFactory(dataDirectory: dir)
        try factory.prepareCrypto()
        try factory.openStorage()
        let runtime = try factory.launch()
        guard let notEnrolled = runtime.currentState as? AppStateNotEnrolled else {
            return XCTFail("未導入のはず: \(runtime.currentState)")
        }
        XCTAssertTrue(notEnrolled.setup.onboarding.state is OnboardingStateAwaitingInvite)
        XCTAssertTrue(FileManager.default.fileExists(atPath: dir + "/" + AppFactory.companion.DB_FILE_NAME))
        // 導入を終えていないのに完了は呼べない
        let r = notEnrolled.setup.finishOnboarding()
        XCTAssertTrue((r as? AppResultErr)?.error is AppErrorInvalidState)
        runtime.close()
        XCTAssertTrue(runtime.currentState is AppStateClosed)
    }

    /// `StateFlow` の購読はコールバックの口(`watchState`)で受け取る。最初に現在の値がメインスレッドで届く。
    func testWatchStateDeliversOnMainThread() throws {
        let runtime = try AppFactory(dataDirectory: tempDir()).launch()
        let first = expectation(description: "現在の状態が届く")
        let closed = expectation(description: "Closed が届く")
        var seen: [AppState] = []
        let watch = runtime.watchState { state in
            XCTAssertTrue(Thread.isMainThread)
            seen.append(state)
            if state is AppStateNotEnrolled { first.fulfill() }
            if state is AppStateClosed { closed.fulfill() }
        }
        wait(for: [first], timeout: 5)
        runtime.close()
        wait(for: [closed], timeout: 5)
        watch.cancel()
        XCTAssertFalse(watch.isActive)
        XCTAssertEqual(seen.count, 2)
    }

    /// DI の各段が AppFactory を段ごとに呼び、最後に未導入の状態を持つ。
    func testContainerBootsThroughFactory() {
        let container = AppContainer(factory: .make(dataDirectory: tempDir()), router: AppRouter(phase: .onboarding))
        XCTAssertEqual(container.bootLog, [.platform, .crypto, .storage, .sync, .app])
        XCTAssertTrue(container.app?.state is AppStateNotEnrolled)
        container.app?.runtime?.close()
    }

    /// 仮の端末鍵(Keychain。Secure Enclave は使わない。M1 の実機検証前の暫定で、T32 で置き換える)が、
    /// アプリをホストにした環境で保存・署名・削除できる(Kotlin の iOS テストは Keychain を使えないため、ここで確かめる)。
    func testProvisionalKeychainDeviceKeyVault() throws {
        try TestKeychain.requireUsable()
        let service = "app.gilkaxa.test.\(UUID().uuidString)"
        let vault = KeychainDeviceKeyVault(service: service)
        let deviceId = UUID().uuidString.lowercased()
        XCTAssertFalse(vault.contains(deviceId: deviceId))
        let pk = vault.createKey(deviceId: deviceId)
        XCTAssertEqual(pk.size, 32)
        XCTAssertTrue(vault.contains(deviceId: deviceId))
        let message = KotlinByteArray(size: 5)
        let sig = vault.sign(deviceId: deviceId, message: message)
        XCTAssertEqual(sig.size, 64)
        // 別のインスタンス(再起動の代わり)からも同じ鍵で署名できる(Ed25519 は決定論的)
        let again = KeychainDeviceKeyVault(service: service)
        let sig2 = again.sign(deviceId: deviceId, message: message)
        XCTAssertEqual((0..<64).map { sig.get(index: $0) }, (0..<64).map { sig2.get(index: $0) })
        vault.remove(deviceId: deviceId)
        XCTAssertFalse(vault.contains(deviceId: deviceId))
    }

    /// シークレットキーの保管先(Keychain。この端末だけ・ロック解除中だけ)が、保存・上書き・読み出し・削除できる。
    func testKeychainSecretKeyStore() throws {
        try TestKeychain.requireUsable()
        let service = "app.gilkaxa.test.\(UUID().uuidString)"
        let store = KeychainSecretKeyStore(service: service)
        let member = UUID().uuidString.lowercased()
        XCTAssertNil(store.load(memberId: member))
        store.save(memberId: member, secretKey: "ABCDE-FGHJK")
        store.save(memberId: member, secretKey: "ABCDE-FGHJK-MNPQR")
        // 別のインスタンス(再起動の代わり)からも読める。上書きした値が残る
        XCTAssertEqual(KeychainSecretKeyStore(service: service).load(memberId: member), "ABCDE-FGHJK-MNPQR")
        XCTAssertNil(store.load(memberId: UUID().uuidString.lowercased()))
        store.remove(memberId: member)
        XCTAssertNil(store.load(memberId: member))
        store.remove(memberId: member) // 無くても失敗しない
    }
}
