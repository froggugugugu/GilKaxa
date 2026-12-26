package gkx.app.passkey

import gkx.app.vault.TestDirs
import gkx.app.wiring.passkeyInboxAt
import gkx.domain.KeyHierarchy
import gkx.domain.PasskeyItem
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** メモリの上の受け渡し領域(テスト用)。[failWrites] で書き込みの失敗を起こせる。 */
class MemoryInboxFiles : PasskeyInboxFiles {
    val files = LinkedHashMap<String, String>()
    var failWrites = false
    override fun list(): List<String> = files.keys.toList()
    override fun read(name: String): String? = files[name]
    override fun write(name: String, text: String) {
        check(!failWrites) { "書けない" }
        files[name] = text
    }
    override fun delete(name: String) {
        files.remove(name)
    }
}

/** テスト用のパスキー(鍵は端末の中で作ったもの。どのサイトにも登録していない)。 */
internal fun newTestPasskey(rpId: String = "example.com", username: String = "alice@example.com"): PasskeyItem {
    val created = PasskeyAuthenticator.create(rpId)
    return PasskeyItem(rpId, rpId, username, null, byteArrayOf(1, 2, 3, 4), created.credentialId, created.privateKey, 1_795_000_000)
        .also { created.wipe() }
}

class PasskeyInboxTest {
    private val keys = KeyHierarchy()
    private val vk = keys.newVaultKey()
    private val vault = "11111111-1111-4111-8111-111111111111"
    private val id1 = "22222222-2222-4222-8222-222222222222"
    private val id2 = "33333333-3333-4333-8333-333333333333"

    @Test
    fun putThenScanAndOpen() {
        val files = MemoryInboxFiles()
        val inbox = PasskeyInbox(files, keys)
        val item = newTestPasskey()
        inbox.put(vk, vault, id2, item, 100)
        inbox.put(vk, vault, id1, newTestPasskey("other.example"), 200)
        assertEquals(setOf("$id1.json", "$id2.json"), files.files.keys)

        val scan = inbox.scan()
        assertEquals(0, scan.unreadable)
        assertEquals(listOf(id1, id2), scan.entries.map { it.itemId }, "アイテム ID 順")
        assertEquals(listOf(200L, 100L), scan.entries.map { it.createdAt })
        assertTrue(scan.entries.all { it.vaultId == vault })
        assertEquals(item, inbox.open(vk, scan.entries[1]))
        assertEquals("other.example", assertNotNull(inbox.open(vk, scan.entries[0])).relyingParty)

        inbox.remove(id2)
        inbox.remove(id2) // 無くてもよい
        inbox.remove("../$id1") // 形が違う ID では何も消さない
        assertEquals(listOf(id1), inbox.scan().entries.map { it.itemId })
    }

