package gkx.storage

import app.cash.sqldelight.db.SqlDriver
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 既存の端末の DB からの前進の移行。古い版の DB は、その版のビルドが作った DDL(コミット済みの `Storage.sq` の写し)で作る
 * (今のスキーマから列を引いて再現しない)。
 */
class SchemaMigrationTest {
    private val dbName = "gilkaxa.db"

    /** スキーマ版 1(M1 の最初のビルド)の表。 */
    private val v1Ddl = listOf(
        "CREATE TABLE schema_version (id INTEGER NOT NULL PRIMARY KEY CHECK (id = 1), version INTEGER NOT NULL)",
        "CREATE TABLE vault (id TEXT NOT NULL PRIMARY KEY, kind TEXT NOT NULL CHECK (kind IN ('personal', 'shared')), meta_blob BLOB NOT NULL, created_at INTEGER NOT NULL)",
        "CREATE TABLE membership (vault_id TEXT NOT NULL REFERENCES vault (id), member_id TEXT NOT NULL, role TEXT NOT NULL CHECK (role IN ('editor', 'viewer')), " +
            "key_generation INTEGER NOT NULL CHECK (key_generation >= 1), PRIMARY KEY (vault_id, member_id))",
        "CREATE TABLE vault_key_wrap (vault_id TEXT NOT NULL REFERENCES vault (id), member_id TEXT NOT NULL, key_generation INTEGER NOT NULL CHECK (key_generation >= 1), " +
            "wrapped_vk BLOB NOT NULL, PRIMARY KEY (vault_id, member_id, key_generation))",
        "CREATE TABLE item_version (vault_id TEXT NOT NULL REFERENCES vault (id), item_id TEXT NOT NULL, version INTEGER NOT NULL CHECK (version >= 1), seq INTEGER, " +
            "blob BLOB NOT NULL, deleted INTEGER NOT NULL DEFAULT 0, author_member TEXT NOT NULL, created_at INTEGER NOT NULL, PRIMARY KEY (vault_id, item_id, version))",
        "CREATE UNIQUE INDEX item_version_seq ON item_version (seq)",
        "CREATE TABLE sync_state (id INTEGER NOT NULL PRIMARY KEY CHECK (id = 1), cursor INTEGER NOT NULL DEFAULT 0, last_synced_at INTEGER, terms_version INTEGER)",
        "CREATE TABLE outbox (id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT, kind TEXT NOT NULL CHECK (kind IN ('item_put', 'item_delete')), vault_id TEXT NOT NULL, " +
            "item_id TEXT NOT NULL, base_version INTEGER NOT NULL, payload BLOB NOT NULL, created_at INTEGER NOT NULL, attempts INTEGER NOT NULL DEFAULT 0, last_error TEXT)",
    )

    /** スキーマ版 2 で足した表(復元の受け入れ状態)。 */
    private val v2Ddl = listOf(
        "CREATE TABLE restore_state (id INTEGER NOT NULL PRIMARY KEY CHECK (id = 1), restore_id TEXT, restore_head_seq INTEGER NOT NULL DEFAULT 0 CHECK (restore_head_seq >= 0), " +
            "declared_at_floor INTEGER, declared_restore_id TEXT, phase TEXT NOT NULL DEFAULT 'none' CHECK (phase IN ('none', 'pulling', 'replan')))",
        "CREATE TABLE restore_orphan (id INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT, restore_id TEXT NOT NULL, vault_id TEXT NOT NULL, item_id TEXT NOT NULL, " +
            "version INTEGER NOT NULL CHECK (version >= 1), seq INTEGER NOT NULL, blob BLOB NOT NULL, deleted INTEGER NOT NULL DEFAULT 0, author_member TEXT NOT NULL, " +
            "created_at INTEGER NOT NULL, orphaned_at INTEGER NOT NULL, state TEXT NOT NULL DEFAULT 'pending' CHECK (state IN ('pending', 'resent', 'marked')), " +
            "UNIQUE (restore_id, vault_id, item_id, version))",
        "CREATE INDEX restore_orphan_item ON restore_orphan (vault_id, item_id, version)",
    )

