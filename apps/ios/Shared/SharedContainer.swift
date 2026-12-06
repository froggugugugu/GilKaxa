import Foundation

/// 本体と自動入力拡張が共有する置き場(ADR-018)。App Group のコンテナに端末の DB と接続情報を置く。
/// App Group の名前は Keychain のアクセスグループとしても使う(生体の口の共有)。
enum SharedContainer {
    static let appGroup = "group.app.gilkaxa"
    static let directoryName = "GilKaxa"

    /// 共有の置き場のディレクトリ。App Group が使えない(エンタイトルメントが無い署名など)ときは nil。
    static func directory(fileManager: FileManager = .default) -> URL? {
        fileManager.containerURL(forSecurityApplicationGroupIdentifier: appGroup)?
            .appendingPathComponent(directoryName, isDirectory: true)
    }
}
