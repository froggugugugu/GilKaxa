package gkx.app.admin

/**
 * セルフチェックの 1 項目(契約の `SelfCheckItem`。FR-028)。[id] と [code] はサーバーの文字列のまま持つ
 * (列挙にしない。新しいサーバーが足した項目・状態を、古い端末が落とさず警告として出すため)。[fix] は異常のときだけ付く。
 */
class SelfCheckItemInfo(val id: String, val ok: Boolean, val code: String, val message: String, val fix: String?)

/** セルフチェックの最新の結果(契約の `AdminStatus.self_check`)。[checkedAt] は UNIX 秒。 */
class SelfCheckInfo(val checkedAt: Long, val ok: Boolean, val items: List<SelfCheckItemInfo>)

/** 画面に出す異常の 1 件。[title] は項目の名前(未知の項目は [id] のまま)、[fix] は直し方(無ければ null)。 */
class ServerHealthProblem(val id: String, val title: String, val code: String, val message: String, val fix: String?)

/**
 * 管理画面向けのサーバーの状態(FR-028 #3)。判定はここで済ませ、画面は出し分けるだけにする:
 * - [reported] が false: 結果が無い(この機能の無いサーバー・まだ 1 回も確かめていない)。画面は何も出さない
 * - [problems] が空: すべて正常。画面は [checkedAt](最後に確かめた時刻。UNIX 秒)だけを出す
 * - [problems] がある: 警告(項目・状態・直し方)を出す
 */
class ServerHealth(val reported: Boolean, val checkedAt: Long?, val problems: List<ServerHealthProblem>) {
    val problemCount: Int get() = problems.size
    val allOk: Boolean get() = reported && problems.isEmpty()

    companion object {
        val NOT_REPORTED = ServerHealth(reported = false, checkedAt = null, problems = emptyList())

        /** [check] が null(古いサーバー・未確認)なら [NOT_REPORTED]。 */
        fun from(check: SelfCheckInfo?): ServerHealth {
            if (check == null) return NOT_REPORTED
            val problems = check.items.filter { !it.ok }.map {
                ServerHealthProblem(it.id, title(it.id), it.code, it.message.ifBlank { FALLBACK_MESSAGE }, it.fix?.takeIf { f -> f.isNotBlank() })
            }
            // 全体は異常なのに異常の項目が無い応答でも、正常とは出さない
            val shown = if (problems.isEmpty() && !check.ok) listOf(ServerHealthProblem("", UNKNOWN_TITLE, "", FALLBACK_MESSAGE, null)) else problems
            return ServerHealth(reported = true, checkedAt = check.checkedAt, problems = shown)
        }

        private const val UNKNOWN_TITLE = "サーバーの状態"
        private const val FALLBACK_MESSAGE = "サーバーが異常を報告しています。サーバーのログを確かめてください。"

        /** 項目の名前(サーバーの `selfcheck.go` の題と同じ)。未知の項目は ID をそのまま出す。 */
        private fun title(id: String): String = when (id) {
            "disk" -> "ディスクの空き"
            "backup" -> "バックアップ"
            "cert" -> "証明書の期限"
            "tailscale" -> "Tailscale の接続"
            "" -> UNKNOWN_TITLE
            else -> id
        }
    }
}
