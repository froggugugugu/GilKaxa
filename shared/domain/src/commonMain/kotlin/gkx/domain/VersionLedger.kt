package gkx.domain

/**
 * サーバーの版管理(付録 B.3)の参照モデル。メモリ上の 1 保管庫分。
 * クライアント側の模擬サーバー(T35 のテスト)と、ベクタ `version_sequence.json` の検証に使う。
 * 判定順: 権限(403)→ 存在(404)→ `base_version`(409)。
 */
class VersionLedger {
    sealed interface Outcome {
        data class Ok(val version: Long, val seq: Long) : Outcome
        data class Conflict(val latest: ItemVersion) : Outcome
        data object Forbidden : Outcome
        data object NotFound : Outcome
    }

    private val histories = LinkedHashMap<String, ArrayList<ItemVersion>>()
    var seq: Long = 0L
        private set

    private fun head(itemId: String): ItemVersion? = histories[itemId]?.lastOrNull()

    fun put(role: VaultRole, itemId: String, baseVersion: Long, blob: ByteArray, now: Long? = null): Outcome {
        if (!Permissions.allows(role, VaultAction.WRITE)) return Outcome.Forbidden
        val h = head(itemId)
        val current = h?.version ?: 0L
        if (h == null && baseVersion != 0L) return Outcome.NotFound
        if (baseVersion != current) return Outcome.Conflict(h!!)
        return append(itemId, ItemVersion(current + 1, seq + 1, blob, deleted = false, createdAt = now))
    }

    fun delete(role: VaultRole, itemId: String, baseVersion: Long, now: Long? = null): Outcome {
        if (!Permissions.allows(role, VaultAction.DELETE)) return Outcome.Forbidden
        val h = head(itemId) ?: return Outcome.NotFound
        if (baseVersion != h.version) return Outcome.Conflict(h)
        if (h.deleted) return Outcome.NotFound // 【仮定】既に tombstone のアイテムの削除は 404
        return append(itemId, ItemVersion(h.version + 1, seq + 1, ByteArray(0), deleted = true, createdAt = now))
    }

    private fun append(itemId: String, v: ItemVersion): Outcome.Ok {
        histories.getOrPut(itemId) { ArrayList() } += v
        seq = v.seq
        return Outcome.Ok(v.version, v.seq)
    }

    /** `GET .../versions` と同じ version 降順。 */
    fun history(itemId: String): List<ItemVersion> = histories[itemId]?.asReversed()?.toList() ?: emptyList()
}
