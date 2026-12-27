package gkx.app.vault

import gkx.domain.ItemVersion
import gkx.domain.Roster
import gkx.domain.RollbackDetector
import gkx.platform.Clock
import gkx.storage.ItemVersionRecord
import gkx.storage.KeyWrapRecord
import gkx.storage.LocalDb
import gkx.storage.MemberRole
import gkx.storage.MembershipRecord
import gkx.storage.OutboxKind
import gkx.storage.ResyncPhase as StoragePhase
import gkx.storage.RosterMemberRecord
import gkx.storage.RosterRecord
import gkx.storage.VaultKind
import gkx.storage.VaultRecord
import gkx.sync.KeyWrapInfo
import gkx.sync.MemberInfo
import gkx.sync.MembershipInfo
import gkx.sync.PendingChange
import gkx.sync.PendingKind
import gkx.sync.PutVersionResult
import gkx.sync.RejectReason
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
 * - 共有の判断に使うメンバーの一覧は、管理者が署名した名簿(ADR-020)。検証できたものだけを DB に保存する([putRoster])。
 *   同期の応答の `members`([members])はサーバーの申告で、メモリにだけ持つ(共有の判断には使わない)。
 * - [onVaultDropped] は、自分が保管庫から外れてその保管庫を端末から消したときに呼ばれる(開いた鍵を捨てるため)。
 * - [selfMemberId] は未送信のローカル版の更新者(409 の再投稿でローカル版を作り直すときに使う)。
 */
