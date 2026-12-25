package gkx.app.vault

import gkx.domain.LoginItem
import gkx.platform.ManualClock
import gkx.storage.MemberRole
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** ゴミ箱と履歴からの復元(FR-025。T132)。2 台の端末と模擬サーバー。 */
class TrashAndHistoryTest {
    private fun login(pass: String) = LoginItem("銀行", "taro", pass, url = "https://bank.example")
    private fun ItemRepository.pass(id: String) = (get(SHARED, id)?.content as? LoginItem)?.password
    private val day = 24L * 60 * 60 * 1000

    private fun pair(): Pair<Device, Device> {
        val server = MockServer()
        val vk = gkx.domain.KeyHierarchy().newVaultKey()
        return Device(M_A, server, vk) to Device(M_B, server, vk)
    }

    @Test
    fun deletedItemGoesToTrashAndCanBeRestoredToItsVaultOnEveryDevice() {
        val (a, b) = pair()
        val id = a.repo.create(login("v1"), SHARED)
        a.repo.update(SHARED, id, login("v2"))
        a.sync(); b.sync()
        assertTrue(b.repo.trash().isEmpty())

        a.clock.advanceBy(60_000)
        a.repo.delete(SHARED, id)
        val pending = a.repo.trash().single()
        assertTrue(pending.isPending)
        a.sync(); b.sync()

        // 別の端末のゴミ箱にも出る。内容は削除の直前の版
        val t = b.repo.trash().single()
        assertEquals(SHARED to id, t.vaultId to t.itemId)
        assertEquals("v2", (t.last?.content as LoginItem).password)
        assertEquals(M_A, t.deletedBy)
        assertEquals(t.deletedAt + ItemRepository.TRASH_RETENTION_SECONDS, t.expiresAt)
        assertTrue(t.canRestore)
        assertFalse(t.isPending)
        assertTrue(b.repo.trash(b.personalVault).isEmpty())
        assertNull(b.repo.get(SHARED, id))

        // 別の端末から戻す → 元の保管庫に、削除の次の版として戻る
        b.repo.restoreFromTrash(SHARED, id)
        assertTrue(b.repo.trash().isEmpty())
        b.sync(); a.sync()
        for (d in listOf(a, b)) {
            assertEquals("v2", d.repo.pass(id))
            assertTrue(d.repo.trash().isEmpty())
            assertEquals(listOf("v2", null, "v2", "v1"), d.repo.history(SHARED, id).map { (it.content as? LoginItem)?.password })
            assertEquals(0, d.db.outbox.size())
        }
        // ゴミ箱に無いものは戻せない
        assertFailsWith<ItemNotFoundException> { a.repo.restoreFromTrash(SHARED, id) }
        assertFailsWith<ItemNotFoundException> { a.repo.restoreFromTrash(SHARED, "00000000-0000-4000-8000-0000000003e7") }
    }

    @Test
    fun trashHidesItemsThirtyDaysAfterTheDelete() {
        val (a, _) = pair()
        val id = a.repo.create(login("v1"), SHARED)
        a.repo.delete(SHARED, id)
        a.sync()
        // 自動ロックの時計(セッション)は進めず、ゴミ箱の期限を数える時計だけを進める
        val later = ManualClock(a.clock.nowEpochMillis())
        val repo = ItemRepository(a.db, a.session, later, a.keys)
        later.advanceBy(30 * day - 1000)
        assertEquals(id, repo.trash().single().itemId)
        later.advanceBy(1000)
        assertTrue(repo.trash().isEmpty(), "30 日ちょうどで出なくなる")
        // 表示から外れても、端末に内容が残っていれば戻せる
        repo.restoreFromTrash(SHARED, id)
        assertEquals("v1", repo.pass(id))
    }

    @Test
    fun restoringAHistoryVersionWritesItAsTheNextVersion() {
        val (a, b) = pair()
        val id = a.repo.create(login("v1"), SHARED)
        a.repo.update(SHARED, id, login("v2"))
        a.repo.update(SHARED, id, login("v3"))
        a.sync(); b.sync()

        assertTrue(b.repo.restoreVersion(SHARED, id, 1))
        b.sync(); a.sync()
        for (d in listOf(a, b)) {
            assertEquals("v1", d.repo.pass(id))
            assertEquals(listOf("v1", "v3", "v2", "v1"), d.repo.history(SHARED, id).map { (it.content as LoginItem).password }, "あいだの版は履歴に残る")
        }
        // いまと同じ内容の版には何も書かない
        assertFalse(a.repo.restoreVersion(SHARED, id, 1))
        assertFalse(a.repo.restoreVersion(SHARED, id, 4))
        assertEquals(0, a.db.outbox.size())
        // 無い版・削除の版には戻せない
        assertFailsWith<ItemNotFoundException> { a.repo.restoreVersion(SHARED, id, 9) }
        a.repo.delete(SHARED, id)
        assertFailsWith<ItemNotFoundException> { a.repo.restoreVersion(SHARED, id, 5) }
        // 削除済みのアイテムも、履歴の版を選んで戻せる
        assertTrue(a.repo.restoreVersion(SHARED, id, 2))
        a.sync(); b.sync()
        assertEquals("v2", b.repo.pass(id))
        assertTrue(b.repo.trash().isEmpty())
    }

    @Test
    fun viewerCannotRestore() {
        val server = MockServer()
        val vk = gkx.domain.KeyHierarchy().newVaultKey()
        val a = Device(M_A, server, vk)
        val viewer = Device(M_B, server, vk, MemberRole.Viewer)
        val id = a.repo.create(login("v1"), SHARED)
        a.repo.update(SHARED, id, login("v2"))
        a.repo.delete(SHARED, id)
        a.sync(); viewer.sync()
        assertNotNull(viewer.repo.trash().single().last, "見るだけの人もゴミ箱は見える")
        assertFailsWith<VaultPermissionException> { viewer.repo.restoreFromTrash(SHARED, id) }
        assertFailsWith<VaultPermissionException> { viewer.repo.restoreVersion(SHARED, id, 1) }
        assertEquals(0, viewer.db.outbox.size())
    }
}
