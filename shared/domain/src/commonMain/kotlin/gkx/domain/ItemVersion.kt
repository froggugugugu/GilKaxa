package gkx.domain

/** サーバーが返す 1 つの版(暗号文のまま)。tombstone は [deleted] = true・空の [blob]。 */
class ItemVersion(
    val version: Long,
    val seq: Long,
    val blob: ByteArray,
    val deleted: Boolean = false,
    val authorMember: String? = null,
    val createdAt: Long? = null,
    /** この版を封じた鍵の世代(ADR-020。版 1 の応答・ローカルの古い行は 1)。 */
    val keyGeneration: Long = 1,
    /** 内容を変えずに新しい世代の鍵で封じ直しただけの版(サーバーの申告)。 */
    val resealed: Boolean = false,
    /**
     * 封じ直しの版だけ: 最後に内容を変えた版の更新者と日時(サーバーが前の版から写す申告。端末は送らない)。表示にだけ使う。
     * 古いサーバーの封じ直し・封じ直しでない版は null。
     */
    val originalAuthorMember: String? = null,
    val originalCreatedAt: Long? = null,
) {
    init {
        require(version >= 1) { "version は 1 以上" }
        require(seq >= 1) { "seq は 1 以上" }
    }

    /** 順序比較用の印。時刻が不明なら 0(seq だけで決まる)。 */
    val stamp: VersionStamp get() = VersionStamp(createdAt ?: 0L, seq)

    /**
     * 同一性は version / seq / deleted / blob だけで決める([keyGeneration] / [resealed] / 元の更新者と日時は暗号文に結び付かない申告なので含めない)。
     * [authorMember] と [createdAt] は経路によって欠ける
     * (409 の latest やローカル保存からの復元)ので、含めると同じ版の再配信を「内容違い」と誤判定する。
     */
    override fun equals(other: Any?): Boolean =
        other is ItemVersion && version == other.version && seq == other.seq && deleted == other.deleted &&
            blob.contentEquals(other.blob)

    override fun hashCode(): Int = (version.hashCode() * 31 + seq.hashCode()) * 31 + blob.contentHashCode()

    override fun toString(): String = "ItemVersion(v=$version, seq=$seq, deleted=$deleted, blob=${blob.size}B)"
}

/** 順序比較用の印。時刻が同じなら seq(サーバー採番)が決める(FR-008)。 */
data class VersionStamp(val time: Long, val seq: Long) : Comparable<VersionStamp> {
    override fun compareTo(other: VersionStamp): Int {
        val t = time.compareTo(other.time)
        return if (t != 0) t else seq.compareTo(other.seq)
    }
}
