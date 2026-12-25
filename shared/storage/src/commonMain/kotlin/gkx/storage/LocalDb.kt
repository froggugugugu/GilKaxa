package gkx.storage

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlSchema
import gkx.domain.SeqOwner
import gkx.storage.db.StorageDb

/**
 * 暗号文のままのローカル DB(ARCH §6.1 の LocalDb / SyncState / OutboxQueue)。
 * 復号・鍵の扱いは持たない(上位層の責務)。スレッド安全性は呼び出し側(単一ライター)が保つ。
 */
class LocalDb private constructor(
    private val driver: SqlDriver,
    private val db: StorageDb,
    /** 直近の [open] で移行前に作った複製のパス。移行が無ければ null。 */
    val migrationBackupPath: String?,
) {
    private val q = db.storageQueries

    /** 現在のスキーマ版。 */
    val schemaVersion: Long get() = q.selectSchemaVersion().executeAsOne()

    val outbox: OutboxQueue = OutboxQueue(db)

    fun close() = driver.close()

    // --- 保管庫 / メンバーシップ / 鍵の包み ---

    /**
     * 保管庫を書く。すでにある行は、サーバー由来の値だけを置き換える(端末だけが持つ印 [VaultRecord.ownerChanged] /
     * [VaultRecord.previousOwner] / [VaultRecord.needsBackfill] は変えない)。新しい行は [v] の印をそのまま入れる。
     */
    fun putVault(v: VaultRecord): Unit = db.transaction {
        val old = getVault(v.id)
        if (old == null) {
            q.insertVault(v.id, v.kind.wire, v.metaBlob, v.createdAt, v.ownerMember, v.keyGeneration, v.rotationPending, v.ownerChanged, v.previousOwner, v.needsBackfill)
        } else {
            q.updateVault(v.kind.wire, v.metaBlob, v.createdAt, v.ownerMember, v.keyGeneration, v.rotationPending, old.ownerChanged, old.previousOwner, old.needsBackfill, v.id)
        }
    }

    /** 「持ち主が変わった」の印を付ける・消す([previousOwner] は変わる前の持ち主)。保管庫が無ければ何もしない。 */
    fun setOwnerChanged(vaultId: String, changed: Boolean, previousOwner: String?): Unit = db.transaction {
        val v = getVault(vaultId) ?: return@transaction
        q.updateVault(v.kind.wire, v.metaBlob, v.createdAt, v.ownerMember, v.keyGeneration, v.rotationPending, changed, previousOwner, v.needsBackfill, v.id)
    }

    fun setNeedsBackfill(vaultId: String, needs: Boolean): Unit = db.transaction {
        val v = getVault(vaultId) ?: return@transaction
        q.updateVault(v.kind.wire, v.metaBlob, v.createdAt, v.ownerMember, v.keyGeneration, v.rotationPending, v.ownerChanged, v.previousOwner, needs, v.id)
    }

    /**
     * 保管庫をこの端末から消す(自分が保管庫から外れた。ADR-020 D-7): 鍵の包み・受け入れの記録・アイテムの版(暗号文)・
     * 復元前の版・メンバーシップ・保管庫の行を 1 トランザクションで消す。送信キュー(Outbox)は触らない(呼び出し側が
     * 「送れなかった変更」に回す)。
     */
    fun dropVault(vaultId: String): Unit = db.transaction {
        q.deleteKeyWrapsOfVault(vaultId)
        q.deleteWrapAcceptanceOfVault(vaultId)
        q.deleteItemVersionsOfVault(vaultId)
        q.deleteRestoreOrphansOfVault(vaultId)
        q.deleteMembershipsOfVault(vaultId)
        q.deleteVault(vaultId)
    }

    fun getVault(id: String): VaultRecord? = q.selectVault(id, ::toVault).executeAsOneOrNull()

    fun listVaults(): List<VaultRecord> = q.selectVaults(::toVault).executeAsList()

    fun putMembership(m: MembershipRecord) = q.upsertMembership(m.vaultId, m.memberId, m.role.wire, m.keyGeneration)

    fun listMemberships(vaultId: String): List<MembershipRecord> =
        q.selectMemberships(vaultId) { v, m, r, g -> MembershipRecord(v, m, MemberRole.fromWire(r), g) }.executeAsList()

    /** メンバーが保管庫から外れた: メンバーシップと、その人宛ての包みを消す。 */
    fun removeMembership(vaultId: String, memberId: String): Unit = db.transaction {
        q.deleteMembership(vaultId, memberId)
        q.deleteKeyWrapsOfMember(vaultId, memberId)
    }

    fun putKeyWrap(w: KeyWrapRecord) = q.upsertKeyWrap(w.vaultId, w.memberId, w.keyGeneration, w.wrappedVk, w.wrappedBy)

    fun listKeyWraps(vaultId: String, memberId: String): List<KeyWrapRecord> =
        q.selectKeyWraps(vaultId, memberId, ::KeyWrapRecord).executeAsList()

    /** その世代の包みを受け入れたときの送り主(まだ受け入れていなければ null)。 */
    fun acceptedWrapSender(vaultId: String, keyGeneration: Long): String? =
        q.selectWrapAcceptance(vaultId, keyGeneration).executeAsOneOrNull()

    /** 包みを受け入れた送り主を記録する。すでに記録があれば変えない(一度受け入れた世代の送り主は置き換えない)。 */
    fun recordWrapAcceptance(vaultId: String, keyGeneration: Long, senderMember: String) =
        q.insertWrapAcceptance(vaultId, keyGeneration, senderMember)

    // --- 名簿(管理者署名。検証できたものだけを保存する) ---

    fun roster(): RosterRecord {
        val st = q.selectRosterState().executeAsOneOrNull() ?: return RosterRecord(0, null, emptyList())
        return RosterRecord(st.version, st.sig, q.selectRosterMembers(::RosterMemberRecord).executeAsList())
    }

    /** 名簿を置き換える(版・署名・全員を 1 トランザクションで)。 */
    fun replaceRoster(r: RosterRecord): Unit = db.transaction {
        require(r.version >= 1 && r.sig != null) { "保存する名簿には版と署名が要る" }
        q.ensureRosterState()
        q.updateRosterState(r.version, r.sig)
        q.deleteRosterMembers()
        for (m in r.members) q.insertRosterMember(m.memberId, m.personalPk, m.displayName, m.status)
    }

    // --- アイテムの版(履歴を全保持) ---

    /**
     * 同じ (vault, item, version) があれば置き換える(同じ内容の再保存は冪等)。
     * [ItemVersionRecord.seq] を別の (vault, item, version) がすでに使っていれば [SeqConflictException] で、
     * 既存の行は消さない・変えない(トランザクション内なら全体が巻き戻る)。
     */
    fun putItemVersion(r: ItemVersionRecord): Unit = db.transaction {
        r.seq?.let { requireSeqFree(it, r.vaultId, r.itemId, r.version) }
        if (q.countItemVersion(r.vaultId, r.itemId, r.version).executeAsOne() > 0) {
            q.updateItemVersion(
                r.seq, r.blob, r.deleted, r.authorMember, r.createdAt, r.keyGeneration, r.resealed, r.originalAuthorMember, r.originalCreatedAt,
                r.vaultId, r.itemId, r.version,
            )
        } else {
            q.insertItemVersion(
                r.vaultId, r.itemId, r.version, r.seq, r.blob, r.deleted, r.authorMember, r.createdAt, r.keyGeneration, r.resealed,
                r.originalAuthorMember, r.originalCreatedAt,
            )
        }
    }

    /**
     * その seq を持つローカルの版(無ければ null)。seq は保管庫をまたいで一意。
     * 受信した版を適用する前に `RollbackDetector.checkSeqReuse` に渡して、seq の使い回しを検出する。
     */
    fun seqOwner(seq: Long): SeqOwner? =
        q.selectItemVersionBySeq(seq) { v, i, ver -> SeqOwner(v, i, ver) }.executeAsOneOrNull()

    private fun requireSeqFree(seq: Long, vaultId: String, itemId: String, version: Long) {
        val owner = seqOwner(seq) ?: return
        if (owner.vaultId != vaultId || owner.itemId != itemId || owner.version != version) throw SeqConflictException(seq, owner)
    }

    fun itemHistory(vaultId: String, itemId: String): List<ItemVersionRecord> =
        q.selectItemVersions(vaultId, itemId, ::toItem).executeAsList()

    fun latestItemVersion(vaultId: String, itemId: String): ItemVersionRecord? =
        q.selectLatestItemVersion(vaultId, itemId, ::toItem).executeAsOneOrNull()

    /** 保管庫内の各アイテムの最新版(tombstone を含む)。 */
    fun latestItems(vaultId: String): List<ItemVersionRecord> =
        q.selectLatestVersionsInVault(vaultId, ::toItem).executeAsList()

    /** 送信が通ったローカル版にサーバー採番の seq を確定させる。seq を別の版が使っていれば [SeqConflictException]。 */
    fun confirmItemSeq(vaultId: String, itemId: String, version: Long, seq: Long): Unit = db.transaction {
        requireSeqFree(seq, vaultId, itemId, version)
        q.confirmItemVersionSeq(seq, vaultId, itemId, version)
    }

    // --- 同期状態 ---

    fun syncState(): SyncState =
        q.selectSyncState { c, t, v, p -> SyncState(c, t, v, p) }.executeAsOne()

    /** 規約バージョンを上げた端末が 1 度だけ最初から取り直すために、カーソルを 0 に戻して [proto] を記録する。 */
    fun resetSyncForProto(proto: Long) = q.resetSyncForProto(proto)

    fun updateCursor(cursor: Long, syncedAt: Long) = q.updateSyncCursor(cursor, syncedAt)

    fun updateTermsVersion(version: Long?) = q.updateTermsVersion(version)

    // --- サーバー復元後の再同期(付録 B.3a) ---

    fun restoreState(): RestoreState =
        q.selectRestoreState { id, head, floor, declared, phase ->
            RestoreState(id, head, floor, declared, ResyncPhase.fromWire(phase))
        }.executeAsOne()

    /**
     * 系統の保存値を書く(導入・新端末登録・復旧の直後の採用、未設定の端末の採用、同じ系統で宣言を後から記録したとき)。
     * 巻き戻しは伴わない(巻き戻すときは [rewindForRestore])。段階は変えない。
     */
    fun setRestoreLineage(restoreId: String, restoreHeadSeq: Long, declaredAtFloor: Long, declaredRestoreId: String?) {
        require(restoreHeadSeq >= 0) { "restore_head_seq は 0 以上" }
        q.updateRestoreLineage(restoreId, restoreHeadSeq, declaredAtFloor, declaredRestoreId)
    }

    fun setResyncPhase(phase: ResyncPhase) = q.updateRestorePhase(phase.wire)

    /**
     * 宣言を受け入れて巻き戻す(付録 B.3a「巻き戻しと送り直し」の 1)。次をすべて 1 トランザクションで行う:
     * - `seq > cutSeq` のローカル確定版を `restore_orphan` へ移す(item_version からは外す。サーバーがその seq・版番号を
     *   別の内容で採番し直すため)。未送信のローカル版(seq なし)と Outbox は触らない。
     * - カーソルを [newCursor] にする。
     * - `restore_id` / `restore_head_seq` / `declared_at_floor` を更新し、宣言を記録済みにする。段階を [ResyncPhase.Pulling] にする。
     * 途中で失敗すれば何も変わらない。同じ [newRestoreId] で二度呼んでも同じ版は二重に退避しない。退避した件数を返す。
     */
    fun rewindForRestore(
        newRestoreId: String,
        cutSeq: Long,
        newCursor: Long,
        newRestoreHeadSeq: Long,
        newDeclaredAtFloor: Long,
        orphanedAt: Long,
    ): Int = db.transactionWithResult {
        require(cutSeq >= 0 && newCursor >= 0 && newCursor <= cutSeq) { "cut / cursor が不正" }
        val moved = q.selectConfirmedVersionsAfter(cutSeq, ::toItem).executeAsList()
        for (r in moved) {
            q.insertRestoreOrphan(
                newRestoreId, r.vaultId, r.itemId, r.version, r.seq!!, r.blob, r.deleted, r.authorMember, r.createdAt, orphanedAt,
                r.keyGeneration, r.resealed,
            )
        }
        q.deleteConfirmedVersionsAfter(cutSeq)
        q.updateSyncCursorOnly(newCursor)
        setRestoreLineage(newRestoreId, newRestoreHeadSeq, newDeclaredAtFloor, newRestoreId)
        q.updateRestorePhase(ResyncPhase.Pulling.wire)
        moved.size
    }

    fun restoreOrphans(): List<RestoreOrphanRecord> = q.selectRestoreOrphans(::toOrphan).executeAsList()

    fun restoreOrphanCount(): Long = q.countRestoreOrphans().executeAsOne()

    /**
     * 受信した確定版が退避した版と同じ(同じ版番号・同じ暗号文・同じ削除の有無)なら、その退避を取り消す
     * (付録 B.3a の 2。暗号文は送信ごとに乱数の nonce を含むので、一致するのは同じ版だけ)。取り消した件数を返す。
     */
    fun reclaimRestoreOrphan(vaultId: String, itemId: String, version: Long, blob: ByteArray, deleted: Boolean): Int =
        db.transactionWithResult {
            val same = q.selectRestoreOrphansForVersion(vaultId, itemId, version, ::toOrphan).executeAsList()
                .filter { it.deleted == deleted && it.blob.contentEquals(blob) }
            for (o in same) q.deleteRestoreOrphan(o.id)
            same.size
        }

    /** 退避を消す(送り直しがサーバーに受理されて保持期間を過ぎた、利用者が解決した等。app 層が判断する)。 */
    fun removeRestoreOrphan(id: Long) = q.deleteRestoreOrphan(id)

    fun setRestoreOrphanState(id: Long, state: OrphanState) = q.updateRestoreOrphanState(state.wire, id)

    /** 複数の書き込みを 1 トランザクションにまとめる(同期の 1 ページ適用など)。 */
    fun <T> transaction(body: () -> T): T = db.transactionWithResult { body() }

    private fun toVault(
        id: String, kind: String, meta: ByteArray, createdAt: Long, owner: String?, keyGeneration: Long, rotationPending: Boolean,
        ownerChanged: Boolean, previousOwner: String?, needsBackfill: Boolean,
    ) = VaultRecord(id, VaultKind.fromWire(kind), meta, createdAt, owner, keyGeneration, rotationPending, ownerChanged, previousOwner, needsBackfill)

    private fun toItem(
        vaultId: String, itemId: String, version: Long, seq: Long?, blob: ByteArray,
        deleted: Boolean, author: String, createdAt: Long, keyGeneration: Long, resealed: Boolean,
        originalAuthor: String?, originalCreatedAt: Long?,
    ) = ItemVersionRecord(vaultId, itemId, version, seq, blob, deleted, author, createdAt, keyGeneration, resealed, originalAuthor, originalCreatedAt)

    private fun toOrphan(
        id: Long, restoreId: String, vaultId: String, itemId: String, version: Long, seq: Long, blob: ByteArray,
        deleted: Boolean, author: String, createdAt: Long, orphanedAt: Long, state: String, keyGeneration: Long, resealed: Boolean,
    ) = RestoreOrphanRecord(
        id, restoreId, vaultId, itemId, version, seq, blob, deleted, author, createdAt, orphanedAt, OrphanState.fromWire(state), keyGeneration, resealed,
    )

    companion object {
        /**
         * DB を開く。新規ならスキーマを作り、古ければ前進マイグレーションする。
         * マイグレーション前に `VACUUM INTO` で [backupPathFor] (旧版) のパスへ複製を作る。
         * そのパスに作れないとき(前回の移行が失敗して複製が残っている場合など)は、`<パス>.1`、`<パス>.2` … と
         * 空いている名前に作る(古い複製は上書きも再利用もしない: 失敗後に旧版で使い続けた分が入っていないため)。
         * 実際に作った先は [migrationBackupPath]。[MAX_BACKUP_ATTEMPTS] 回とも作れなければ [StorageException] で、移行はしない。
         * DB の版が [schema] より新しい場合は [StorageException](ダウングレードはしない)。
         */
        fun open(
            driver: SqlDriver,
            backupPathFor: (oldVersion: Long) -> String,
            schema: SqlSchema<QueryResult.Value<Unit>> = StorageDb.Schema,
        ): LocalDb {
            val db = StorageDb(driver)
            val q = db.storageQueries
            var backup: String? = null
            if (!hasTable(driver, "schema_version")) {
                db.transaction {
                    schema.create(driver).value
                    q.upsertSchemaVersion(schema.version)
                }
            } else {
                val current = q.selectSchemaVersion().executeAsOneOrNull()
                    ?: throw StorageException("schema_version が空")
                if (current > schema.version) {
                    throw StorageException("DB の版($current)がアプリの対応版(${schema.version})より新しい")
                }
                if (current < schema.version) {
                    backup = backupBeforeMigration(driver, backupPathFor(current))
                    db.transaction {
                        schema.migrate(driver, current, schema.version).value
                        q.upsertSchemaVersion(schema.version)
                    }
                }
            }
            q.ensureSyncState()
            q.ensureRestoreState()
            q.ensureRosterState()
            return LocalDb(driver, db, backup)
        }

        /**
         * すでにある DB を、何も書かずに開く(自動入力拡張用。ADR-018)。スキーマの作成・移行・初期行の追加をしない。
         * DB が無い(表が無い)・版がこのアプリの対応版と違うときは [StorageException](本体を開いて移行させる)。
         */
        fun openExisting(driver: SqlDriver, schema: SqlSchema<QueryResult.Value<Unit>> = StorageDb.Schema): LocalDb {
            if (!hasTable(driver, "schema_version")) throw StorageException("DB がまだ無い")
            val db = StorageDb(driver)
            val current = db.storageQueries.selectSchemaVersion().executeAsOneOrNull() ?: throw StorageException("schema_version が空")
            if (current != schema.version) throw StorageException("DB の版($current)がこのアプリの対応版(${schema.version})と違う")
            return LocalDb(driver, db, null)
        }

        /** 移行前の複製を作る先を探す回数(基本のパス + 連番)。 */
        const val MAX_BACKUP_ATTEMPTS = 16

        private fun backupBeforeMigration(driver: SqlDriver, basePath: String): String {
            var last: Exception? = null
            for (n in 0 until MAX_BACKUP_ATTEMPTS) {
                val path = if (n == 0) basePath else "$basePath.$n"
                try {
                    // VACUUM INTO は複製先が既存だと失敗する(上書きしない)
                    driver.execute(null, "VACUUM INTO '${path.replace("'", "''")}'", 0).value
                    return path
                } catch (e: Exception) {
                    last = e
                }
            }
            throw StorageException("移行前の複製を作れない(移行は行っていない)", last)
        }

        private fun hasTable(driver: SqlDriver, name: String): Boolean =
            driver.executeQuery(
                null,
                "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = '$name'",
                { c -> QueryResult.Value(c.next().value) },
                0,
            ).value
    }
}

/** 未送信の変更キュー。送信順(id 昇順)に取り出す。 */
class OutboxQueue internal constructor(private val db: StorageDb) {
    private val q = db.storageQueries

    /** 追加して採番した id を返す。 */
    fun enqueue(
        kind: OutboxKind, vaultId: String, itemId: String, baseVersion: Long, payload: ByteArray, createdAt: Long,
        keyGeneration: Long = 1, resealed: Boolean = false,
    ): Long = db.transactionWithResult {
        q.insertOutbox(kind.wire, vaultId, itemId, baseVersion, payload, createdAt, keyGeneration, resealed)
        q.lastInsertRowId().executeAsOne()
    }

    fun peek(): OutboxEntry? = q.selectOutboxHead(::toEntry).executeAsOneOrNull()

    fun all(): List<OutboxEntry> = q.selectOutbox(::toEntry).executeAsList()

    fun size(): Long = q.countOutbox().executeAsOne()

    /** 送信成功。キューから外す。 */
    fun ack(id: Long) = q.deleteOutbox(id)

    /** 409 の再投稿用に、送信待ちの土台の版・暗号文・封じた鍵の世代を書き換える(順序・試行回数・エラーは変えない)。 */
    fun rebase(id: Long, baseVersion: Long, payload: ByteArray, keyGeneration: Long) = q.rebaseOutbox(baseVersion, payload, keyGeneration, id)

    /** 送信失敗。試行回数を増やしエラーを残す(エントリは残る)。error に平文を入れないこと。 */
    fun markFailed(id: Long, error: String) = q.markOutboxFailed(error, id)

    private fun toEntry(
        id: Long, kind: String, vaultId: String, itemId: String, base: Long, payload: ByteArray,
        createdAt: Long, attempts: Long, lastError: String?, keyGeneration: Long, resealed: Boolean,
    ) = OutboxEntry(id, OutboxKind.fromWire(kind), vaultId, itemId, base, payload, createdAt, attempts, lastError, keyGeneration, resealed)
}
