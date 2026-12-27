package gkx.sync

import gkx.domain.RosterAcceptance
import gkx.domain.RosterDecision
import gkx.domain.RosterRejectReason

/** [RosterSync.refresh] の結果。 */
sealed interface RosterRefresh {
    /** 新しい版を検証して保存した。 */
    data object Accepted : RosterRefresh

    /** 受け入れ済みと同じ版・同じ署名。 */
    data object Unchanged : RosterRefresh

    /** サーバーに名簿がまだ無い(管理者の端末がまだ登録していない)。 */
    data object Missing : RosterRefresh

    /** 受け入れない(保存値は変えていない)。 */
    data class Rejected(val reason: RosterRejectReason) : RosterRefresh

    /** 読めなかった(通信・認証・形の違反)。 */
    data class Unavailable(val error: ApiError) : RosterRefresh
}

/**
 * 名簿(管理者が署名したメンバーの一覧。ADR-020 判断 3)を読み、検証できたものだけを保存する。
 * 判定は `RosterAcceptance`(server_id → 署名 → 版)。名簿の本文に `server_id` は無く、署名対象に端末が固定した値を入れて
 * 検証するので、別のサーバーの名簿は署名の検証で落ちる。同期エンジンと、共有の操作(包む直前の読み直し)が使う。
 */
class RosterSync(
    private val api: ApiClient,
    private val store: SyncStore,
    private val pinnedServerId: String,
    private val verifier: RosterVerifier,
) {
    suspend fun refresh(): RosterRefresh {
        val roster = when (val r = api.getMembers()) {
            is ApiResult.Failure -> return RosterRefresh.Unavailable(r.error)
            is ApiResult.Ok -> r.value ?: return RosterRefresh.Missing
        }
        val valid = try {
            verifier.verify(roster)
        } catch (e: Exception) {
            false
        }
        val same = store.rosterSignature()?.contentEquals(roster.signature) ?: false
        return when (val d = RosterAcceptance.decide(pinnedServerId, pinnedServerId, roster.version, store.rosterVersion(), valid, same)) {
            RosterDecision.Accept -> {
                store.transaction { store.putRoster(roster) }
                RosterRefresh.Accepted
            }
            RosterDecision.Unchanged -> RosterRefresh.Unchanged
            is RosterDecision.Reject -> RosterRefresh.Rejected(d.reason)
        }
    }
}
