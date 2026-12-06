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

/// データの置き場を、本体のサンドボックス(M1)から共有の置き場へ移す。
///
/// 順序は「複製 → 照合 → 置き換え → 旧い場所の削除」。どこで落ちても、次の起動で続きから終えられる。
/// - 複製の途中で落ちる: 旧い場所はそのまま。作りかけ(`<名前>.incoming`)は次回に捨ててやり直す
/// - 置き換えの後、削除の前に落ちる: 新しい場所に印(`.migrated`)があるので、次回は旧い場所を消すだけ
/// 呼ぶのは DB を開く前(接続が無いので、DB と WAL をファイルとして写してよい)。
enum DataDirectoryMigration {
    enum Outcome: Equatable {
        /// 旧い場所にデータが無い(新しい導入、または移行済み)。
        case nothingToMove
        case moved
        /// 前回、置き換えまで終わっていた。旧い場所の残りを消した。
        case cleanedLeftovers
        /// 新旧の両方にデータがあり、新しい側に移行の印が無い。どちらも触らず、新しい側を使う。
        case bothPresent
        /// 移せなかった。旧い場所は手を付けずに残っている(呼び出し側は旧い場所を使い続ける)。
        case failed(String)
    }

    static let marker = ".migrated"
    /// これがあれば「データがある」とみなすファイル(接続情報と DB)。
    static let dataFiles = ["account.json", "gilkaxa.db"]

    static func migrate(from old: URL, to new: URL, fileManager fm: FileManager = .default) -> Outcome {
        let oldHasData = hasData(old, fm)
        let newHasData = hasData(new, fm)
        let staging = new.deletingLastPathComponent().appendingPathComponent(new.lastPathComponent + ".incoming", isDirectory: true)
        try? fm.removeItem(at: staging) // 前回の作りかけ

        if !oldHasData { return .nothingToMove }
        if newHasData {
            guard fm.fileExists(atPath: new.appendingPathComponent(marker).path) else { return .bothPresent }
            return removeContents(of: old, fm) ? .cleanedLeftovers : .failed("旧い場所を消せない")
        }

        do {
            try fm.createDirectory(at: staging.deletingLastPathComponent(), withIntermediateDirectories: true)
            try fm.copyItem(at: old, to: staging)
            // 照合: 旧い場所のすべてのファイルが、同じ内容で写っている
            let names = try fm.contentsOfDirectory(atPath: old.path).sorted()
            guard try fm.contentsOfDirectory(atPath: staging.path).sorted() == names else { throw Failure("ファイルの一覧が合わない") }
            for name in names {
                guard fm.contentsEqual(atPath: old.appendingPathComponent(name).path, andPath: staging.appendingPathComponent(name).path) else {
                    throw Failure("内容が合わない")
                }
            }
            guard fm.createFile(atPath: staging.appendingPathComponent(marker).path, contents: Data()) else { throw Failure("印を書けない") }
            // 置き換え(新しい場所は空か、まだ無い)
            if fm.fileExists(atPath: new.path) { try fm.removeItem(at: new) }
            try fm.moveItem(at: staging, to: new)
        } catch {
            try? fm.removeItem(at: staging)
            return .failed((error as? Failure)?.message ?? "複製できない")
        }
        // ここまで来れば新しい場所が正。旧い場所を消せなくても、次回の起動で消す
        _ = removeContents(of: old, fm)
        return .moved
    }

    private struct Failure: Error {
        let message: String
        init(_ message: String) { self.message = message }
    }

    private static func hasData(_ dir: URL, _ fm: FileManager) -> Bool {
        dataFiles.contains { fm.fileExists(atPath: dir.appendingPathComponent($0).path) }
    }

    private static func removeContents(of dir: URL, _ fm: FileManager) -> Bool {
        guard let names = try? fm.contentsOfDirectory(atPath: dir.path) else { return false }
        var ok = true
        for name in names where (try? fm.removeItem(at: dir.appendingPathComponent(name))) == nil { ok = false }
        return ok
    }
}
