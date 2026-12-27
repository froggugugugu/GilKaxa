import Foundation
import Security
import XCTest

/// 実物の Keychain を使うテストの前提。
/// iOS(シミュレータ・実機)はいつでも使える。Mac の署名なしのビルド(`make mac-test`)には Keychain のエンタイトルメントが無く、
/// data protection keychain は -34018 を返す(ログイン Keychain へは行かない。T203)。その場合は Skip にし、署名した版で確かめる(S-8)。
enum TestKeychain {
    static func requireUsable() throws {
        #if os(macOS)
        // 読むだけの問い合わせは署名なしでも「見つからない」を返すので、署名のエンタイトルメントで判定する(項目は作らない)
        let usable: Bool = {
            guard let task = SecTaskCreateFromSelf(nil) else { return false }
            return ["keychain-access-groups", "com.apple.application-identifier"].contains {
                SecTaskCopyValueForEntitlement(task, $0 as CFString, nil) != nil
            }
        }()
        try XCTSkipUnless(usable, "署名なしの Mac のビルドでは Keychain を使えない(署名した版で確かめる。S-8)")
        #endif
    }
}
