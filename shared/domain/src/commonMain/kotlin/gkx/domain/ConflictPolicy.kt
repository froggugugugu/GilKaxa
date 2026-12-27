package gkx.domain

/** 409(版の競合)への対応。 */
sealed interface ConflictResolution {
    /**
     * 最新版を履歴として取り込み、自分の版を `base_version = [newBaseVersion]` で再投稿する(M1 の LWW)。
     * 上書きされた版は履歴に残る(FR-008)。
     */
    data class RebaseOnLatest(val latest: ItemVersion, val newBaseVersion: Long) : ConflictResolution

    /**
     * 両方を残す(FR-024。ADR-008 改訂): 最新版を取り込み、自分の編集は上書きに使わず「衝突の写し」(別のアイテム。暗号文の中に
     * 元のアイテムの ID を持つ)として送る。どちらを残すかは利用者が選ぶ。写しを作れない組み立てでは [fallback] に倒す。
     */
    data class KeepBoth(val latest: ItemVersion, val fallback: RebaseOnLatest) : ConflictResolution
}

/** 競合ルール。M1 は LWW([LastWriterWins])。M2 は別アイテムとして保存して選ばせる([KeepBothOnConflict]。FR-024)。 */
interface ConflictPolicy {
    fun onConflict(latest: ItemVersion): ConflictResolution

    /** 2 つの版の新旧(負 = a が古い)。 */
    fun compare(a: VersionStamp, b: VersionStamp): Int
}

/**
 * Last-Writer-Wins。順序は (時刻, seq) の辞書順で、時刻が同じなら**サーバーの seq**が決める(FR-008)。
 * 入力が同じなら結果は同じ(端末の時計や到着順に依存しない)。
 */
object LastWriterWins : ConflictPolicy {
    override fun onConflict(latest: ItemVersion): ConflictResolution =
        ConflictResolution.RebaseOnLatest(latest, newBaseVersion = latest.version)

    override fun compare(a: VersionStamp, b: VersionStamp): Int = a.compareTo(b)

    /** 勝つ(新しい)方の版。完全に同じ印なら先頭側。 */
    fun winner(a: ItemVersion, b: ItemVersion): ItemVersion = if (compare(b.stamp, a.stamp) > 0) b else a

    /** 版を新旧順(古い → 新しい)に並べる。 */
    fun ordered(versions: List<ItemVersion>): List<ItemVersion> = versions.sortedWith { x, y -> compare(x.stamp, y.stamp) }
}

/**
 * 衝突の両方保持(FR-024)。衝突になるのは「同じ土台の版からの別々の編集」だけ(サーバーの 409 = `base_version` の不一致)で、
 * 時刻の近さでは衝突にしない。新旧の順序は [LastWriterWins] と同じ(サーバーの seq が決める)。
 */
object KeepBothOnConflict : ConflictPolicy {
    override fun onConflict(latest: ItemVersion): ConflictResolution =
        ConflictResolution.KeepBoth(latest, ConflictResolution.RebaseOnLatest(latest, newBaseVersion = latest.version))

    override fun compare(a: VersionStamp, b: VersionStamp): Int = LastWriterWins.compare(a, b)
}
