import Foundation
import GkxApp

// 他のアプリからの取り込み(FR-027。T113)。
// 取り込み元の型を中立モデル(Kotlin の `ImportedItem`)へ写すのが Swift の役目で、変換・重複まとめ・除外の判断は
// Kotlin(`ImportPlanner`)だけが行う。画面は計画の要約を見せ、利用者が承認するまで何も書かない。

/// 取り込み元から届いたひとまとまり。`diagnostics` は形の記録(DEBUG の確認用。秘密は入れない)。
struct ImportBatch {
    let sourceName: String
    let items: [ImportedItem]
    var diagnostics: [String] = []
}

/// 取り込み元からデータを受け取る口(本番は iOS の資格情報の受け渡し。テストは合成の値)。
protocol ImportSource {
    func load() async throws -> ImportBatch
}

/// 確認画面に出す要約(Kotlin の `ImportSummary` の写し)。
struct ImportPreview: Equatable {
    var sourceName = ""
    var inputCount = 0
    var importCount = 0
    var mergedCount = 0
    var mergedWithDifferentPasswords = 0
    var alreadyPresentCount = 0
    var alreadyPresentWithDifferentPasswords = 0
    var passkeyLabels: [String] = []
    var unsupportedCount = 0
    var unsupportedKinds: [String] = []
    var invalidLabels: [String] = []
    var emptyCount = 0

    var hasNotes: Bool {
        mergedCount > 0 || alreadyPresentCount > 0 || !passkeyLabels.isEmpty || unsupportedCount > 0 || !invalidLabels.isEmpty || emptyCount > 0
    }
}

enum ImportError: Error, Equatable {
    case locked, noPersonalVault, tooLarge, readOnly, failed

    var message: String {
        switch self {
        case .locked: return "ロックされています。解錠してから、取り込み元のアプリでもう一度書き出してください。"
        case .noPersonalVault: return "個人保管庫の準備ができていません。同期が終わってから、もう一度お試しください。"
        case .tooLarge: return "件数が多すぎるため取り込めません。取り込み元で件数を減らして、分けて書き出してください。"
        case .readOnly: return "この保管庫には書き込めません。"
        case .failed: return "取り込めませんでした。"
        }
    }
}

/// 計画と書き込みの口。`plan` は何も書かない。`apply` は直前の `plan` の結果を個人保管庫へ書き、書いた件数を返す。
@MainActor
protocol ImportGateway: AnyObject {
    func plan(_ batch: ImportBatch) -> Result<ImportPreview, ImportError>
    func apply() -> Result<Int, ImportError>
}

@MainActor
final class KotlinImportGateway: ImportGateway {
    private let vault: UnlockedVault
    private var planned: ImportPlan?

    init(vault: UnlockedVault) { self.vault = vault }

    func plan(_ batch: ImportBatch) -> Result<ImportPreview, ImportError> {
        planned = nil
        let result = vault.planImport(input: batch.items)
        guard let plan = (result as? AppResultOk<ImportPlan>)?.value else { return .failure(Self.error(result)) }
        planned = plan
        let s = plan.summary()
        return .success(ImportPreview(
            sourceName: batch.sourceName,
            inputCount: Int(s.inputCount), importCount: Int(s.importCount),
            mergedCount: Int(s.mergedCount), mergedWithDifferentPasswords: Int(s.mergedWithDifferentPasswords),
            alreadyPresentCount: Int(s.alreadyPresentCount), alreadyPresentWithDifferentPasswords: Int(s.alreadyPresentWithDifferentPasswords),
            passkeyLabels: s.passkeyLabels, unsupportedCount: Int(s.unsupportedCount), unsupportedKinds: s.unsupportedKinds,
            invalidLabels: s.invalidLabels, emptyCount: Int(s.emptyCount)
        ))
    }

    func apply() -> Result<Int, ImportError> {
        guard let plan = planned else { return .failure(.failed) }
        let result = vault.applyImport(plan: plan)
        guard let n = (result as? AppResultOk<KotlinInt>)?.value else { return .failure(Self.error(result)) }
        planned = nil
        return .success(n.intValue)
    }

    private static func error(_ result: Any) -> ImportError {
        switch (result as? AppResultErr)?.error {
        case is AppErrorLocked: return .locked
        case is AppErrorNoPersonalVault: return .noPersonalVault
        case is AppErrorImportTooLarge: return .tooLarge
        case is AppErrorReadOnly: return .readOnly
        default: return .failed
        }
    }
}

/// 解錠していないときなどの空の口。
@MainActor
final class UnavailableImportGateway: ImportGateway {
    func plan(_ batch: ImportBatch) -> Result<ImportPreview, ImportError> { .failure(.locked) }
    func apply() -> Result<Int, ImportError> { .failure(.locked) }
}
