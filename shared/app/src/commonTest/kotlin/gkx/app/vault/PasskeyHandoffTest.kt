package gkx.app.vault

import gkx.app.passkey.MemoryInboxFiles
import gkx.app.passkey.PasskeyInbox
import gkx.app.passkey.newTestPasskey
import gkx.domain.KeyHierarchy
import gkx.domain.PasskeyItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** 拡張で作ったパスキーの受け渡し(T119。ADR-018 (f)): 置く → 置いたまま読む → 本体が取り込む。 */
class PasskeyHandoffTest {
    private fun uuid(n: Int) = "00000000-0000-4000-8000-" + n.toString().padStart(12, '0')

    private val files = MemoryInboxFiles()
    private val d = Device(M_A, MockServer(), KeyHierarchy().newVaultKey())
    private var n = 0
    private val handoff = PasskeyHandoff(d.db, d.session, d.repo, PasskeyInbox(files, d.keys), d.clock, newId = { uuid(700_000 + ++n) })

    @Test
    fun stageWritesOnlyTheInbox() {
        val item = newTestPasskey()
        val (vaultId, itemId) = handoff.stage(item)
        assertEquals(d.personalVault, vaultId)
        assertEquals(setOf("$itemId.json"), files.files.keys)
        // 端末の DB には何も書かない(拡張は読み取り専用)
        assertTrue(d.repo.list().isEmpty())
        assertEquals(0, d.db.outbox.size())
        // 置いたばかりのものを読める
        val pending = handoff.pending().single()
        assertEquals(vaultId to itemId, pending.vaultId to pending.itemId)
        assertEquals(item, pending.item)
        assertEquals("PendingPasskey($vaultId/$itemId)", pending.toString())
    }

    @Test
    fun importMakesTheSameItemOnceAndRemovesTheFile() {
        val a = newTestPasskey("a.example")
        val b = newTestPasskey("b.example")
        val (vaultId, idA) = handoff.stage(a)
        val (_, idB) = handoff.stage(b)

        assertEquals(PendingPasskeyImport(2, 0), handoff.importAll())
        assertTrue(files.files.isEmpty(), "取り込んだファイルは消える")
        assertEquals(2, d.db.outbox.size(), "送信待ちに 1 件ずつ")
        assertEquals(a, assertNotNull(d.repo.get(vaultId, idA)).content)
        assertEquals(b, assertNotNull(d.repo.get(vaultId, idB)).content)
        assertEquals(1, assertNotNull(d.repo.get(vaultId, idA)).version)
        assertTrue(handoff.pending().isEmpty())

        // もう一度呼んでも増えない
        assertEquals(PendingPasskeyImport(0, 0), handoff.importAll())
        assertEquals(2, d.repo.list().size)
        assertEquals(2, d.db.outbox.size())
    }

    @Test
    fun crashBetweenCommitAndDeleteDoesNotDuplicate() {
        val (vaultId, itemId) = handoff.stage(newTestPasskey())
        val leftover = files.files.getValue("$itemId.json")
        assertEquals(1, handoff.importAll().imported)
        // DB には書けたが、ファイルを消す前に落ちた状態を作る
        files.files["$itemId.json"] = leftover
        assertTrue(handoff.pending().isEmpty(), "保管庫にあるものは受け渡し領域の側から出さない")
        assertEquals(PendingPasskeyImport(0, 0), handoff.importAll())
        assertTrue(files.files.isEmpty(), "残っていたファイルだけ消す")
        assertEquals(1, d.repo.list().size)
        assertEquals(1, d.db.outbox.size())
        assertEquals(1, d.repo.history(vaultId, itemId).size)
    }

    @Test
    fun deletedItemIsNotResurrectedByALeftoverFile() {
        val (vaultId, itemId) = handoff.stage(newTestPasskey())
        val leftover = files.files.getValue("$itemId.json")
        handoff.importAll()
        d.repo.delete(vaultId, itemId)
        files.files["$itemId.json"] = leftover
        assertEquals(PendingPasskeyImport(0, 0), handoff.importAll())
        assertTrue(d.repo.list().isEmpty(), "削除したパスキーは戻らない")
        assertTrue(handoff.pending().isEmpty())
    }

    @Test
    fun unreadableFilesStayAndAreCounted() {
        val (_, good) = handoff.stage(newTestPasskey())
        val text = files.files.getValue("$good.json")
        // 途中で切れた・別の鍵で封じた・共有の保管庫あて・別の(知らない)保管庫あて
        files.files[uuid(1) + ".json"] = text.dropLast(5)
        val other = Device(M_B, MockServer(), KeyHierarchy().newVaultKey())
        PasskeyHandoff(other.db, other.session, other.repo, PasskeyInbox(files, other.keys), other.clock, newId = { uuid(2) }).stage(newTestPasskey())
        files.files[uuid(3) + ".json"] = text.replace(good, uuid(3)).replace(d.personalVault, SHARED)

        assertEquals(PendingPasskeyImport(1, 3), handoff.importAll())
        assertEquals(setOf(uuid(1) + ".json", uuid(2) + ".json", uuid(3) + ".json"), files.files.keys, "開けないものは消さない")
        assertEquals(1, d.repo.list().size)
        assertEquals(PendingPasskeyImport(0, 3), handoff.importAll())
    }

    @Test
    fun lockedSessionDoesNothing() {
        handoff.stage(newTestPasskey())
        d.session.lock()
        assertFailsWith<SessionLockedException> { handoff.importAll() }
        assertFailsWith<SessionLockedException> { handoff.pending() }
        assertFailsWith<SessionLockedException> { handoff.stage(newTestPasskey()) }
        assertEquals(1, files.files.size)
    }