    /** スキーマ版 3 で足した表と列(コミット済みの `2.sqm` の写し。共有の保管庫と鍵の世代)。 */
    private val v3Ddl = listOf(
        "ALTER TABLE vault ADD COLUMN owner_member TEXT",
        "ALTER TABLE vault ADD COLUMN key_generation INTEGER NOT NULL DEFAULT 1",
        "ALTER TABLE vault ADD COLUMN rotation_pending INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE vault ADD COLUMN owner_changed INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE vault ADD COLUMN previous_owner TEXT",
        "ALTER TABLE vault ADD COLUMN needs_backfill INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE vault_key_wrap ADD COLUMN wrapped_by TEXT",
        "CREATE TABLE wrap_acceptance (vault_id TEXT NOT NULL, key_generation INTEGER NOT NULL, sender_member TEXT NOT NULL, PRIMARY KEY (vault_id, key_generation))",
        "CREATE TABLE roster_state (id INTEGER NOT NULL PRIMARY KEY CHECK (id = 1), version INTEGER NOT NULL DEFAULT 0, sig BLOB)",
        "CREATE TABLE roster_member (member_id TEXT NOT NULL PRIMARY KEY, personal_pk BLOB NOT NULL, display_name TEXT NOT NULL, " +
            "status TEXT NOT NULL CHECK (status IN ('active', 'disabled')))",
        "ALTER TABLE item_version ADD COLUMN key_generation INTEGER NOT NULL DEFAULT 1",
        "ALTER TABLE item_version ADD COLUMN resealed INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE sync_state ADD COLUMN proto INTEGER NOT NULL DEFAULT 1",
        "ALTER TABLE outbox ADD COLUMN key_generation INTEGER NOT NULL DEFAULT 1",
        "ALTER TABLE outbox ADD COLUMN resealed INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE restore_orphan ADD COLUMN key_generation INTEGER NOT NULL DEFAULT 1",
        "ALTER TABLE restore_orphan ADD COLUMN resealed INTEGER NOT NULL DEFAULT 0",
        "INSERT OR IGNORE INTO roster_state (id, version) VALUES (1, 0)",
    )

    private fun SqlDriver.run(sql: String) { execute(null, sql, 0) }

    /** 古い版 [version] の DB を作り、M1 の端末にあった行(個人の保管庫・匿名の包み・確定版・未送信の変更)を入れる。 */
    private fun oldDb(dir: String, version: Int) {
        val d = createSqlDriver(dir, dbName)
        for (s in v1Ddl) d.run(s)
        if (version >= 2) for (s in v2Ddl) d.run(s)
        if (version >= 3) for (s in v3Ddl) d.run(s)
        d.run("INSERT INTO schema_version (id, version) VALUES (1, $version)")
        d.run("INSERT INTO vault (id, kind, meta_blob, created_at) VALUES ('v1', 'personal', x'01', 1)")
        d.run("INSERT INTO membership (vault_id, member_id, role, key_generation) VALUES ('v1', 'm1', 'editor', 1)")
        d.run("INSERT INTO vault_key_wrap (vault_id, member_id, key_generation, wrapped_vk) VALUES ('v1', 'm1', 1, x'0a0b')")
        d.run("INSERT INTO item_version (vault_id, item_id, version, seq, blob, deleted, author_member, created_at) VALUES ('v1', 'a', 1, 5, x'6131', 0, 'm1', 101)")
        d.run("INSERT INTO sync_state (id, cursor, last_synced_at) VALUES (1, 5, 1000)")
        d.run("INSERT INTO outbox (kind, vault_id, item_id, base_version, payload, created_at) VALUES ('item_put', 'v1', 'a', 1, x'09', 1)")
        if (version >= 2) {
            d.run("INSERT INTO restore_state (id, restore_id, restore_head_seq) VALUES (1, '02a042af0c45928a2d88232371451b7d', 3)")
            d.run(
                "INSERT INTO restore_orphan (restore_id, vault_id, item_id, version, seq, blob, deleted, author_member, created_at, orphaned_at) " +
                    "VALUES ('02a042af0c45928a2d88232371451b7d', 'v1', 'b', 1, 9, x'62', 0, 'm1', 100, 200)",
            )
        }
        if (version >= 3) {
            // 版 3 の端末にあった封じ直しの版(世代 2)
            d.run(
                "INSERT INTO item_version (vault_id, item_id, version, seq, blob, deleted, author_member, created_at, key_generation, resealed) " +
                    "VALUES ('v1', 'a', 2, 6, x'6132', 0, 'm2', 202, 2, 1)",
            )
        }
        d.close()
    }

    private fun open(dir: String): LocalDb = LocalDb.open(createSqlDriver(dir, dbName), { v -> "$dir/pre-migration-v$v.db" })

