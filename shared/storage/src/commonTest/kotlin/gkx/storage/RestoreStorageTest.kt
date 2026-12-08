package gkx.storage

import gkx.storage.db.StorageDb
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** サーバー復元後の再同期(ARCH 付録 B.3a)の保存値・退避・巻き戻し(T73)。 */
class RestoreStorageTest {
    private val dbName = "gilkaxa.db"
    private val ridOld = "02a042af0c45928a2d88232371451b7d"
    private val ridNew = "d98eb576359ef23b8c956ecc2dec0822"

    private fun open(dir: String): LocalDb = LocalDb.open(createSqlDriver(dir, dbName), { v -> "$dir/pre-migration-v$v.db" })

    private fun v(item: String, version: Long, seq: Long?, text: String, deleted: Boolean = false) =
        ItemVersionRecord("v1", item, version, seq, if (deleted) ByteArray(0) else "$text@v$version".encodeToByteArray(), deleted, "m1", 100 + version)

    private fun seeded(dir: String = TestFiles.newTempDir()): LocalDb {
        val db = open(dir)
        db.putVault(VaultRecord("v1", VaultKind.Personal, byteArrayOf(1), 1))
        db.putItemVersion(v("a", 1, 5, "a1"))
        db.putItemVersion(v("a", 2, 10, "a2"))
        db.putItemVersion(v("a", 3, 11, "a3")) // 復元点より後
        db.putItemVersion(v("b", 1, 12, "b1")) // 復元点より後に作ったアイテム
        db.putItemVersion(v("a", 4, null, "a4")) // 未送信のローカル版
        db.outbox.enqueue(OutboxKind.ItemPut, "v1", "a", 3, "a4@v4".encodeToByteArray(), 200)
        db.updateCursor(12, 3000)
        db.setRestoreLineage(ridOld, 0, 1_790_000_000, null)
        return db
    }

    @Test
    fun freshDbHasUnsetRestoreStateAndNoOrphans() {
        val db = open(TestFiles.newTempDir())
        assertEquals(2, StorageDb.Schema.version, "復元の保存値でスキーマ版 2")
        assertEquals(RestoreState(null, 0, null, null, ResyncPhase.None), db.restoreState())
        assertEquals(0, db.restoreOrphanCount())
        db.close()
    }

    @Test
    fun lineageAndPhaseSurviveReopen() {
        val dir = TestFiles.newTempDir()
        val db = open(dir)
        db.setRestoreLineage(ridOld, 7, 1_790_000_000, ridOld)
        db.setResyncPhase(ResyncPhase.Replan)
        db.close()
        val r = open(dir)
        assertEquals(RestoreState(ridOld, 7, 1_790_000_000, ridOld, ResyncPhase.Replan), r.restoreState())
        assertFailsWith<IllegalArgumentException> { r.setRestoreLineage(ridOld, -1, 0, null) }
        r.close()
    }

    /** スキーマ版 1(この機能より前のビルド)の DB を前進マイグレーションする: 複製を先に作り、既存の行を残し、保存値は未設定。 */
    @Test
    fun migratesVersion1DatabaseWithBackupAndUnsetRestoreState() {
        val dir = TestFiles.newTempDir()
        val driver = createSqlDriver(dir, dbName)
        val db = LocalDb.open(driver, { error("no migration expected") })
        db.putVault(VaultRecord("v1", VaultKind.Personal, byteArrayOf(1), 1))
        db.putItemVersion(v("a", 1, 5, "a1"))
        db.updateCursor(5, 1000)
        db.outbox.enqueue(OutboxKind.ItemPut, "v1", "a", 1, byteArrayOf(9), 1)
        // 版 1 の DB を再現する(版 2 で足した表を消し、版の記録を 1 に戻す)
        driver.execute(null, "DROP TABLE restore_orphan", 0)
        driver.execute(null, "DROP TABLE restore_state", 0)
        driver.execute(null, "UPDATE schema_version SET version = 1 WHERE id = 1", 0)
        db.close()

        val migrated = open(dir)
        assertEquals(2, migrated.schemaVersion)
        assertEquals("$dir/pre-migration-v1.db", migrated.migrationBackupPath, "移行の前に複製を作る")
        assertTrue(TestFiles.exists("$dir/pre-migration-v1.db"))
        assertEquals(RestoreState(null, 0, null, null, ResyncPhase.None), migrated.restoreState(), "既存の端末は未設定で始まる")
        assertEquals(5, migrated.syncState().cursor)
        assertContentEquals("a1@v1".encodeToByteArray(), migrated.latestItemVersion("v1", "a")!!.blob)
        assertEquals(1, migrated.outbox.size())
        // 移行後は新しい表が使える
        assertEquals(1, migrated.rewindForRestore(ridNew, 0, 0, 0, 1_795_000_000, 1))
        migrated.close()
    }

