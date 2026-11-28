package gkx.storage

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlSchema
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

    fun putVault(v: VaultRecord) = q.upsertVault(v.id, v.kind.wire, v.metaBlob, v.createdAt)

    fun getVault(id: String): VaultRecord? = q.selectVault(id, ::toVault).executeAsOneOrNull()

    fun listVaults(): List<VaultRecord> = q.selectVaults(::toVault).executeAsList()

    fun putMembership(m: MembershipRecord) = q.upsertMembership(m.vaultId, m.memberId, m.role.wire, m.keyGeneration)

    fun listMemberships(vaultId: String): List<MembershipRecord> =
        q.selectMemberships(vaultId) { v, m, r, g -> MembershipRecord(v, m, MemberRole.fromWire(r), g) }.executeAsList()

    fun putKeyWrap(w: KeyWrapRecord) = q.upsertKeyWrap(w.vaultId, w.memberId, w.keyGeneration, w.wrappedVk)

    fun listKeyWraps(vaultId: String, memberId: String): List<KeyWrapRecord> =
        q.selectKeyWraps(vaultId, memberId, ::KeyWrapRecord).executeAsList()

    // --- アイテムの版(履歴を全保持) ---

    /** 同じ (vault, item, version) があれば置き換える。 */
    fun putItemVersion(r: ItemVersionRecord) =
        q.insertItemVersion(r.vaultId, r.itemId, r.version, r.seq, r.blob, r.deleted, r.authorMember, r.createdAt)

    fun itemHistory(vaultId: String, itemId: String): List<ItemVersionRecord> =
        q.selectItemVersions(vaultId, itemId, ::toItem).executeAsList()

    fun latestItemVersion(vaultId: String, itemId: String): ItemVersionRecord? =
        q.selectLatestItemVersion(vaultId, itemId, ::toItem).executeAsOneOrNull()

    /** 保管庫内の各アイテムの最新版(tombstone を含む)。 */
    fun latestItems(vaultId: String): List<ItemVersionRecord> =
        q.selectLatestVersionsInVault(vaultId, ::toItem).executeAsList()

    /** 送信が通ったローカル版にサーバー採番の seq を確定させる。 */
    fun confirmItemSeq(vaultId: String, itemId: String, version: Long, seq: Long) =
        q.confirmItemVersionSeq(seq, vaultId, itemId, version)

    // --- 同期状態 ---

    fun syncState(): SyncState =
        q.selectSyncState { c, t, v -> SyncState(c, t, v) }.executeAsOne()

    fun updateCursor(cursor: Long, syncedAt: Long) = q.updateSyncCursor(cursor, syncedAt)

    fun updateTermsVersion(version: Long?) = q.updateTermsVersion(version)

    /** 複数の書き込みを 1 トランザクションにまとめる(同期の 1 ページ適用など)。 */
    fun <T> transaction(body: () -> T): T = db.transactionWithResult { body() }

    private fun toVault(id: String, kind: String, meta: ByteArray, createdAt: Long) =
        VaultRecord(id, VaultKind.fromWire(kind), meta, createdAt)

    private fun toItem(
        vaultId: String, itemId: String, version: Long, seq: Long?, blob: ByteArray,
        deleted: Boolean, author: String, createdAt: Long,
    ) = ItemVersionRecord(vaultId, itemId, version, seq, blob, deleted, author, createdAt)

    companion object {
        /**
         * DB を開く。新規ならスキーマを作り、古ければ前進マイグレーションする。
         * マイグレーション前に `VACUUM INTO` で [backupPathFor] (旧版) のパスへ複製を作る(複製先は未存在であること)。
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
                    val path = backupPathFor(current)
                    driver.execute(null, "VACUUM INTO '${path.replace("'", "''")}'", 0).value
                    backup = path
                    db.transaction {
                        schema.migrate(driver, current, schema.version).value
                        q.upsertSchemaVersion(schema.version)
                    }
                }
            }
            q.ensureSyncState()
            return LocalDb(driver, db, backup)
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
    ): Long = db.transactionWithResult {
        q.insertOutbox(kind.wire, vaultId, itemId, baseVersion, payload, createdAt)
        q.lastInsertRowId().executeAsOne()
    }

    fun peek(): OutboxEntry? = q.selectOutboxHead(::toEntry).executeAsOneOrNull()

    fun all(): List<OutboxEntry> = q.selectOutbox(::toEntry).executeAsList()

    fun size(): Long = q.countOutbox().executeAsOne()

    /** 送信成功。キューから外す。 */
    fun ack(id: Long) = q.deleteOutbox(id)

    /** 409 の再投稿用に、送信待ちの土台の版と暗号文を書き換える(順序・試行回数・エラーは変えない)。 */
    fun rebase(id: Long, baseVersion: Long, payload: ByteArray) = q.rebaseOutbox(baseVersion, payload, id)

    /** 送信失敗。試行回数を増やしエラーを残す(エントリは残る)。error に平文を入れないこと。 */
    fun markFailed(id: Long, error: String) = q.markOutboxFailed(error, id)

    private fun toEntry(
        id: Long, kind: String, vaultId: String, itemId: String, base: Long, payload: ByteArray,
        createdAt: Long, attempts: Long, lastError: String?,
    ) = OutboxEntry(id, OutboxKind.fromWire(kind), vaultId, itemId, base, payload, createdAt, attempts, lastError)
}