    /** 既存の行は残り、足した列は「世代 1・封じ直しでない・送り主なし・規約バージョン 1」で読める。名簿は空(版 0)で始まる。 */
    private fun assertMigrated(db: LocalDb, dir: String, from: Int) {
        assertEquals(4, db.schemaVersion)
        assertEquals("$dir/pre-migration-v$from.db", db.migrationBackupPath, "移行の前に複製を作る")
        assertTrue(TestFiles.exists("$dir/pre-migration-v$from.db"))

        val vault = db.getVault("v1")!!
        assertEquals(VaultKind.Personal, vault.kind)
        assertNull(vault.ownerMember)
        assertEquals(1, vault.keyGeneration)
        assertEquals(false, vault.rotationPending || vault.ownerChanged || vault.needsBackfill)
        val wrap = db.listKeyWraps("v1", "m1").single()
        assertContentEquals(byteArrayOf(0x0a, 0x0b), wrap.wrappedVk)
        assertNull(wrap.wrappedBy, "M1 の包みは匿名(送り主なし)")
        val item = db.itemHistory("v1", "a").first()
        assertContentEquals("a1".encodeToByteArray(), item.blob)
        assertEquals(1L to false, item.keyGeneration to item.resealed)
        assertNull(item.originalAuthorMember ?: item.originalCreatedAt, "元の更新者と日時は申告なしで始まる")
        val out = db.outbox.all().single()
        assertEquals(1L to false, out.keyGeneration to out.resealed)

        val sync = db.syncState()
        assertEquals(5, sync.cursor)
        assertEquals(1, sync.proto, "規約バージョン 1 で始まる(最初の同期で 1 度だけ取り直す)")
        assertEquals(0, db.roster().version)
        assertTrue(db.roster().members.isEmpty())

        // 足した表と列が使える
        db.replaceRoster(RosterRecord(1, ByteArray(64) { 1 }, listOf(RosterMemberRecord("m1", ByteArray(32) { 2 }, "親", "active"))))
        assertEquals(1, db.roster().version)
        db.recordWrapAcceptance("v1", 1, "m1")
        assertEquals("m1", db.acceptedWrapSender("v1", 1))
        db.resetSyncForProto(2)
        assertEquals(0L to 2L, db.syncState().cursor to db.syncState().proto)
    }

    @Test
    fun migratesVersion2DatabaseKeepingRestoreStateAndOrphans() {
        val dir = TestFiles.newTempDir()
        oldDb(dir, 2)
        val db = open(dir)
        assertMigrated(db, dir, from = 2)
        assertEquals("02a042af0c45928a2d88232371451b7d", db.restoreState().restoreId)
        assertEquals(3, db.restoreState().restoreHeadSeq)
        val orphan = db.restoreOrphans().single()
        assertEquals(1L to false, orphan.keyGeneration to orphan.resealed)
        db.close()

        // 開き直しても移行は 1 度だけ
        val again = LocalDb.open(createSqlDriver(dir, dbName), { error("移行は済んでいる") })
        assertEquals(4, again.schemaVersion)
        assertEquals(2, again.syncState().proto)
        again.close()
    }

    @Test
    fun migratesVersion1DatabaseThroughBothSteps() {
        val dir = TestFiles.newTempDir()
        oldDb(dir, 1)
        val db = open(dir)
        assertMigrated(db, dir, from = 1)
        assertEquals(RestoreState(null, 0, null, null, ResyncPhase.None), db.restoreState(), "既存の端末は未設定で始まる")
        assertEquals(0, db.restoreOrphanCount())
        assertEquals(1, db.rewindForRestore("d98eb576359ef23b8c956ecc2dec0822", 0, 0, 0, 1_795_000_000, 1))
        db.close()
    }

    /** 版 3 → 4: 封じ直しの版は残り、元の更新者と日時は「申告なし」で始まる。足した列に書いて読める。 */
    @Test
    fun migratesVersion3DatabaseAddingOriginalAuthorColumns() {
        val dir = TestFiles.newTempDir()
        oldDb(dir, 3)
        val db = open(dir)
        assertEquals(4, db.schemaVersion)
        assertTrue(TestFiles.exists("$dir/pre-migration-v3.db"), "移行の前に複製を作る")
        val resealed = db.latestItemVersion("v1", "a")!!
        assertEquals(listOf<Any?>(2L, 6L, "m2", 202L, 2L, true), listOf(resealed.version, resealed.seq, resealed.authorMember, resealed.createdAt, resealed.keyGeneration, resealed.resealed))
        assertNull(resealed.originalAuthorMember)
        assertNull(resealed.originalCreatedAt)
        assertEquals(5, db.syncState().cursor)
        assertEquals(1, db.outbox.all().size)

        db.putItemVersion(ItemVersionRecord("v1", "a", 3, 7, byteArrayOf(1), false, "m2", 303, 3, true, "m1", 101))
        val stored = db.latestItemVersion("v1", "a")!!
        assertEquals("m1" to 101L, stored.originalAuthorMember to stored.originalCreatedAt)
        // 同じ版の書き直し(UPDATE の経路)でも保たれる
        db.putItemVersion(ItemVersionRecord("v1", "a", 3, 7, byteArrayOf(1), false, "m2", 303, 3, true, "m3", 404))
        assertEquals("m3" to 404L, db.latestItemVersion("v1", "a")!!.let { it.originalAuthorMember to it.originalCreatedAt })
        db.close()
    }
}