class LocalSyncStore(
    private val db: LocalDb,
    private val selfMemberId: String,
    private val clock: Clock,
    private val onVaultDropped: (vaultId: String) -> Unit = {},
) : SyncStore {
    /** 直近の同期で受け取ったメンバー一覧(サーバーの申告。メモリのみ)。共有の判断には保存済みの名簿を使う。 */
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
                keyGeneration = it.keyGeneration,
                resealed = it.resealed,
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
            ItemVersion(
                r.version, seq, r.blob, r.deleted, r.authorMember.ifEmpty { null }, r.createdAt, r.keyGeneration, r.resealed,
                r.originalAuthorMember, r.originalCreatedAt,
            )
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
                version.authorMember ?: "", version.createdAt ?: 0L, version.keyGeneration, version.resealed,
                version.originalAuthorMember, version.originalCreatedAt,
            ),
        )
        return PutVersionResult.Stored
    }

    override fun confirmLocalVersion(vaultId: String, itemId: String, version: Long, seq: Long, createdAt: Long) {
        val r = db.itemHistory(vaultId, itemId).firstOrNull { it.version == version } ?: return
        // 削除の版には、サーバーが保管庫の今の世代を入れる(契約)。それ以外は送ったときの世代のまま
        val gen = if (r.deleted) db.getVault(vaultId)?.keyGeneration ?: r.keyGeneration else r.keyGeneration
        db.putItemVersion(ItemVersionRecord(vaultId, itemId, version, seq, r.blob, r.deleted, r.authorMember, createdAt, gen, r.resealed, r.originalAuthorMember, r.originalCreatedAt))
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
    override fun rebasePending(id: Long, newBaseVersion: Long, newPayload: ByteArray, keyGeneration: Long) {
        val e = db.outbox.all().firstOrNull { it.id == id } ?: return
        db.outbox.rebase(id, newBaseVersion, newPayload, keyGeneration)
        db.putItemVersion(
            ItemVersionRecord(
                e.vaultId, e.itemId, newBaseVersion + 1, null, newPayload,
                deleted = e.kind == OutboxKind.ItemDelete, authorMember = selfMemberId,
                createdAt = clock.nowEpochMillis() / 1000, keyGeneration = keyGeneration, resealed = e.resealed,
            ),
        )
    }

    /**
     * 衝突の写しへ付け替える(FR-024): 写しへの変更をキューの末尾に積み、写しの未送信のローカル版を作り、元の変更を外す。
     * 元のアイテムの未送信のローカル版は、対応する変更が無くなるので見えなくなる(同じ版番号の確定版が届けば置き換わる)。
     */
    override fun moveToConflictCopy(id: Long, newItemId: String, newBaseVersion: Long, newPayload: ByteArray, keyGeneration: Long): PendingChange? {
        val e = db.outbox.all().firstOrNull { it.id == id } ?: return null
        if (e.kind != OutboxKind.ItemPut) return null
        val now = clock.nowEpochMillis() / 1000
        db.putItemVersion(
            ItemVersionRecord(e.vaultId, newItemId, newBaseVersion + 1, null, newPayload, deleted = false, authorMember = selfMemberId, createdAt = now, keyGeneration = keyGeneration),
        )
        val newId = db.outbox.enqueue(OutboxKind.ItemPut, e.vaultId, newItemId, newBaseVersion, newPayload, e.createdAt, keyGeneration)
        db.outbox.ack(id)
        return PendingChange(newId, PendingKind.PUT, e.vaultId, newItemId, newBaseVersion, newPayload, 0, keyGeneration)
    }

    /**
     * 保管庫を保存する。初めて見る共有の保管庫には「現行の版の取り直しが要る」印を付ける(途中から入った保管庫のアイテムは
     * 過去の seq にあり、通常の pull では届かない)。すでに知っている共有の保管庫の持ち主が変わったら、利用者に知らせる印を付ける
     * (R-10。持ち主は包みの送り主として信頼する相手なので、黙って変えない)。
     */
    override fun putVault(v: VaultInfo) {
        val kind = VaultKind.fromWire(v.kind)
        val old = db.getVault(v.id)
        db.putVault(
            VaultRecord(
                v.id, kind, v.metaBlob, v.createdAt, v.ownerMember, v.keyGeneration, v.rotationPending,
                needsBackfill = old == null && kind == VaultKind.Shared,
            ),
        )
        if (old != null && kind == VaultKind.Shared && old.ownerMember != v.ownerMember && !old.ownerChanged) {
            db.setOwnerChanged(v.id, true, old.ownerMember)
        }
    }

    override fun putMembership(m: MembershipInfo) {
        if (!m.removed) {
            db.putMembership(MembershipRecord(m.vaultId, m.memberId, MemberRole.fromWire(m.role), m.keyGeneration))
            return
        }
        if (m.memberId != selfMemberId) {
            db.removeMembership(m.vaultId, m.memberId)
            return
        }
        // 自分が外れた(ADR-020 D-7): 鍵と暗号文を消す。未送信の変更は「送れなかった変更」に残す(黙って捨てない)
        if (db.getVault(m.vaultId)?.kind != VaultKind.Shared) return // 個人の保管庫は消さない(サーバーの申告だけでは消さない)
        for (e in db.outbox.all()) {
            if (e.vaultId == m.vaultId && e.lastError == null) db.outbox.markFailed(e.id, RejectReason.REMOVED_FROM_VAULT)
        }
        db.dropVault(m.vaultId)
        onVaultDropped(m.vaultId)
    }

    override fun putKeyWrap(w: KeyWrapInfo) {
        db.putKeyWrap(KeyWrapRecord(w.vaultId, w.memberId, w.keyGeneration, w.wrappedVk, w.wrappedBy))
    }

    override fun vaultKeyGeneration(vaultId: String): Long = db.getVault(vaultId)?.keyGeneration ?: 0L

    override fun syncProto(): Int = db.syncState().proto.toInt()

    override fun resetForProto(proto: Int) {
        db.resetSyncForProto(proto.toLong())
    }

    override fun rosterVersion(): Long = db.roster().version

    override fun rosterSignature(): ByteArray? = db.roster().sig

    /** 検証できた名簿だけが渡される(検証は同期の `RosterSync`)。 */
    override fun putRoster(roster: Roster) {
        db.replaceRoster(
            RosterRecord(roster.version, roster.signature, roster.members.map { RosterMemberRecord(it.memberId, it.personalPk, it.displayName, it.status.wire) }),
        )
    }

    override fun vaultsNeedingBackfill(): List<String> = db.listVaults().filter { it.needsBackfill }.map { it.id }

    override fun markBackfilled(vaultId: String) {
        db.setNeedsBackfill(vaultId, false)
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
