package gkx.app.wiring

import gkx.app.admin.AdminResult
import gkx.app.admin.ServerHealth
import gkx.platform.Clock
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * 管理者の端末が、サーバーのセルフチェックの結果を「開いたとき」に知るための見張り(FR-028 #3)。
 * 一覧の「管理」の入口に付ける印の元になる。管理者のときだけ作る([AdminTools.health])。
 *
 * - 自動で読むのは解錠の直後と前面への復帰だけ([refresh])。同期のたびには読まない。続けて呼ばれても [minIntervalMillis] のあいだは読まない
 * - 管理画面は [read] で読む(必ず読み、印もそろう)
 * - 補助の情報なので、読めなかった(オフライン・失敗)ときは「結果なし」に戻すだけで、エラーは出さない
 * - 鍵を使わず、自動ロックの期限も延ばさない。ロック中は読まず、ロックで結果を消して止まる([stop])
 */
class ServerHealthMonitor internal constructor(
    private val dispatcher: CoroutineDispatcher,
    private val clock: Clock,
    private val isLocked: () -> Boolean,
    private val minIntervalMillis: Long = DEFAULT_MIN_INTERVAL_MILLIS,
    private val fetch: suspend () -> AdminResult<ServerHealth>,
) {
    private val scope = CoroutineScope(dispatcher + SupervisorJob())
    private val state = MutableStateFlow(ServerHealth.NOT_REPORTED)
    private var running: Job? = null
    private var lastReadAt: Long? = null
    private var stopped = false

    /** 自動で読んだ回数(テスト・診断用)。 */
    var automaticReads: Int = 0
        private set

    /** 今の結果。まだ読んでいない・読めなかった・ロック後は [ServerHealth.NOT_REPORTED]。 */
    val current: ServerHealth get() = state.value

    /** 結果の変化をコールバックで受け取る(最初に現在の値が届く)。不要になったら [Watch.cancel]。 */
    fun watch(onChange: (ServerHealth) -> Unit): Watch = state.watch(dispatcher, onChange)

    /** 解錠の直後・前面への復帰で呼ぶ。読んでいる途中・前回から間もない・ロック中なら何もしない。 */
    fun refresh() {
        if (stopped || isLocked() || running?.isActive == true) return
        val last = lastReadAt
        val now = clock.nowEpochMillis()
        if (last != null && now - last in 0 until minIntervalMillis) return
        lastReadAt = now
        automaticReads++
        running = scope.launch { load() }
    }

    /** 管理画面の読み込み。必ず読み、結果を印にも反映して返す。 */
    suspend fun read(): AdminResult<ServerHealth> {
        lastReadAt = clock.nowEpochMillis()
        return load()
    }

    /** ロック・終了。結果を消し、読んでいる途中のものは捨てる。何度呼んでもよい。 */
    fun stop() {
        stopped = true
        scope.cancel()
        state.value = ServerHealth.NOT_REPORTED
    }

    private suspend fun load(): AdminResult<ServerHealth> {
        val result = try {
            fetch()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        if (!stopped && !isLocked()) {
            state.value = (result as? AdminResult.Ok)?.value ?: ServerHealth.NOT_REPORTED
        }
        return result ?: AdminResult.Err(gkx.app.admin.AdminError.Api(gkx.sync.ApiError.Server(0, "server_health_failed")))
    }

    companion object {
        /** 自動で読む間隔の下限(前面への復帰が続いても、これより短い間隔では読まない)。 */
        const val DEFAULT_MIN_INTERVAL_MILLIS: Long = 60_000L
    }
}