    @Test
    fun noPersonalVaultKeepsTheFiles() {
        val (_, itemId) = handoff.stage(newTestPasskey())
        val bare = Device(M_B, MockServer(), KeyHierarchy().newVaultKey(), seeded = false)
        val h = PasskeyHandoff(bare.db, bare.session, bare.repo, PasskeyInbox(files, bare.keys), bare.clock)
        assertFailsWith<NoPersonalVaultException> { h.stage(newTestPasskey()) }
        assertFailsWith<NoPersonalVaultException> { h.importAll() }
        assertTrue(h.pending().isEmpty())
        assertEquals(setOf("$itemId.json"), files.files.keys)
    }

    @Test
    fun stageRejectsInvalidPasskeyAndImportDoesNotExtendAutoLock() {
        val bad = PasskeyItem("x", "", "u", null, byteArrayOf(1), byteArrayOf(2), newTestPasskey().privateKey, null)
        assertFailsWith<IllegalArgumentException> { handoff.stage(bad) }
        assertTrue(files.files.isEmpty())

        // 取り込みは利用者の操作ではないので、自動ロックの期限を延ばさない
        handoff.stage(newTestPasskey())
        d.clock.advanceBy(UnlockedSession.DEFAULT_AUTO_LOCK_MILLIS - 1000)
        assertEquals(1, handoff.importAll().imported)
        d.clock.advanceBy(2000)
        assertTrue(d.session.checkAutoLock(), "期限どおりにロックされる")
    }

    /**
     * 共有の保管庫あて(鍵は持っている)と、中身がパスキーでないもの(鍵は合う)のエントリを置く。
     * 規則に合わないパスキーは、正しい鍵の経路では封じられない(封じるときに検査される)ので、ここでは作れない。
     */
    private fun stageWhatTheAppWouldNotImport(): Set<String> {
        val inbox = PasskeyInbox(files, d.keys)
        val sharedVk = assertNotNull(d.session.vaultKeyFrom(d.db, SHARED))
        inbox.put(sharedVk, SHARED, uuid(11), newTestPasskey("shared.example"), 100)
        val personalVk = assertNotNull(d.session.vaultKeyFrom(d.db, d.personalVault))
        val login = gkx.domain.LoginItem("ログイン", "u", "p", "https://login.example", "")
        files.files[uuid(12) + ".json"] = sealedEntry(personalVk, d.personalVault, uuid(12), login)
        // 規則に合わないパスキーは封じる時点で断られる
        val valid = newTestPasskey("invalid.example")
        val invalid = PasskeyItem("", valid.relyingParty, valid.username, null, valid.userHandle, valid.credentialId, valid.privateKey, null)
        assertFailsWith<IllegalArgumentException> { inbox.put(personalVk, d.personalVault, uuid(13), invalid, 100) }
        return setOf(uuid(11) + ".json", uuid(12) + ".json")
    }

    /** 受け渡し領域のファイルの形で、任意のアイテムを封じる(パスキーでない中身を置くため)。 */
    @OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
    private fun sealedEntry(vk: gkx.domain.VaultKey, vaultId: String, itemId: String, content: gkx.domain.ItemContent): String {
        val sealed = d.keys.sealItem(vk, vaultId, itemId, 1, content)
        val blob = kotlin.io.encoding.Base64.encode(sealed.blob)
        return """{"v":1,"vault_id":"$vaultId","item_id":"$itemId","version":1,"schema_ver":${sealed.schemaVer},"blob_b64":"$blob","created_at":100}"""
    }

    @Test
    fun pendingReturnsOnlyWhatImportWouldTake() {
        val leftovers = stageWhatTheAppWouldNotImport()
        // 本体が取り込まないものは、拡張にも見せない(見せると、同期されないまま使えるパスキーになる)
        assertTrue(handoff.pending().isEmpty())
        val (_, good) = handoff.stage(newTestPasskey("good.example"))
        assertEquals(listOf(good), handoff.pending().map { it.itemId })
        assertEquals(PendingPasskeyImport(1, 2), handoff.importAll())
        assertEquals(leftovers, files.files.keys, "取り込まないものは消さずに残す")
        assertTrue(handoff.pending().isEmpty())
        assertEquals(listOf("good.example"), d.repo.list().map { (it.content as PasskeyItem).relyingParty })
    }

    @Test
    fun wipingOnFailureZeroesWhatWasOpenedAndRethrows() {
        val a = PendingPasskey(d.personalVault, uuid(21), newTestPasskey("a.example"))
        val b = PendingPasskey(d.personalVault, uuid(22), newTestPasskey("b.example"))
        val opened = ArrayList<PendingPasskey>()
        val thrown = assertFailsWith<IllegalStateException> {
            wipingOnFailure(opened) {
                opened += a
                opened += b
                error("途中で失敗")
            }
        }
        assertEquals("途中で失敗", thrown.message)
        assertTrue(a.item.privateKey.all { it == 0.toByte() } && b.item.privateKey.all { it == 0.toByte() }, "開いた秘密鍵を残さない")
        // 例外が無ければ触らない(呼び出し側が使ってからゼロ化する)
        val c = PendingPasskey(d.personalVault, uuid(23), newTestPasskey("c.example"))
        wipingOnFailure(listOf(c)) { }
        assertTrue(c.item.privateKey.any { it != 0.toByte() })
    }
}