    @Test
    fun fileHoldsNoPlaintext() {
        val files = MemoryInboxFiles()
        val item = newTestPasskey("secret-site.example", "hanako@secret-site.example")
        PasskeyInbox(files, keys).put(vk, vault, id1, item, 100)
        val text = files.files.getValue("$id1.json")
        assertTrue(text.startsWith("""{"v":1,"vault_id":"$vault","item_id":"$id1","version":1,"schema_ver":1,"blob_b64":""""), text.take(120))
        assertTrue(text.endsWith(""","created_at":100}"""))
        // サイト・ユーザー名・ユーザーハンドル・クレデンシャル ID・秘密鍵は暗号文の中だけ(平文でも Base64 でも現れない)
        val b64 = kotlin.io.encoding.Base64
        @OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
        for (secret in listOf(item.credentialId, item.privateKey, item.privateKey.copyOfRange(36, 68))) {
            assertFalse(text.contains(b64.encode(secret)))
        }
        assertFalse(text.contains("secret-site"))
        assertFalse(text.contains("hanako"))
        assertFalse(text.contains("AQIDBA"), "ユーザーハンドル")
    }

    @Test
    fun wrongKeyOrSwappedIdsDoNotOpen() {
        val files = MemoryInboxFiles()
        val inbox = PasskeyInbox(files, keys)
        inbox.put(vk, vault, id1, newTestPasskey(), 100)
        val entry = inbox.scan().entries.single()
        assertNull(inbox.open(keys.newVaultKey(), entry), "別の鍵")

        // 中の ID を書き換える(ファイル名も合わせる)と AD が合わない
        files.files["$id2.json"] = files.files.getValue("$id1.json").replace(id1, id2)
        val swapped = inbox.scan().entries.single { it.itemId == id2 }
        assertNull(inbox.open(vk, swapped), "別のアイテム ID")
        files.files["$id1.json"] = files.files.getValue("$id1.json").replace(vault, "44444444-4444-4444-8444-444444444444")
        assertNull(inbox.open(vk, inbox.scan().entries.single { it.itemId == id1 }), "別の保管庫 ID")
    }

    @Test
    fun malformedFilesAreCountedAndKept() {
        val files = MemoryInboxFiles()
        val inbox = PasskeyInbox(files, keys)
        inbox.put(vk, vault, id1, newTestPasskey(), 100)
        val good = files.files.getValue("$id1.json")
        files.files["$id2.json"] = good.dropLast(10) // 途中で切れた
        files.files["not-a-uuid.json"] = good
        files.files["55555555-5555-4555-8555-555555555555.json"] = good // 名前と中の ID が違う
        files.files["66666666-6666-4666-8666-666666666666.json"] = "{}"
        files.files["77777777-7777-4777-8777-777777777777.json"] = good.replace("\"v\":1", "\"v\":2").replace(id1, "77777777-7777-4777-8777-777777777777")
        files.files["$id1.json.tmp"] = good.take(20) // 書きかけ(一時ファイル)は数えない
        files.files[".DS_Store"] = "x"

        val scan = inbox.scan()
        assertEquals(listOf(id1), scan.entries.map { it.itemId })
        assertEquals(5, scan.unreadable)
        assertEquals(8, files.files.size, "読めないファイルも消さない")
    }

    @Test
    fun failedWriteLeavesNothing() {
        val files = MemoryInboxFiles().apply { failWrites = true }
        val inbox = PasskeyInbox(files, keys)
        assertFailsWith<IllegalStateException> { inbox.put(vk, vault, id1, newTestPasskey(), 100) }
        assertTrue(files.files.isEmpty())
        assertFailsWith<IllegalArgumentException> { inbox.put(vk, vault, "x", newTestPasskey(), 100) }
    }

    @Test
    fun realDirectoryRoundTrip() {
        val dir = TestDirs.newTempDir()
        // ディレクトリがまだ無くても読める(空)。書くときに作る
        assertTrue(passkeyInboxAt(dir).scan().entries.isEmpty())
        val item = newTestPasskey()
        passkeyInboxAt(dir).put(vk, vault, id1, item, 100)
        passkeyInboxAt(dir).put(vk, vault, id2, newTestPasskey(), 100)
        // 別のプロセスに相当: 同じ場所を開き直す
        val other = passkeyInboxAt(dir)
        val scan = other.scan()
        assertEquals(listOf(id1, id2), scan.entries.map { it.itemId })
        assertEquals(0, scan.unreadable)
        assertContentEquals(item.privateKey, assertNotNull(other.open(vk, scan.entries[0])).privateKey)
        other.remove(id1)
        assertEquals(listOf(id2), passkeyInboxAt(dir).scan().entries.map { it.itemId })
    }

    @Test
    fun scanReadsAtMostTheEntryLimitAndCountsTheRest() {
        val files = MemoryInboxFiles()
        val inbox = PasskeyInbox(files, keys)
        val item = newTestPasskey()
        fun id(n: Int) = "00000000-0000-4000-8000-" + n.toString().padStart(12, '0')
        inbox.put(vk, vault, id(1), item, 1)
        val one = files.files.getValue(id(1) + ".json")
        // 同じ中身を別の名前で置く(上限の確認には中身の形だけあればよい。開けるかは別のテスト)
        for (n in 2..PasskeyInbox.MAX_ENTRIES + 5) files.files[id(n) + ".json"] = one.replace(id(1), id(n))
        var reads = 0
        val counting = object : PasskeyInboxFiles by files {
            override fun read(name: String): String? = files.read(name).also { reads++ }
        }
        val scan = PasskeyInbox(counting, keys).scan()
        assertEquals(PasskeyInbox.MAX_ENTRIES, scan.entries.size)
        assertEquals(5, scan.unreadable, "上限を超えた分は残りに数える")
        assertEquals(PasskeyInbox.MAX_ENTRIES, reads, "上限を超えた分は中身を読まない")
        assertEquals(id(1), scan.entries.first().itemId)
        // 取り込まれて減れば、次の回に残りが読まれる
        for (n in 1..10) inbox.remove(id(n))
        assertEquals(0, inbox.scan().unreadable)
    }

    @Test
    fun oversizedFileIsNotReadIntoMemory() {
        val dir = TestDirs.newTempDir()
        val inbox = passkeyInboxAt(dir)
        inbox.put(vk, vault, id1, newTestPasskey(), 100)
        inbox.put(vk, vault, id2, newTestPasskey(), 100)
        assertEquals(2, inbox.scan().entries.size)
        // 2 件目を、形は正しいまま(JSON の後ろに空白を足して)上限より大きくする。大きさで断るので、形が正しくても読まない
        val path = "$dir/${PasskeyInbox.DIRECTORY_NAME}/$id2.json"
        val padded = assertNotNull(gkx.app.wiring.readAppFile(path)) + " ".repeat(PasskeyInbox.MAX_FILE_BYTES.toInt())
        gkx.app.wiring.writeAppFileAtomically(path, padded)
        val scan = passkeyInboxAt(dir).scan()
        assertEquals(listOf(id1), scan.entries.map { it.itemId })
        assertEquals(1, scan.unreadable, "大きすぎるファイルは残りに数え、消さない")
        assertEquals(padded.length.toLong(), gkx.app.wiring.appFileSize(path))
        assertNull(gkx.app.wiring.appFileSize("$dir/none"))
    }
}
