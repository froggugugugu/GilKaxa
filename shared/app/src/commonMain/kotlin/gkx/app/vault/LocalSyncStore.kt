package gkx.app.vault

import gkx.domain.ItemVersion
import gkx.platform.Clock
import gkx.storage.ItemVersionRecord
import gkx.storage.KeyWrapRecord
import gkx.storage.LocalDb
import gkx.storage.MemberRole
import gkx.storage.MembershipRecord
import gkx.storage.OutboxKind
import gkx.storage.VaultKind
import gkx.storage.VaultRecord
import gkx.sync.KeyWrapInfo
import gkx.sync.MemberInfo
import gkx.sync.MembershipInfo
import gkx.sync.PendingChange
import gkx.sync.PendingKind
import gkx.sync.SyncStore
import gkx.sync.VaultInfo

/**
 * 同期の口 [SyncStore] を `shared/storage` の [LocalDb] / OutboxQueue に繋ぐアダプタ。暗号文のまま扱い、復号しない。
 *
 * - [pendingChanges] は、まだ恒久的に拒否されていない変更だけを返す。`markFailed` された変更(403 など)は
 *   キューに残るが再送しない([ItemRepository.rejectedChanges] で取れる)。
 * - 未送信のローカル版は `seq == null` の行。[itemHistory] は確定版(seq あり)だけを返す。
 * - メンバー一覧は storage に表が無いため、メモリにだけ持つ([members])。
 * - [selfMemberId] は未送信のローカル版の更新者(409 の再投稿でローカル版を作り直すときに使う)。
 */
class LocalSyncStore(
    private val db: LocalDb,
    private val selfMemberId: String,
    private val clock: Clock,
) : SyncStore {
    /** 直近の同期で受け取ったメンバー一覧(メモリのみ)。 */
    var members: List<MemberInfo> = emptyList()
        private set

    override fun cursor(): Long = db.syncState().cursor

    override fun pendingChanges(): List<PendingChange> =
        db.outbox.all().filter { it.lastError == null }.map {
            PendingChange(
                id = it.id,
                kind = if (it.kind == OutboxKind.ItemPut) PendingKind.PUT else PendingKind.DELETE,
                vaultId = it.vaultId,
                itemId = it.itemId,
                baseVersion = it.baseVersion,
                payload = it.payload,
                attempts = it.attempts,
            )
        }

    override fun ack(id: Long) {
        db.outbox.ack(id)
    }

    override fun markFailed(id: Long, reason: String) {
        db.outbox.markFailed(id, reason)
    }

    override fun itemHistory(vaultId: String, itemId: String): List<ItemVersion> =
        db.itemHistory(vaultId, itemId).mapNotNull { r ->
            val seq = r.seq ?: return@mapNotNull null
            ItemVersion(r.version, seq, r.blob, r.deleted, r.authorMember.ifEmpty { null }, r.createdAt)
        }

    /** 同じ版番号の未送信ローカル版は置き換わる(`INSERT OR REPLACE`)。 */
    override fun putItemVersion(vaultId: String, itemId: String, version: ItemVersion) {
        db.putItemVersion(
            ItemVersionRecord(
                vaultId, itemId, version.version, version.seq, version.blob, version.deleted,
                version.authorMember ?: "", version.createdAt ?: 0L,
            ),
        )
    }

    override fun confirmLocalVersion(vaultId: String, itemId: String, version: Long, seq: Long, createdAt: Long) {
        val r = db.itemHistory(vaultId, itemId).firstOrNull { it.version == version } ?: return
        db.putItemVersion(ItemVersionRecord(vaultId, itemId, version, seq, r.blob, r.deleted, r.authorMember, createdAt))
    }

    /**
     * 409 の再投稿用に、未送信の変更を新しい土台の版番号で作り直す。
     * outbox の行(土台・暗号文)と、対応する未送信のローカル版([newBaseVersion] + 1)を新しい暗号文で書き換える(【仮定】1)。
     * 再起動しても再び 409 にならない。
     */
    override fun rebasePending(id: Long, newBaseVersion: Long, newPayload: ByteArray) {
        val e = db.outbox.all().firstOrNull { it.id == id } ?: return
        db.outbox.rebase(id, newBaseVersion, newPayload)
        db.putItemVersion(
            ItemVersionRecord(
                e.vaultId, e.itemId, newBaseVersion + 1, null, newPayload,
                deleted = e.kind == OutboxKind.ItemDelete, authorMember = selfMemberId,
                createdAt = clock.nowEpochMillis() / 1000,
            ),
        )
    }

    override fun putVault(v: VaultInfo) {
        db.putVault(VaultRecord(v.id, VaultKind.fromWire(v.kind), v.metaBlob, v.createdAt))
    }

    override fun putMembership(m: MembershipInfo) {
        db.putMembership(MembershipRecord(m.vaultId, m.memberId, MemberRole.fromWire(m.role), m.keyGeneration))
    }

    override fun putKeyWrap(w: KeyWrapInfo) {
        db.putKeyWrap(KeyWrapRecord(w.vaultId, w.memberId, w.keyGeneration, w.wrappedVk))
    }

    override fun putMembers(members: List<MemberInfo>) {
        this.members = members
    }

    override fun setCursor(cursor: Long, syncedAtMillis: Long) {
        db.updateCursor(cursor, syncedAtMillis)
    }

    override fun <T> transaction(body: () -> T): T = db.transaction(body)
}
