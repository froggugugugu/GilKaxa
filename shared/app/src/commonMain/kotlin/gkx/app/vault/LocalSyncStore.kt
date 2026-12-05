package gkx.app.vault

import gkx.domain.ItemVersion
import gkx.domain.RollbackDetector
import gkx.platform.Clock
import gkx.storage.ItemVersionRecord
import gkx.storage.KeyWrapRecord
import gkx.storage.LocalDb
import gkx.storage.MemberRole
import gkx.storage.MembershipRecord
import gkx.storage.OutboxKind
import gkx.storage.ResyncPhase as StoragePhase
import gkx.storage.VaultKind
import gkx.storage.VaultRecord
import gkx.sync.KeyWrapInfo
import gkx.sync.MemberInfo
import gkx.sync.MembershipInfo
import gkx.sync.PendingChange
import gkx.sync.PendingKind
import gkx.sync.PutVersionResult
import gkx.sync.RestoreRewind
import gkx.sync.RestoreSyncState
import gkx.sync.ResyncPhase
import gkx.sync.SyncStore
import gkx.sync.VaultInfo

/**
 * 同期の口 [SyncStore] を `shared/storage` の [LocalDb] / OutboxQueue に繋ぐアダプタ。暗号文のまま扱い、復号しない。
 *
 * - [pendingChanges] は、まだ恒久的に拒否されていない変更だけを返す。`markFailed` された変更(`viewer_cannot_write` など)は
 *   キューに残るが再送しない([ItemRepository.rejectedChanges] で取れ、`retryRejected` / `discardRejected` で再送・破棄する)。
 *   承認待ち・無効化・ロック中などの一時的な失敗は `markFailed` されない(同期エンジンがキューに残す)。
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

    override fun rejectedCount(): Int = db.outbox.all().count { it.lastError != null }

    override fun itemHistory(vaultId: String, itemId: String): List<ItemVersion> =
        db.itemHistory(vaultId, itemId).mapNotNull { r ->
            val seq = r.seq ?: return@mapNotNull null
            ItemVersion(r.version, seq, r.blob, r.deleted, r.authorMember.ifEmpty { null }, r.createdAt)
        }

    /**
     * 同じ版番号の未送信ローカル版は置き換わる。受信した版の seq を別の (保管庫, アイテム, 版) がすでに使っていたら、
     * 保存せず [PutVersionResult.SeqCollision] を返す(既存の行は消えない)。
     * 先に [LocalDb.seqOwner] で調べる: storage の例外に任せると、外側のトランザクション(ページの適用)ごと巻き戻るため。
     */
    override fun putItemVersion(vaultId: String, itemId: String, version: ItemVersion): PutVersionResult {
        RollbackDetector.checkSeqReuse(db.seqOwner(version.seq), vaultId, itemId, version.version, version.seq)?.let {
            val owner = db.seqOwner(version.seq)
            return PutVersionResult.SeqCollision("${owner?.itemId} v${owner?.version}")
        }
        db.putItemVersion(
            ItemVersionRecord(
                vaultId, itemId, version.version, version.seq, version.blob, version.deleted,
                version.authorMember ?: "", version.createdAt ?: 0L,
            ),
        )
        return PutVersionResult.Stored
    }

    override fun confirmLocalVersion(vaultId: String, itemId: String, version: Long, seq: Long, createdAt: Long) {
        val r = db.itemHistory(vaultId, itemId).firstOrNull { it.version == version } ?: return
        db.putItemVersion(ItemVersionRecord(vaultId, itemId, version, seq, r.blob, r.deleted, r.authorMember, createdAt))
    }

    /**
     * 409 の再投稿用に、未送信の変更を新しい土台の版番号で作り直す。
     * outbox の行(土台・暗号文)と、対応する未送信のローカル版([newBaseVersion] + 1)を新しい暗号文で書き換える(【仮定】1)。
     * 再起動しても再び 409 にならない。
     *
     * 版番号が変わると、旧版番号の未送信の行は対応する outbox の行を失う(孤児)。[ItemRepository] は
     * 「outbox に対応する変更がある未送信の行」だけを見せるので、孤児は最新として表示されない
     * (storage に未送信の行を消す口が無いため、行そのものは残る。同じ版番号の確定版が届けば置き換わる)。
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

    // --- サーバー復元後の再同期(付録 B.3a)。storage の口へそのまま繋ぐ ---

    override fun restoreState(): RestoreSyncState {
        val s = db.restoreState()
        return RestoreSyncState(s.restoreId, s.restoreHeadSeq, s.declaredAtFloor, s.declaredRestoreId, s.phase.toSync())
    }

    override fun setRestoreLineage(restoreId: String, restoreHeadSeq: Long, declaredAtFloor: Long, declarationRecordedFor: String?) {
        db.setRestoreLineage(restoreId, restoreHeadSeq, declaredAtFloor, declarationRecordedFor)
    }

    override fun rewindForRestore(r: RestoreRewind): Int =
        db.rewindForRestore(r.newRestoreId, r.cutSeq, r.newCursor, r.newRestoreHeadSeq, r.newDeclaredAtFloor, clock.nowEpochMillis() / 1000)

    override fun reclaimOrphan(vaultId: String, itemId: String, version: ItemVersion): Boolean =
        db.reclaimRestoreOrphan(vaultId, itemId, version.version, version.blob, version.deleted) > 0

    override fun orphanCount(): Int = db.restoreOrphanCount().toInt()

    override fun setResyncPhase(phase: ResyncPhase) {
        db.setResyncPhase(
            when (phase) {
                ResyncPhase.NONE -> StoragePhase.None
                ResyncPhase.PULLING -> StoragePhase.Pulling
                ResyncPhase.REPLAN -> StoragePhase.Replan
            },
        )
    }

    private fun StoragePhase.toSync(): ResyncPhase = when (this) {
        StoragePhase.None -> ResyncPhase.NONE
        StoragePhase.Pulling -> ResyncPhase.PULLING
        StoragePhase.Replan -> ResyncPhase.REPLAN
    }
}
