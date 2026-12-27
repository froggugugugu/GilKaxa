package gkx.app.wiring

import gkx.sync.SyncStatus
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 自動同期の間隔(ミリ秒)。テストでは仮想時間で進める。
 *
 * - [editDebounceMillis]: 書き込みの後、この時間だけ次の書き込みを待ってから同期する(連続した編集を 1 回にまとめる)
 * - [retryBaseMillis] / [retryMaxMillis]: オフライン・失敗・次回に回した変更があるときの再試行の間隔(2 倍ずつ伸ばし、上限で止める)
 */
internal class AutoSyncTiming(
    val editDebounceMillis: Long = 1_500L,
    val retryBaseMillis: Long = 30_000L,
    val retryMaxMillis: Long = 5 * 60_000L,
)

/**
 * 解錠中の自動同期(FR-007)。きっかけは 解錠の直後・前面への復帰・接続の復帰([requestNow])と、書き込みの直後([requestSoon]。
 * デバウンスする)、オフライン・失敗のあいだの再試行(上限つきの指数バックオフ)。
 *
 * 1 本のコルーチンがきっかけを順に処理するので、自動同期どうしは重ならない(手動の `syncNow` との排他は `SyncEngine` の Mutex)。
 * ロック中は走らせず、ロックを見つけたら止まる。次の状態では自動では走らせない(手動の「今すぐ同期」だけ):
 * 端末の無効化(401 `device_revoked`)・指紋の不一致・規約バージョンの範囲外・巻き戻しの疑い。
 * 承認待ち・メンバーの無効化・復元の確認待ち・その他の認証失敗は、きっかけがあれば試すが、時間での再試行はしない
 * (管理者の操作を待つ状態で、待つあいだに叩き続けても変わらないため)。
 */
internal class AutoSync(
    dispatcher: CoroutineDispatcher,
    private val timing: AutoSyncTiming,
    private val status: () -> SyncStatus,
    /** ロック中か(自動ロックの期限切れもここで判定される)。 */
    private val isLocked: () -> Boolean,
    private val sync: suspend () -> SyncStatus,
) {
    private enum class Trigger { NOW, SOON }

    private val scope = CoroutineScope(dispatcher + SupervisorJob())
    private val triggers = Channel<Trigger>(Channel.UNLIMITED)
    private val loop: Job = scope.launch { run() }

    /** 自動同期を何回走らせたか(テスト・診断用)。 */
    var runs: Int = 0
        private set

    /** すぐ同期する(解錠の直後・前面への復帰・接続の復帰)。 */
    fun requestNow() {
        triggers.trySend(Trigger.NOW)
    }

    /** 少し待ってから同期する(書き込みの直後。続けて呼ばれたら待ち直す)。 */
    fun requestSoon() {
        triggers.trySend(Trigger.SOON)
    }

    /** 止める(ロック・終了)。何度呼んでもよい。走っている同期は取り消す(状態は同期前に戻る)。 */
    fun stop() {
        triggers.close()
        scope.cancel()
    }

    val isActive: Boolean get() = loop.isActive

    private suspend fun run() {
        var wait: Long? = null // null = きっかけを待つ
        var backoff = timing.retryBaseMillis
        while (true) {
            val t = wait
            val trigger = if (t == null) {
                triggers.receiveCatching().getOrNull() ?: return
            } else {
                // 時間切れ(デバウンス・再試行の待ちが明けた)は NOW と同じ
                withTimeoutOrNull(t) { triggers.receiveCatching().getOrNull() } ?: Trigger.NOW
            }
            if (triggers.isClosedForReceive) return
            if (trigger == Trigger.SOON) {
                wait = timing.editDebounceMillis
                continue
            }
            wait = null
            if (isLocked()) return stop()
            if (isHalted(status())) continue
            runs++
            val result = sync()
            if (isLocked()) return stop()
            // 同期中に届いたきっかけは 1 回にまとめる(書き込みがあったかもしれないのでデバウンスして走らせる)
            var queued = false
            while (triggers.tryReceive().isSuccess) queued = true
            wait = when {
                queued -> timing.editDebounceMillis
                needsRetry(result) -> backoff.also { backoff = minOf(backoff * 2, timing.retryMaxMillis) }
                else -> null
            }
            if (!needsRetry(result)) backoff = timing.retryBaseMillis
        }
    }

    companion object {
        /** 自動では走らせない状態(手動の「今すぐ同期」で状態が変われば、自動に戻る)。 */
        internal fun isHalted(s: SyncStatus): Boolean = when (s) {
            is SyncStatus.AuthFailed -> s.code == SyncStatusInfo.CODE_DEVICE_REVOKED
            SyncStatus.TlsPinMismatch, is SyncStatus.UpdateRequired, is SyncStatus.RollbackSuspected -> true
            else -> false
        }

        /** 時間をおいて再試行する状態(接続・サーバーの一時的な失敗、次回に回した変更)。 */
        internal fun needsRetry(s: SyncStatus): Boolean = when (s) {
            is SyncStatus.Offline, is SyncStatus.Failed -> true
            is SyncStatus.Incomplete -> s.deferred > 0
            else -> false
        }
    }
}
