import Foundation
#if os(macOS)
import Security
#endif

/// 本体と自動入力拡張が共有する置き場(ADR-018)。App Group のコンテナに端末の DB と接続情報を置く。
/// App Group の名前は Keychain のアクセスグループとしても使う(生体の口の共有)。
enum SharedContainer {
    static let appGroup = "group.app.gilkaxa"
    static let directoryName = "GilKaxa"

    /// 共有の置き場のディレクトリ。App Group が使えない(エンタイトルメントが無い署名など)ときは nil。
    static func directory(fileManager: FileManager = .default) -> URL? {
        #if os(macOS)
        // macOS の containerURL は、エンタイトルメントが無くても場所(~/Library/Group Containers/…)を返す(iOS は nil)。
        // 署名なしのビルドとテストが利用者の共有の置き場に触れないよう、エンタイトルメントを確かめてから使う(ADR-022 (b))
        guard hasAppGroupEntitlement else { return nil }
        #endif
        return fileManager.containerURL(forSecurityApplicationGroupIdentifier: appGroup)?
            .appendingPathComponent(directoryName, isDirectory: true)
    }

    #if os(macOS)
    /// このプロセスの署名に、App Group のエンタイトルメント(`group.app.gilkaxa`)が付いているか。
    static let hasAppGroupEntitlement: Bool = {
        guard let task = SecTaskCreateFromSelf(nil),
              let value = SecTaskCopyValueForEntitlement(task, "com.apple.security.application-groups" as CFString, nil)
        else { return false }
        return (value as? [String])?.contains(appGroup) ?? false
    }()
    #endif
}
