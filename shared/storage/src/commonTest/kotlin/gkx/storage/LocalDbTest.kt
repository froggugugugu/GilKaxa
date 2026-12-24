package gkx.storage

import app.cash.sqldelight.db.AfterVersion
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlSchema
import gkx.storage.db.StorageDb
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LocalDbTest {
    private companion object {
        val CURRENT: Long = StorageDb.Schema.version
    }

    private val dbName = "gilkaxa.db"

    private fun open(dir: String, schema: SqlSchema<QueryResult.Value<Unit>> = StorageDb.Schema): LocalDb =
        LocalDb.open(createSqlDriver(dir, dbName), { v -> "$dir/pre-migration-v$v.db" }, schema)

    private fun item(version: Long, blob: ByteArray, seq: Long? = null, deleted: Boolean = false) =
        ItemVersionRecord("v1", "i1", version, seq, blob, deleted, "m1", 1000 + version)

    private fun seedVault(db: LocalDb) =
        db.putVault(VaultRecord("v1", VaultKind.Shared, byteArrayOf(9, 9), 500))

    @Test
    fun freshDbHasSchemaVersionAndEmptySyncState() {
        val db = open(TestFiles.newTempDir())
        assertEquals(StorageDb.Schema.version, db.schemaVersion)
        assertEquals(SyncState(0, null, null), db.syncState())
        assertEquals(0, db.outbox.size())
        db.close()
    }

    @Test
    fun persistsCiphertextVersionsCursorAndOutboxAcrossReopen() {
        val dir = TestFiles.newTempDir()
        val ct1 = byteArrayOf(1, 2, 3, 4)
        val ct2 = byteArrayOf(5, 6, 7)
        val db = open(dir)
        seedVault(db)
        db.putMembership(MembershipRecord("v1", "m1", MemberRole.Editor, 1))
        db.putKeyWrap(KeyWrapRecord("v1", "m1", 1, byteArrayOf(8, 8)))
        db.putItemVersion(item(1, ct1, seq = 10))
        db.putItemVersion(item(2, ct2, seq = null))
        db.updateCursor(10, 2000)
        db.updateTermsVersion(3)
        val id = db.outbox.enqueue(OutboxKind.ItemPut, "v1", "i1", 1, ct2, 3000)
        db.close()

        val r = open(dir)
        assertNull(r.migrationBackupPath)
        assertContentEquals(byteArrayOf(9, 9), r.getVault("v1")!!.metaBlob)
        assertEquals(listOf(MembershipRecord("v1", "m1", MemberRole.Editor, 1)), r.listMemberships("v1"))
        assertContentEquals(byteArrayOf(8, 8), r.listKeyWraps("v1", "m1").single().wrappedVk)
        val hist = r.itemHistory("v1", "i1")
        assertEquals(listOf(1L, 2L), hist.map { it.version })
        assertEquals(listOf<Long?>(10, null), hist.map { it.seq })
        assertContentEquals(ct1, hist[0].blob)
        assertContentEquals(ct2, r.latestItemVersion("v1", "i1")!!.blob)
        assertEquals(SyncState(10, 2000, 3), r.syncState())
        val e = r.outbox.peek()!!
        assertEquals(id, e.id)
        assertEquals(OutboxKind.ItemPut, e.kind)
        assertContentEquals(ct2, e.payload)
        r.close()
    }

    @Test
    fun latestItemsAndTombstoneAndSeqConfirm() {
        val db = open(TestFiles.newTempDir())
        seedVault(db)
        db.putItemVersion(item(1, byteArrayOf(1)))
        db.putItemVersion(item(2, ByteArray(0), deleted = true))
        db.putItemVersion(ItemVersionRecord("v1", "i2", 1, null, byteArrayOf(2), false, "m1", 1))
        val latest = db.latestItems("v1")
        assertEquals(listOf("i1", "i2"), latest.map { it.itemId })
        assertTrue(latest[0].deleted)
        assertEquals(2, latest[0].version)
        db.confirmItemSeq("v1", "i2", 1, 42)
        assertEquals(42L, db.latestItemVersion("v1", "i2")!!.seq)
        db.close()
    }

    @Test
    fun outboxRebaseRewritesBaseAndPayloadKeepingOrderAndSurvivesReopen() {
        val dir = TestFiles.newTempDir()
        var db = open(dir)
        val a = db.outbox.enqueue(OutboxKind.ItemPut, "v1", "a", 1, byteArrayOf(1), 1)
        val b = db.outbox.enqueue(OutboxKind.ItemPut, "v1", "b", 1, byteArrayOf(2), 2)
        db.outbox.markFailed(a, "timeout")
        db.outbox.rebase(a, 5, byteArrayOf(9, 9), 1)
        db.close()
        db = open(dir)
        val all = db.outbox.all()
        assertEquals(listOf(a, b), all.map { it.id }, "順序は変わらない")
        assertEquals(5, all[0].baseVersion)
        assertContentEquals(byteArrayOf(9, 9), all[0].payload)
        assertEquals(1, all[0].attempts)
        assertEquals("timeout", all[0].lastError)
        assertEquals(1, all[1].baseVersion, "他の行は変わらない")
        assertContentEquals(byteArrayOf(2), all[1].payload)
        db.close()
    }

    @Test
    fun outboxIsFifoAckAndFailureKeepsEntry() {
        val db = open(TestFiles.newTempDir())
        val a = db.outbox.enqueue(OutboxKind.ItemPut, "v1", "a", 1, byteArrayOf(1), 1)
        val b = db.outbox.enqueue(OutboxKind.ItemDelete, "v1", "b", 2, ByteArray(0), 2)
        assertEquals(listOf(a, b), db.outbox.all().map { it.id })
        db.outbox.markFailed(a, "timeout")
        val head = db.outbox.peek()!!
        assertEquals(a, head.id)
        assertEquals(1, head.attempts)
        assertEquals("timeout", head.lastError)
        db.outbox.ack(a)
        assertEquals(b, db.outbox.peek()!!.id)
        assertEquals(1, db.outbox.size())
        db.close()
    }

    @Test
    fun foreignKeysAreEnforced() {
        val db = open(TestFiles.newTempDir())
        assertFailsWith<Exception> {
            db.putMembership(MembershipRecord("no-such-vault", "m1", MemberRole.Viewer, 1))
        }
        db.close()
    }

    // --- MUST-6: seq の衝突で既存の行を消さない ---

    @Test
    fun sameSeqForAnotherItemIsRejectedAndExistingRowSurvives() {
        val db = open(TestFiles.newTempDir())
        seedVault(db)
        db.putItemVersion(item(1, byteArrayOf(1), seq = 9))
        db.putItemVersion(item(2, byteArrayOf(2), seq = 10)) // A の最新版
        // 侵害されたサーバーが「A の最新版と同じ seq」で別のアイテムを配る
        assertFailsWith<StorageException> {
            db.putItemVersion(ItemVersionRecord("v1", "other", 1, 10, byteArrayOf(7), false, "m1", 1))
        }
        val latest = db.latestItemVersion("v1", "i1")!!
        assertEquals(2, latest.version, "A の最新行が残る(一つ前の版に戻らない)")
        assertEquals(10L, latest.seq)
        assertContentEquals(byteArrayOf(2), latest.blob)
        assertNull(db.latestItemVersion("v1", "other"), "衝突した行は保存されない")
        db.close()
    }

    @Test
    fun sameSeqForAnotherVersionOrVaultIsRejected() {
        val db = open(TestFiles.newTempDir())
        seedVault(db)
        db.putVault(VaultRecord("v2", VaultKind.Shared, byteArrayOf(1), 500))
        db.putItemVersion(item(1, byteArrayOf(1), seq = 10))
        assertFailsWith<StorageException>("同じアイテムの別の版") { db.putItemVersion(item(2, byteArrayOf(2), seq = 10)) }
        assertFailsWith<StorageException>("別の保管庫") {
            db.putItemVersion(ItemVersionRecord("v2", "i1", 1, 10, byteArrayOf(3), false, "m1", 1))
        }
        assertEquals(listOf(1L), db.itemHistory("v1", "i1").map { it.version })
        assertTrue(db.itemHistory("v2", "i1").isEmpty())
        db.close()
    }

    @Test
    fun confirmSeqCollisionIsRejectedAndKeepsBothRows() {
        val db = open(TestFiles.newTempDir())
        seedVault(db)
        db.putItemVersion(item(1, byteArrayOf(1), seq = 10))
        db.putItemVersion(ItemVersionRecord("v1", "i2", 1, null, byteArrayOf(2), false, "m1", 1))
        assertFailsWith<StorageException> { db.confirmItemSeq("v1", "i2", 1, 10) }
        assertEquals(10L, db.latestItemVersion("v1", "i1")!!.seq)
        assertNull(db.latestItemVersion("v1", "i2")!!.seq)
        db.close()
    }

    @Test
    fun rollbackOfTransactionOnSeqCollisionKeepsEarlierRows() {
        val db = open(TestFiles.newTempDir())
        seedVault(db)
        db.putItemVersion(item(1, byteArrayOf(1), seq = 10))
        assertFailsWith<StorageException> {
            db.transaction {
                db.putItemVersion(ItemVersionRecord("v1", "i3", 1, 11, byteArrayOf(3), false, "m1", 1))
                db.putItemVersion(ItemVersionRecord("v1", "i4", 1, 10, byteArrayOf(4), false, "m1", 1))
            }
        }
        assertNull(db.latestItemVersion("v1", "i3"), "同じトランザクションの書き込みは巻き戻る")
        assertContentEquals(byteArrayOf(1), db.latestItemVersion("v1", "i1")!!.blob)
        db.close()
    }

    @Test
    fun resavingSameItemVersionAndSeqIsIdempotentAndUnsentRowCanBeReplaced() {
        val db = open(TestFiles.newTempDir())
        seedVault(db)
        db.putItemVersion(item(1, byteArrayOf(1), seq = 10))
        db.putItemVersion(item(1, byteArrayOf(1), seq = 10)) // 同じ (item, version, seq) の再保存
        assertEquals(1, db.itemHistory("v1", "i1").size)
        // 未送信のローカル版(seq なし)は置き換えられ、後から seq を確定できる
        db.putItemVersion(item(2, byteArrayOf(2)))
        db.putItemVersion(item(2, byteArrayOf(3)))
        assertContentEquals(byteArrayOf(3), db.latestItemVersion("v1", "i1")!!.blob)
        db.putItemVersion(item(2, byteArrayOf(3), seq = 11))
        assertEquals(listOf<Long?>(10, 11), db.itemHistory("v1", "i1").map { it.seq })
        db.close()
    }

    /** 現行版 → 次の版の最小の偽スキーマ(テスト用)。 */
    private class NextSchema(private val failMigration: Boolean = false) : SqlSchema<QueryResult.Value<Unit>> {
        override val version: Long = CURRENT + 1
        override fun create(driver: SqlDriver): QueryResult.Value<Unit> {
            StorageDb.Schema.create(driver).value
            driver.execute(null, "CREATE TABLE extra (k TEXT)", 0)
            return QueryResult.Unit
        }
        override fun migrate(
            driver: SqlDriver, oldVersion: Long, newVersion: Long, vararg callbacks: AfterVersion,
        ): QueryResult.Value<Unit> {
            driver.execute(null, "CREATE TABLE extra (k TEXT)", 0)
            if (failMigration) error("boom")
            return QueryResult.Unit
        }
    }

    @Test
    fun migrationMakesBackupFirstAndKeepsData() {
        val dir = TestFiles.newTempDir()
        val v1 = open(dir)
        seedVault(v1)
        v1.putItemVersion(item(1, byteArrayOf(1, 2, 3)))
        v1.close()

        val v2 = open(dir, NextSchema())
        assertEquals(CURRENT + 1, v2.schemaVersion)
        val backup = assertNotNull(v2.migrationBackupPath)
        assertTrue(TestFiles.exists(backup))
        assertContentEquals(byteArrayOf(1, 2, 3), v2.latestItemVersion("v1", "i1")!!.blob)
        v2.close()

        // 複製は移行前の版のまま開ける
        val old = LocalDb.open(createSqlDriver(dir, "pre-migration-v$CURRENT.db"), { error("no migration expected") })
        assertEquals(CURRENT, old.schemaVersion)
        assertContentEquals(byteArrayOf(1, 2, 3), old.latestItemVersion("v1", "i1")!!.blob)
        old.close()
    }

    @Test
    fun failedMigrationRollsBackAndBackupSurvives() {
        val dir = TestFiles.newTempDir()
        val v1 = open(dir)
        seedVault(v1)
        v1.close()
        assertFailsWith<IllegalStateException> { open(dir, NextSchema(failMigration = true)) }
        assertTrue(TestFiles.exists("$dir/pre-migration-v$CURRENT.db"))
        val again = open(dir)
        assertEquals(CURRENT, again.schemaVersion)
        assertNotNull(again.getVault("v1"))
        again.close()
    }

    /** SHOULD-12: 移行が一度失敗しても、複製が残ったまま再試行できる。 */
    @Test
    fun migrationCanBeRetriedAfterAFailureLeftABackupBehind() {
        val dir = TestFiles.newTempDir()
        val v1 = open(dir)
        seedVault(v1)
        v1.putItemVersion(item(1, byteArrayOf(1)))
        v1.close()
        assertFailsWith<IllegalStateException> { open(dir, NextSchema(failMigration = true)) }
        assertTrue(TestFiles.exists("$dir/pre-migration-v$CURRENT.db"))
        // 失敗のあと旧版で使い続けた分
        val again = open(dir)
        again.putItemVersion(item(2, byteArrayOf(2)))
        again.close()

        val v2 = open(dir, NextSchema())
        assertEquals(CURRENT + 1, v2.schemaVersion)
        assertEquals("$dir/pre-migration-v$CURRENT.db.1", v2.migrationBackupPath, "残っていた複製とは別の名前に作る")
        assertEquals(listOf(1L, 2L), v2.itemHistory("v1", "i1").map { it.version })
        v2.close()
        // 新しい複製は移行直前の内容(版 2 を含む)。古い複製は上書きされていない
        val fresh = LocalDb.open(createSqlDriver(dir, "pre-migration-v$CURRENT.db.1"), { error("no migration expected") })
        assertEquals(listOf(1L, 2L), fresh.itemHistory("v1", "i1").map { it.version })
        fresh.close()
        val stale = LocalDb.open(createSqlDriver(dir, "pre-migration-v$CURRENT.db"), { error("no migration expected") })
        assertEquals(listOf(1L), stale.itemHistory("v1", "i1").map { it.version })
        stale.close()
    }

    @Test
    fun migrationIsNotRunWhenNoBackupCanBeMade() {
        val dir = TestFiles.newTempDir()
        val v1 = open(dir)
        seedVault(v1)
        v1.close()
        // 存在しないディレクトリには複製を作れない → 移行せずに失敗する
        assertFailsWith<StorageException> {
            LocalDb.open(createSqlDriver(dir, dbName), { "$dir/no-such-dir/sub/backup.db" }, NextSchema())
        }
        val again = open(dir)
        assertEquals(CURRENT, again.schemaVersion, "移行されていない")
        assertNotNull(again.getVault("v1"))
        again.close()
    }

    @Test
    fun seqOwnerLooksUpAcrossVaults() {
        val db = open(TestFiles.newTempDir())
        seedVault(db)
        db.putVault(VaultRecord("v2", VaultKind.Shared, byteArrayOf(1), 500))
        db.putItemVersion(item(1, byteArrayOf(1), seq = 10))
        db.putItemVersion(ItemVersionRecord("v2", "x", 3, 11, byteArrayOf(2), false, "m1", 1))
        db.putItemVersion(item(2, byteArrayOf(3))) // 未送信(seq なし)
        assertEquals(gkx.domain.SeqOwner("v1", "i1", 1), db.seqOwner(10))
        assertEquals(gkx.domain.SeqOwner("v2", "x", 3), db.seqOwner(11))
        assertNull(db.seqOwner(12))
        val e = assertFailsWith<SeqConflictException> {
            db.putItemVersion(ItemVersionRecord("v2", "y", 1, 10, byteArrayOf(9), false, "m1", 1))
        }
        assertEquals(10L, e.seq)
        assertEquals(gkx.domain.SeqOwner("v1", "i1", 1), e.existing)
        db.close()
    }

    @Test
    fun newerDbThanAppIsRejected() {
        val dir = TestFiles.newTempDir()
        open(dir, NextSchema()).close()
        assertFailsWith<StorageException> { open(dir) }
    }

    @Test
    fun noPlaintextInDbFiles() {
        val dir = TestFiles.newTempDir()
        val plaintext = "dummy-password-P@ssw0rd-Hunter2".encodeToByteArray()
        // 「暗号文」: 平文を鍵ストリームで撹拌したもの(storage は暗号を知らない。上位層が渡す暗号文の代役)
        val ciphertext = ByteArray(plaintext.size + 40) { i ->
            if (i < plaintext.size) (plaintext[i].toInt() xor (0x5A + i * 31)).toByte() else (i * 7 + 3).toByte()
        }
        assertEquals(-1, ciphertext.indexOfSub(plaintext))
        val db = open(dir)
        seedVault(db)
        db.putItemVersion(item(1, ciphertext, seq = 1))
        db.outbox.enqueue(OutboxKind.ItemPut, "v1", "i1", 0, ciphertext, 1)
        db.close()

        val files = TestFiles.list(dir).filter { it.startsWith(dbName) }
        assertTrue(files.isNotEmpty())
        val all = files.map { TestFiles.readBytes("$dir/$it") }
        // 陽性対照: 暗号文は DB ファイルに実在する(検査が空振りでない)
        assertTrue(all.any { it.indexOfSub(ciphertext) >= 0 }, "ciphertext not found in files $files")
        for ((i, bytes) in all.withIndex()) {
            assertEquals(-1, bytes.indexOfSub(plaintext), "plaintext found in ${files[i]}")
        }
        assertFalse(files.isEmpty())
    }
}