    @Test
    fun rewindMovesConfirmedVersionsAfterCutAndUpdatesStateAtomically() {
        val db = seeded()
        val moved = db.rewindForRestore(ridNew, cutSeq = 10, newCursor = 10, newRestoreHeadSeq = 10, newDeclaredAtFloor = 1_795_000_000, orphanedAt = 4000)
        assertEquals(2, moved)
        assertEquals(listOf(1L, 2L, 4L), db.itemHistory("v1", "a").map { it.version }, "seq > cut の確定版だけが外れ、未送信の版は残る")
        assertNull(db.itemHistory("v1", "a").firstOrNull { it.version == 4L }!!.seq)
        assertTrue(db.itemHistory("v1", "b").isEmpty())
        assertEquals(10, db.syncState().cursor)
        assertEquals(3000, db.syncState().lastSyncedAt, "同期時刻は変えない")
        assertEquals(RestoreState(ridNew, 10, 1_795_000_000, ridNew, ResyncPhase.Pulling), db.restoreState())
        assertEquals(1, db.outbox.size(), "Outbox は消さない")

        val orphans = db.restoreOrphans()
        assertEquals(listOf("a" to 3L, "b" to 1L), orphans.map { it.itemId to it.version })
        assertEquals(listOf(11L, 12L), orphans.map { it.seq })
        assertContentEquals("a3@v3".encodeToByteArray(), orphans[0].blob, "暗号文・版番号はそのまま(元の AD で復号できる)")
        assertEquals("m1", orphans[0].authorMember)
        assertEquals(103, orphans[0].createdAt)
        assertEquals(4000, orphans[0].orphanedAt)
        assertEquals(ridNew, orphans[0].restoreId)
        assertEquals(OrphanState.Pending, orphans[0].state)
        // 退避した seq は空いている(サーバーが採番し直した版を保存できる)
        db.putItemVersion(v("c", 1, 11, "c1"))
        assertNotNull(db.latestItemVersion("v1", "c"))
        db.close()
    }

    @Test
    fun rewindWithCutZeroMovesEverythingConfirmed() {
        val db = seeded()
        assertEquals(4, db.rewindForRestore(ridNew, 0, 0, 150, 1_795_000_500, 1))
        assertEquals(listOf(4L), db.itemHistory("v1", "a").map { it.version }, "未送信の版だけ残る")
        assertEquals(0, db.syncState().cursor)
        assertEquals(4, db.restoreOrphanCount())
        assertNotNull(db.getVault("v1"), "保管庫・鍵の包みは消さない")
        db.close()
    }

    @Test
    fun rewindFailureInsideTransactionChangesNothing() {
        val db = seeded()
        assertFailsWith<IllegalStateException> {
            db.transaction {
                db.rewindForRestore(ridNew, 10, 10, 10, 1_795_000_000, 1)
                error("中断")
            }
        }
        assertEquals(0, db.restoreOrphanCount())
        assertEquals(listOf(1L, 2L, 3L, 4L), db.itemHistory("v1", "a").map { it.version })
        assertEquals(12, db.syncState().cursor)
        assertEquals(RestoreState(ridOld, 0, 1_790_000_000, null, ResyncPhase.None), db.restoreState())
        assertFailsWith<IllegalArgumentException>("カーソルは cut を超えない") { db.rewindForRestore(ridNew, 10, 11, 10, 1, 1) }
        db.close()
    }

    @Test
    fun sameRewindTwiceDoesNotDuplicateOrphans() {
        val db = seeded()
        db.rewindForRestore(ridNew, 10, 10, 10, 1_795_000_000, 1)
        // 同じ版がもう一度確定版として入った状態で、同じ受け入れをやり直しても二重に退避しない
        db.putItemVersion(v("a", 3, 11, "a3"))
        db.rewindForRestore(ridNew, 10, 10, 10, 1_795_000_000, 2)
        assertEquals(2, db.restoreOrphanCount())
        db.close()
    }

    @Test
    fun reclaimRemovesOnlyTheSameVersionWithTheSameCiphertext() {
        val db = seeded()
        db.rewindForRestore(ridNew, 10, 10, 10, 1_795_000_000, 1)
        assertEquals(0, db.reclaimRestoreOrphan("v1", "a", 3, "other@v3".encodeToByteArray(), false), "暗号文が違えば取り消さない")
        assertEquals(0, db.reclaimRestoreOrphan("v1", "a", 2, "a3@v3".encodeToByteArray(), false), "版番号が違えば取り消さない")
        assertEquals(0, db.reclaimRestoreOrphan("v1", "a", 3, "a3@v3".encodeToByteArray(), true), "削除の有無が違えば取り消さない")
        assertEquals(1, db.reclaimRestoreOrphan("v1", "a", 3, "a3@v3".encodeToByteArray(), false))
        assertEquals(listOf("b"), db.restoreOrphans().map { it.itemId })
        db.close()
    }

    @Test
    fun orphanStateCanBeUpdatedAndRemoved() {
        val db = seeded()
        db.rewindForRestore(ridNew, 10, 10, 10, 1_795_000_000, 1)
        val (a, b) = db.restoreOrphans()
        db.setRestoreOrphanState(a.id, OrphanState.Resent)
        db.setRestoreOrphanState(b.id, OrphanState.Marked)
        assertEquals(listOf(OrphanState.Resent, OrphanState.Marked), db.restoreOrphans().map { it.state })
        db.removeRestoreOrphan(a.id)
        assertEquals(listOf(b.id), db.restoreOrphans().map { it.id })
        db.close()
    }
}
