package gkx.app.vault

import gkx.domain.LoginItem
import gkx.domain.SecureNoteItem
import gkx.domain.VaultRole
import gkx.storage.MemberRole
import gkx.sync.PendingKind
import gkx.sync.SyncStatus
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ItemRepositoryTest {
    private val login = LoginItem("銀行", "taro", "pw-1", url = "https://bank.example", notes = "メモ")
    private val note = SecureNoteItem("暗証", "1234")

    private fun setup(role: MemberRole = MemberRole.Editor, server: MockServer = MockServer()): Pair<Device, MockServer> {
        val vk = gkx.domain.KeyHierarchy().newVaultKey()
        return Device("m-a", server, vk, role) to server
    }

    @Test
    fun createsLoginAndNoteInPersonalVaultByDefaultWithAuthorAndTime() {
        val (d, _) = setup()
        val id1 = d.repo.create(login)
        val id2 = d.repo.create(note)
        for (id in listOf(id1, id2)) {
            val v = assertNotNull(d.repo.get(d.personalVault, id), "既定は個人保管庫")
            assertEquals("m-a", v.authorMember, "更新者が付く")
            assertEquals(1_800_000_000L, v.updatedAt, "更新日時(UNIX 秒)が付く")
            assertEquals(1, v.version)
            assertTrue(v.isPending)
        }
        assertEquals(login, d.repo.get(d.personalVault, id1)!!.content)
        assertEquals(note, d.repo.get(d.personalVault, id2)!!.content)
        assertEquals(d.personalVault, d.repo.personalVaultId())
        assertEquals(2, d.repo.list(d.personalVault).size)
        assertEquals(0, d.repo.get(d.personalVault, "nope")?.let { 1 } ?: 0)
    }

    @Test
    fun updateAndDeleteRecordAuthorAndTimeAndHistoryGrowsByOnePerChange() {
        val (d, _) = setup()
        val id = d.repo.create(login)
        d.clock.advanceBy(60_000)
        d.repo.update(d.personalVault, id, LoginItem("銀行", "taro", "pw-2"))
        d.clock.advanceBy(60_000)
        d.repo.update(d.personalVault, id, LoginItem("銀行", "taro", "pw-3"))
        var h = d.repo.history(d.personalVault, id)
        assertEquals(3, h.size, "作成 + 更新 2 回 = 3 件")
        assertEquals(listOf(3L, 2L, 1L), h.map { it.version }, "新しい版が先頭")
        assertEquals(listOf("pw-3", "pw-2", "pw-1"), h.map { (it.content as LoginItem).password })
        assertEquals(listOf(1_800_000_120L, 1_800_000_060L, 1_800_000_000L), h.map { it.updatedAt })

        d.repo.delete(d.personalVault, id)
        h = d.repo.history(d.personalVault, id)
        assertEquals(4, h.size, "削除も 1 件増える")
        assertTrue(h.first().deleted)
        assertNull(h.first().content)
        assertNull(d.repo.get(d.personalVault, id), "削除後は閲覧できない")
        assertTrue(d.repo.list(d.personalVault).isEmpty())
        assertFailsWith<ItemNotFoundException> { d.repo.update(d.personalVault, id, login) }
        assertFailsWith<ItemNotFoundException> { d.repo.delete(d.personalVault, id) }
        assertEquals(4, d.db.outbox.size(), "変更ごとに送信キューへ")
    }

    @Test
    fun invalidContentIsRejectedWithoutWriting() {
        val (d, _) = setup()
        assertFailsWith<IllegalArgumentException> { d.repo.create(SecureNoteItem("", "x")) }
        assertEquals(0, d.db.outbox.size())
        assertTrue(d.repo.list().isEmpty())
    }

    @Test
    fun viewerCannotWriteLocally() {
        val (d, _) = setup(role = MemberRole.Viewer)
        assertFailsWith<VaultPermissionException> { d.repo.create(login, SHARED) }
        // 個人保管庫は所有者なので書ける
        d.repo.create(login)
    }

    @Test
    fun secretsStayEncryptedInStorage() {
        val (d, _) = setup()
        val id = d.repo.create(LoginItem("名前", "user", "SuperSecretPassword"))
        val raw = d.db.itemHistory(d.personalVault, id).single().blob
        val needle = "SuperSecretPassword".encodeToByteArray()
        assertTrue((0..raw.size - needle.size).none { i -> needle.indices.all { raw[i + it] == needle[it] } })
        assertContentEquals(raw, d.db.outbox.all().single().payload)
    }

    @Test
    fun lockWipesDecryptedKeysAndBlocksAccess() {
        val (d, _) = setup()
        val id = d.repo.create(login)
        assertNotNull(d.repo.get(d.personalVault, id))
        val vk = d.session.vaultKey(d.personalVault, d.db.listKeyWraps(d.personalVault, "m-a"))!!
        val secret = d.personalKeys.secretKey
        assertTrue(vk.bytes.any { it.toInt() != 0 } && secret.any { it.toInt() != 0 })
        var notified = 0
        d.session.onLocked = { notified++ }

        d.session.lock()
        assertTrue(d.session.isLocked)
        assertTrue(vk.bytes.all { it.toInt() == 0 }, "保管庫の鍵がゼロ化される")
        assertTrue(secret.all { it.toInt() == 0 }, "個人秘密鍵がゼロ化される")
        assertEquals(1, notified)
        assertFailsWith<SessionLockedException> { d.repo.get(d.personalVault, id) }
        assertFailsWith<SessionLockedException> { d.repo.history(d.personalVault, id) }
        assertFailsWith<SessionLockedException> { d.repo.list() }
        assertFailsWith<SessionLockedException> { d.repo.create(login) }
        d.session.lock() // 冪等
        assertEquals(1, notified)
    }

    @Test
    fun autoLockByInjectedClock() {
        val (d, _) = setup()
        val id = d.repo.create(login)
        d.clock.advanceBy(d.session.autoLockAfterMillis - 1)
        assertNotNull(d.repo.get(d.personalVault, id), "期限内の操作で延長される")
        d.clock.advanceBy(d.session.autoLockAfterMillis - 1)
        assertFalse(d.session.checkAutoLock())
        assertNotNull(d.repo.get(d.personalVault, id))
        d.clock.advanceBy(d.session.autoLockAfterMillis)
        assertFailsWith<SessionLockedException> { d.repo.get(d.personalVault, id) }
        assertTrue(d.session.isLocked)
    }

    @Test
    fun otherMembersVaultKeyCannotBeOpened() {
        val server = MockServer()
        val vkA = gkx.domain.KeyHierarchy().newVaultKey()
        val a = Device("m-a", server, vkA)
        val b = Device("m-b", server, gkx.domain.KeyHierarchy().newVaultKey()) // 別の VK
        val id = a.repo.create(login, SHARED)
        // B のローカルに A の暗号文を入れても、B の VK では開けない
        for (r in a.db.itemHistory(SHARED, id)) b.db.putItemVersion(r)
        val v = b.repo.get(SHARED, id)!!
        assertNull(v.content)
        assertEquals(ItemReadFailure.AUTHENTICATION_FAILED, v.failure)
        // 封筒が無い保管庫は NO_VAULT_KEY
        val orphan = b.db.itemHistory(SHARED, id).single()
        b.db.putVault(gkx.storage.VaultRecord("00000000-0000-4000-8000-0000000000ff", gkx.storage.VaultKind.Shared, ByteArray(0), 1))
        b.db.putItemVersion(gkx.storage.ItemVersionRecord("00000000-0000-4000-8000-0000000000ff", id, 1, 5, orphan.blob, false, "m-a", 1))
        assertEquals(ItemReadFailure.NO_VAULT_KEY, b.repo.get("00000000-0000-4000-8000-0000000000ff", id)!!.failure)
    }

    @Test
    fun viewingWorksWhileServerIsDown() {
        val (d, server) = setup()
        val id = d.repo.create(login, SHARED)
        assertIs<SyncStatus.Idle>(d.sync().status)
        server.online = false
        d.repo.update(SHARED, id, LoginItem("銀行", "taro", "offline-edit"))
        val r = d.sync()
        assertIs<SyncStatus.Offline>(r.status, "サーバー停止中は同期できない")
        assertEquals("offline-edit", (d.repo.get(SHARED, id)!!.content as LoginItem).password, "ローカル DB から閲覧・編集できる")
        assertEquals(2, d.repo.history(SHARED, id).size)
        assertEquals(1, d.db.outbox.size(), "編集はキューに残る")
        server.online = true
        assertEquals(1, d.sync().pushed, "復帰後に送信される")
        assertEquals(0, d.db.outbox.size())
        assertFalse(d.repo.get(SHARED, id)!!.isPending)
    }

    @Test
    fun twoDevicesConvergeByLwwAndOverwrittenVersionIsDecryptableFromHistory() {
        val server = MockServer()
        val vk = gkx.domain.KeyHierarchy().newVaultKey()
        val a = Device("m-a", server, vk)
        val b = Device("m-b", server, vk)
        val id = a.repo.create(LoginItem("共有", "u", "base"), SHARED)
        a.sync(); b.sync()
        assertEquals("base", (b.repo.get(SHARED, id)!!.content as LoginItem).password)

        // 同時編集: A が先に送り、B は A の更新を取り込んだ後に古い土台の編集を送る → 409 → 復号 → 再暗号化 → 再投稿
        a.repo.update(SHARED, id, LoginItem("共有", "u", "from-A"))
        b.repo.update(SHARED, id, LoginItem("共有", "u", "from-B"))
        a.sync()
        val rb = b.sync()
        assertEquals(1, rb.conflictsResolved)
        assertIs<SyncStatus.Idle>(rb.status)
        a.sync()

        for (d in listOf(a, b)) {
            val h = d.repo.history(SHARED, id)
            assertEquals(listOf("from-B", "from-A", "base"), h.map { (it.content as LoginItem).password }, "上書きされた版も履歴から復号できる")
            assertEquals(listOf(3L, 2L, 1L), h.map { it.version })
            assertEquals(listOf("m-b", "m-a", "m-a"), h.map { it.authorMember })
            assertTrue(h.none { it.isPending })
            assertEquals("from-B", (d.repo.get(SHARED, id)!!.content as LoginItem).password, "LWW で同じ内容に収束")
            assertEquals(0, d.db.outbox.size() - d.repo.rejectedChanges().size)
        }
        assertEquals(listOf(3L, 2L, 1L), server.ledger.history(id).map { it.version })
    }

    @Test
    fun queuedMultipleEditsAreAllRebasedOnConflict() {
        val server = MockServer()
        val vk = gkx.domain.KeyHierarchy().newVaultKey()
        val a = Device("m-a", server, vk)
        val b = Device("m-b", server, vk)
        val id = a.repo.create(LoginItem("共有", "u", "base"), SHARED)
        a.sync(); b.sync()
        a.repo.update(SHARED, id, LoginItem("共有", "u", "from-A"))
        b.repo.update(SHARED, id, LoginItem("共有", "u", "B1"))
        b.repo.update(SHARED, id, LoginItem("共有", "u", "B2"))
        a.sync()
        assertEquals(2, b.sync().pushed)
        a.sync()
        for (d in listOf(a, b)) {
            assertEquals(listOf("B2", "B1", "from-A", "base"), d.repo.history(SHARED, id).map { (it.content as LoginItem).password })
        }
    }

    @Test
    fun conflictAbsorbingLatestFarAheadStillKeepsIntermediateVersionsOnNextPull() {
        val server = MockServer()
        val vk = gkx.domain.KeyHierarchy().newVaultKey()
        val a = Device("m-a", server, vk)
        val b = Device("m-b", server, vk)
        val id = a.repo.create(LoginItem("共有", "u", "base"), SHARED)
        a.sync(); b.sync()
        b.repo.update(SHARED, id, LoginItem("共有", "u", "from-B"))
        // B が pull を終えて送信に入る直前に、A が 4 回更新して送る(サーバーは v5)
        server.beforeNextPut = {
            for (p in listOf("a2", "a3", "a4", "a5")) a.repo.update(SHARED, id, LoginItem("共有", "u", p))
            a.sync()
        }
        val rb = b.sync() // 409 で v5 だけ取り込む。v2..v4 は次の pull で届く
        assertEquals(1, rb.conflictsResolved)
        val r2 = b.sync()
        assertIs<SyncStatus.Idle>(r2.status, "偽の RollbackSuspected が出ない")
        assertTrue(rb.warnings.isEmpty() && r2.warnings.isEmpty(), "逆行の警告が出ない: ${rb.warnings} ${r2.warnings}")
        a.sync()
        for (d in listOf(a, b)) {
            assertEquals(
                listOf("from-B", "a5", "a4", "a3", "a2", "base"),
                d.repo.history(SHARED, id).map { (it.content as LoginItem).password },
                "中間版も欠けない",
            )
        }
    }

    @Test
    fun rebasedPendingSurvivesRestartWithoutSecondConflict() {
        val server = MockServer()
        val vk = gkx.domain.KeyHierarchy().newVaultKey()
        val a = Device("m-a", server, vk)
        val b = Device("m-b", server, vk)
        val id = a.repo.create(LoginItem("共有", "u", "base"), SHARED)
        a.sync(); b.sync()
        b.repo.update(SHARED, id, LoginItem("共有", "u", "from-B"))
        server.beforeNextPut = { a.repo.update(SHARED, id, LoginItem("共有", "u", "from-A")); a.sync() }
        // 409 で付け替えた直後に通信が切れ、再投稿は届かないまま再起動する
        server.failPutsAfterConflict = true
        val r1 = b.sync()
        assertEquals(1, r1.conflictsResolved)
        assertIs<SyncStatus.Offline>(r1.status)
        assertEquals(2L, b.db.outbox.all().single().baseVersion, "outbox の行も新しい土台に書き換わる")

        val b2 = b.restart(server)
        server.failPutsAfterConflict = false
        val r2 = b2.sync()
        assertEquals(0, r2.conflictsResolved, "再び 409 にならない")
        assertEquals(1, r2.pushed, "1 回の送信で通る")
        assertEquals(0, b2.db.outbox.size())
        val got = b2.repo.get(SHARED, id)!!
        assertEquals("from-B", (got.content as? LoginItem)?.password, "failure=${got.failure} v=${got.version}")
        assertEquals(listOf(3L, 2L, 1L), server.ledger.history(id).map { it.version })
    }

    @Test
    fun rejectedChangeStaysInQueueAndIsListed() {
        val server = MockServer()
        val vk = gkx.domain.KeyHierarchy().newVaultKey()
        val a = Device("m-a", server, vk)
        val id = a.repo.create(login, SHARED)
        a.sync()
        server.roles["m-a"] = VaultRole.VIEWER // サーバー側で権限が変わった
        a.repo.update(SHARED, id, LoginItem("銀行", "taro", "rejected"))
        val r = a.sync()
        assertEquals(1, r.rejected)
        assertIs<SyncStatus.Idle>(r.status)
        val rej = a.repo.rejectedChanges().single()
        assertEquals("viewer_cannot_write", rej.reason)
        assertEquals(PendingKind.PUT, rej.kind)
        assertEquals(SHARED, rej.vaultId)
        assertEquals(id, rej.itemId)
        assertEquals(1L, rej.baseVersion)
        assertEquals(1, a.db.outbox.size(), "キューに残る")
        assertEquals(0, a.sync().rejected, "拒否済みは再送しない")
        assertTrue(a.repo.history(SHARED, id).first().isPending, "ローカル版は残り、未送信と分かる")
    }

    @Test
    fun rebaserNeedsUnlockedSession() {
        val (d, _) = setup()
        d.repo.create(login)
        val change = d.store.pendingChanges().single()
        val rebaser = ItemPayloadRebaser(d.db, d.session, d.keys)
        val blob = rebaser.rebase(change, 5)
        val opened = d.keys.openItem(
            d.session.vaultKeyFrom(d.db, change.vaultId)!!, change.vaultId, change.itemId, 5, gkx.domain.ItemSchema.CURRENT, blob,
        )
        assertIs<gkx.domain.ItemOpenResult.Opened>(opened)
        assertIs<gkx.domain.ItemOpenResult.Failed>(
            d.keys.openItem(d.session.vaultKeyFrom(d.db, change.vaultId)!!, change.vaultId, change.itemId, 2, gkx.domain.ItemSchema.CURRENT, blob),
            "新しい版番号が AD に入る",
        )
        d.session.lock()
        assertFailsWith<SessionLockedException> { rebaser.rebase(change, 6) }
    }
}
