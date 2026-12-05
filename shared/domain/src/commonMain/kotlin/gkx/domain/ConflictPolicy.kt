package gkx.domain

/** 409(版の競合)への対応。 */
sealed interface ConflictResolution {
    /**
     * 最新版を履歴として取り込み、自分の版を `base_version = [newBaseVersion]` で再投稿する(M1 の LWW)。
     * 上書きされた版は履歴に残る(FR-008)。
     */
    data class RebaseOnLatest(val latest: ItemVersion, val newBaseVersion: Long) : ConflictResolution
}

/** 競合ルール。M1 は LWW([LastWriterWins])。M2 では別アイテムとして保存して選ばせる(FR-024)実装を足す。 */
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
