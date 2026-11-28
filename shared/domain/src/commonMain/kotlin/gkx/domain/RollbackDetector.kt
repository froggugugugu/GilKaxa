package gkx.domain

enum class SyncAction { APPLY, WARN_ROLLBACK }

/**
 * 受信側のロールバック検出(付録 B.3 / §7.2。正は `protocol/vectors/rollback_detection.json`)。
 * 受信した version が既知より小さい、または seq が既知のカーソルより小さければ警告して適用しない。
 * 等しい値は逆行ではない(同じ版の再配信は [ItemHistory] が重複として扱う)。
 */
object RollbackDetector {
    fun check(knownItemVersion: Long, knownCursor: Long, receivedVersion: Long, receivedSeq: Long): SyncAction =
        if (receivedVersion < knownItemVersion || receivedSeq < knownCursor) SyncAction.WARN_ROLLBACK else SyncAction.APPLY
}

sealed interface ApplyOutcome {
    /** 履歴に追加した。呼び出し側はカーソルを [ItemVersion.seq] へ進める。 */
    data object Applied : ApplyOutcome

    /** 既に適用済みの同じ版(再配信)。何もしない。 */
    data object Duplicate : ApplyOutcome

    /** 逆行・同じ版番号で内容違い。適用しない。警告を出す。 */
    data class RollbackWarning(val reason: String) : ApplyOutcome
}

/**
 * 1 アイテムの受信済みの版の履歴(暗号文のまま。復号しない)。版の昇順で保持する。
 * 同じ入力列なら必ず同じ結果(決定論)。
 */
class ItemHistory {
    private val versions = ArrayList<ItemVersion>()

    val knownVersion: Long get() = versions.lastOrNull()?.version ?: 0L

    /** [seq] より前にサーバーが採番した版のうち最大の版番号(無ければ 0)。 */
    private fun knownVersionBefore(seq: Long): Long = versions.filter { it.seq < seq }.maxOfOrNull { it.version } ?: 0L

    /** 版の昇順の一覧(コピー)。 */
    val all: List<ItemVersion> get() = versions.toList()

    val head: ItemVersion? get() = versions.lastOrNull()

    /** [cursor] は呼び出し側が持つ最後に適用した seq。 */
    fun offer(received: ItemVersion, cursor: Long): ApplyOutcome {
        val same = versions.firstOrNull { it.version == received.version }
        if (same != null) {
            return if (same == received) ApplyOutcome.Duplicate
            else ApplyOutcome.RollbackWarning("版 ${received.version} が既知と異なる内容で再配信された")
        }
        // 逆行の基準はサーバーの seq。自分より新しい seq で先に取り込んだ版(409 の最新など)は逆行の証拠にしない。
        return when (RollbackDetector.check(knownVersionBefore(received.seq), cursor, received.version, received.seq)) {
            SyncAction.APPLY -> {
                versions += received
                versions.sortBy { it.version }
                ApplyOutcome.Applied
            }
            SyncAction.WARN_ROLLBACK ->
                ApplyOutcome.RollbackWarning("逆行: 受信 v${received.version}/seq${received.seq}、既知 v$knownVersion/cursor$cursor")
        }
    }

    /**
     * 競合(409)で返った最新版を履歴として取り込む(M1: LWW。FR-008)。
     * 通常の [offer] と同じ検査を通すので、既知より古い「最新」は適用されない。
     * 取り込んだ最新版は、その後 pull で届く中間版(より小さい版・より小さい seq)を妨げない。
     */
    fun absorbLatest(latest: ItemVersion, cursor: Long): ApplyOutcome = offer(latest, cursor)
}
