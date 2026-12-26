package gkx.platform

/** 時刻の注入口。テストでは [ManualClock] に差し替えて決定論的に動かす(NFR-010)。 */
interface Clock {
    /** UNIX エポックからのミリ秒。 */
    fun nowEpochMillis(): Long
}

/** OS の現在時刻。 */
object SystemClock : Clock {
    @OptIn(kotlin.time.ExperimentalTime::class)
    override fun nowEpochMillis(): Long = kotlin.time.Clock.System.now().toEpochMilliseconds()
}

/** 手動で進める時計(テスト・決定論的な再現用)。 */
class ManualClock(private var millis: Long = 0L) : Clock {
    override fun nowEpochMillis(): Long = millis
    fun set(epochMillis: Long) { millis = epochMillis }
    fun advanceBy(deltaMillis: Long) {
        require(deltaMillis >= 0) { "deltaMillis must be >= 0" }
        millis += deltaMillis
    }
}
