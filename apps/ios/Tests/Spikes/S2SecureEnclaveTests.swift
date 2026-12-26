// 実機・iOS のスパイク。macOS のテストには入れない(Mac の Keychain・Secure Enclave に触れないため。ADR-021 / ADR-022)
#if os(iOS)
import Security
import XCTest

/// スパイク S-2: Secure Enclave の P-256 鍵で 32 バイトの秘密を ECIES で包み、`.biometryCurrentSet` の鍵が
/// Face ID の登録の変更で使えなくなるかを実機で確かめる(`docs/spikes/S-2.md`、ADR-003)。
///
/// 暗号は OS の標準 API だけを使う(Secure Enclave の鍵の生成と `SecKeyCreateEncryptedData` の ECIES)。
/// 実機専用(シミュレータに Secure Enclave は無いので Skip)。手順は 3 段で、1 段ずつ `-only-testing` で実行する。
///
/// 1. `test1_createKeyAndWrap` — 鍵を作って包み、その場で開く(Face ID を求められるので成功させる)
/// 2. (人間)Face ID の登録を変える(「もう一つの容姿をセットアップ」を追加する)
/// 3. `test2_unwrapAfterEnrollmentChange` — 開けないこと(鍵が消える、または復号が失敗する)を確かめる
/// 4. `test3_cleanup` — 鍵と保存した値を消す
///
/// 実行: `make ios-spike-s2 STEP=1|2|3 IOS_DEVICE=<UDID>`
final class S2SecureEnclaveTests: XCTestCase {
    private static let tag = Data("app.gilkaxa.spike.s2".utf8)
    private static let blobKey = "gkx.spike.s2.blob"
    private static let algorithm = SecKeyAlgorithm.eciesEncryptionCofactorVariableIVX963SHA256AESGCM

    override func setUpWithError() throws {
        #if targetEnvironment(simulator)
        throw XCTSkip("S-2 は実機専用(シミュレータに Secure Enclave は無い)")
        #endif
    }

    func test1_createKeyAndWrap() throws {
        Self.deleteKey()
        var error: Unmanaged<CFError>?
        guard let access = SecAccessControlCreateWithFlags(
            nil, kSecAttrAccessibleWhenPasscodeSetThisDeviceOnly, [.privateKeyUsage, .biometryCurrentSet], &error
        ) else { return XCTFail("アクセス制御を作れない: \(Self.describe(error))") }
        let attributes: [String: Any] = [
            kSecAttrKeyType as String: kSecAttrKeyTypeECSECPrimeRandom,
            kSecAttrKeySizeInBits as String: 256,
            kSecAttrTokenID as String: kSecAttrTokenIDSecureEnclave,
            kSecPrivateKeyAttrs as String: [
                kSecAttrIsPermanent as String: true,
                kSecAttrApplicationTag as String: Self.tag,
                kSecAttrAccessControl as String: access,
            ] as [String: Any],
        ]
        guard let privateKey = SecKeyCreateRandomKey(attributes as CFDictionary, &error) else {
            return XCTFail("Secure Enclave の鍵を作れない(パスコード未設定?): \(Self.describe(error))")
        }
        guard let publicKey = SecKeyCopyPublicKey(privateKey) else { return XCTFail("公開鍵を取り出せない") }
        XCTAssertTrue(SecKeyIsAlgorithmSupported(publicKey, .encrypt, Self.algorithm), "ECIES に未対応")

        var secret = Data(count: 32)
        let rc = secret.withUnsafeMutableBytes { SecRandomCopyBytes(kSecRandomDefault, 32, $0.baseAddress!) }
        XCTAssertEqual(rc, errSecSuccess)
        guard let blob = SecKeyCreateEncryptedData(publicKey, Self.algorithm, secret as CFData, &error) as Data? else {
            return XCTFail("包めない: \(Self.describe(error))")
        }
        UserDefaults.standard.set(blob, forKey: Self.blobKey)
        print("GKX-S2 step=1 wrapped blob=\(blob.count)B(Face ID を求められたら成功させる)")

        // その場で開く(鍵の使用に Face ID が要る)。
        guard let plain = SecKeyCreateDecryptedData(privateKey, Self.algorithm, blob as CFData, &error) as Data? else {
            return XCTFail("作った直後に開けない: \(Self.describe(error))")
        }
        XCTAssertEqual(plain, secret)
        secret.resetBytes(in: 0..<secret.count)
        print("GKX-S2 step=1 result=wrapped-and-unwrapped")
    }

    func test2_unwrapAfterEnrollmentChange() throws {
        guard let blob = UserDefaults.standard.data(forKey: Self.blobKey)
        else { return XCTFail("先に test1_createKeyAndWrap を実行する(保存した値が無い)") }
        let query: [String: Any] = [
            kSecClass as String: kSecClassKey,
            kSecAttrApplicationTag as String: Self.tag,
            kSecAttrKeyType as String: kSecAttrKeyTypeECSECPrimeRandom,
            kSecReturnRef as String: true,
            kSecUseDataProtectionKeychain as String: true,
        ]
        var item: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &item)
        if status == errSecItemNotFound {
            print("GKX-S2 step=2 result=key-gone(OS が鍵を消した。登録の変更で無効化された)")
            return
        }
        guard status == errSecSuccess, let found = item else { return XCTFail("鍵を探せない: OSStatus \(status)") }
        let privateKey = found as! SecKey // swiftlint:disable:this force_cast
        var error: Unmanaged<CFError>?
        if let plain = SecKeyCreateDecryptedData(privateKey, Self.algorithm, blob as CFData, &error) as Data? {
            print("GKX-S2 step=2 result=STILL-UNWRAPS bytes=\(plain.count)(登録を変えたのに開けた。変えていなければ正常)")
            XCTFail("Face ID の登録を変えたあとでも開けた(登録を変えずに実行した場合はこの結果になる)")
        } else {
            print("GKX-S2 step=2 result=unwrap-failed error=\(Self.describe(error))(期待どおり)")
        }
    }

    func test3_cleanup() {
        Self.deleteKey()
        UserDefaults.standard.removeObject(forKey: Self.blobKey)
        print("GKX-S2 step=3 result=cleaned")
    }

    private static func deleteKey() {
        let query: [String: Any] = [
            kSecClass as String: kSecClassKey,
            kSecAttrApplicationTag as String: tag,
            kSecAttrKeyType as String: kSecAttrKeyTypeECSECPrimeRandom,
            kSecUseDataProtectionKeychain as String: true,
        ]
        SecItemDelete(query as CFDictionary)
    }

    private static func describe(_ error: Unmanaged<CFError>?) -> String {
        guard let e = error?.takeRetainedValue() else { return "(詳細なし)" }
        return "\(e)"
    }
}
#endif
