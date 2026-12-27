package gkx.app.search

import gkx.app.vault.Device
import gkx.app.vault.M_A
import gkx.app.vault.M_B
import gkx.app.vault.MockServer
import gkx.app.vault.SHARED
import gkx.app.wiring.ItemForm
import gkx.domain.LoginItem
import gkx.domain.SecureNoteItem
import gkx.domain.withTags
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 階層タグと端末の中の検索(FR-026。T133)。 */
class ItemSearchTest {
    private fun device(server: MockServer = MockServer()) = Device(M_A, server, gkx.domain.KeyHierarchy().newVaultKey())

    private fun seeded(): Pair<Device, Map<String, String>> {
        val d = device()
        val ids = LinkedHashMap<String, String>()
        fun add(key: String, c: gkx.domain.ItemContent, vararg tags: String) {
            ids[key] = d.repo.create(c.withTags(tags.toList()), SHARED)
        }
        add("main", LoginItem("みずほ銀行", "taro@example.com", "secret-pw-1", url = "https://www.mizuho.example/login"), "銀行/メイン", "家計")
        add("sub", LoginItem("ゆうちょ", "hanako", "secret-pw-2", url = "https://yucho.example", notes = "mizuho とは別"), "銀行/サブ")
        add("shop", LoginItem("Amazon", "taro@example.com", "secret-pw-3", url = "https://amazon.example"), "買い物")
        add("note", SecureNoteItem("銀行口座の暗証メモ", "1234 mizuho"))
        return d to ids
    }

    private fun ItemSearchIndex.ids(query: String, tag: String = "") = items(query, tag).map { it.itemId }

    @Test
    fun tagTreePutsChildTagsUnderTheirParent() {
        val (d, ids) = seeded()
        val index = ItemSearchIndex(d.repo.list())
        val tree = index.tagTree
        assertEquals(listOf("家計", "買い物", "銀行"), tree.map { it.path })
        val bank = tree.single { it.path == "銀行" }
        assertEquals(2, bank.count, "下のタグのアイテムを数える(親のタグそのものは誰にも付いていない)")
        assertEquals(0, bank.depth)
        assertEquals(listOf("銀行/サブ" to "サブ", "銀行/メイン" to "メイン"), bank.children.map { it.path to it.name })
        assertTrue(bank.children.all { it.depth == 1 && it.count == 1 && it.children.isEmpty() })
        assertEquals(listOf("家計", "買い物", "銀行/サブ", "銀行/メイン"), index.allTags)

        // バッジの絞り込み: 親で絞ると下のタグのものも出る
        assertEquals(setOf(ids["main"], ids["sub"]), index.ids("", "銀行").toSet())
        assertEquals(listOf(ids["main"]), index.ids("", " 銀行 / メイン "))
        assertTrue(index.ids("", "銀").isEmpty(), "タグの途中までの文字では絞らない")
        assertEquals(4, index.ids("").size)
    }

    @Test
    fun searchHitsNameUrlUsernameAndTagsButNeverSecrets() {
        val (d, ids) = seeded()
        val index = ItemSearchIndex(d.repo.list())
        assertEquals(listOf(ids["note"]), index.ids("銀行口座"), "名前")
        assertEquals(setOf(ids["main"], ids["sub"], ids["note"]), index.ids("銀行").toSet(), "名前とタグ")
        assertEquals(ids["note"], index.ids("銀行").first(), "名前の先頭からの一致が上")
        assertEquals(listOf(ids["main"]), index.ids("mizuho"), "URL(メモ・本文の mizuho には当たらない)")
        assertEquals(setOf(ids["main"], ids["shop"]), index.ids("taro@").toSet(), "ユーザー名")
        assertEquals(listOf(ids["shop"]), index.ids("買い物"), "タグ")
        assertEquals(listOf(ids["sub"]), index.ids("サブ"), "タグの下の段")
        for (secret in listOf("secret-pw", "1234", "別")) assertTrue(index.ids(secret).isEmpty(), secret)
        // 語はすべてに当たるものだけ。タグの絞り込みと組み合わせられる
        assertEquals(listOf(ids["shop"]), index.ids("taro amazon"))
        assertEquals(listOf(ids["main"]), index.ids("taro", "銀行"))
        assertTrue(index.ids("taro yucho").isEmpty())
    }

    @Test
    fun searchIsFuzzyAndIgnoresCaseWidthAndKana() {
        val d = device()
        val amazon = d.repo.create(LoginItem("Amazon", "u", "p"), SHARED)
        val amex = d.repo.create(LoginItem("アメックス カード", "u", "p"), SHARED)
        val index = ItemSearchIndex(d.repo.list())
        assertEquals(listOf(amazon), index.ids("AMAZON"))
        assertEquals(listOf(amazon), index.ids("amazon"), "全角の英字")
        assertEquals(listOf(amex), index.ids("あめっくす"), "ひらがなでカタカナに当たる")
        assertEquals(listOf(amex), index.ids(" カード "))
        assertEquals(listOf(amazon), index.ids("amzn"), "文字が順に現れればよい(あいまい)")
        assertTrue(index.ids("an").isEmpty(), "2 文字以下はあいまいにしない")
        assertTrue(index.ids("nozama").isEmpty())
        // 先頭からの一致・名前の一致が上
        val other = d.repo.create(LoginItem("通販", "amazon-user", "p"), SHARED)
        assertEquals(listOf(amazon, other), ItemSearchIndex(d.repo.list()).ids("amazon"))
        assertEquals("ItemSearchIndex(3)", ItemSearchIndex(d.repo.list()).toString())
    }

    @Test
    fun tagsAreEncryptedOnTheServerAndSyncToOtherDevices() {
        val server = MockServer()
        val vk = gkx.domain.KeyHierarchy().newVaultKey()
        val a = Device(M_A, server, vk)
        val b = Device(M_B, server, vk)
        val id = a.repo.create(LoginItem("銀行", "u", "p"), SHARED)
        assertTrue(a.repo.setTags(SHARED, id, listOf(" Ginkou-Tag / Main ", "Kakei-Tag")))
        assertFalse(a.repo.setTags(SHARED, id, listOf("Kakei-Tag", "Ginkou-Tag/Main")), "同じなら書かない")
        a.sync(); b.sync()
        assertEquals(listOf("Ginkou-Tag/Main", "Kakei-Tag"), b.repo.get(SHARED, id)!!.content!!.tags)
        for (v in server.history(id)) {
            val dump = v.blob.decodeToString()
            for (plain in listOf("Ginkou-Tag", "Kakei-Tag", "tags")) assertFalse(plain in dump, "サーバーにタグの平文が無い")
        }
        // 付け外し
        assertTrue(b.repo.setTags(SHARED, id, listOf("Kakei-Tag")))
        b.sync(); a.sync()
        assertEquals(listOf("Kakei-Tag"), a.repo.get(SHARED, id)!!.content!!.tags)
    }

    @Test
    fun formsWithoutTagsKeepStoredTagsAndFormsWithTagsReplaceThem() {
        val d = device()
        val id = d.repo.create(LoginItem("銀行", "u", "p").withTags(listOf("銀行/メイン")), SHARED)
        val stored = ItemForm.of(d.repo.get(SHARED, id)!!.content!!)
        assertEquals(listOf("銀行/メイン"), stored.tags)
        assertFalse(stored.tagsUnspecified)

        // タグを運ばない画面からの編集: タグは残る
        val legacy = ItemForm.login("銀行", "u", "p2", "", "")
        assertTrue(legacy.tagsUnspecified)
        d.repo.update(SHARED, id, legacy.toContent(), keepTags = legacy.tagsUnspecified)
        assertEquals(listOf("銀行/メイン"), d.repo.get(SHARED, id)!!.content!!.tags)
        assertEquals("p2", (d.repo.get(SHARED, id)!!.content as LoginItem).password)

        // タグを指定した形: 置き換える(空なら全部外す)
        val edited = legacy.withTags(listOf(" 家計 ", "銀行 / サブ", " / "))
        assertTrue(edited.isValid)
        assertTrue(edited.invalidTags().isEmpty())
        d.repo.update(SHARED, id, edited.toContent(), keepTags = edited.tagsUnspecified)
        assertEquals(listOf("家計", "銀行/サブ"), d.repo.get(SHARED, id)!!.content!!.tags)
        d.repo.update(SHARED, id, legacy.withTags(emptyList()).toContent(), keepTags = false)
        assertTrue(d.repo.get(SHARED, id)!!.content!!.tags.isEmpty())

        val tooLong = legacy.withTags(listOf("x".repeat(200)))
        assertFalse(tooLong.isValid)
        assertEquals(1, tooLong.invalidTags().size)
        assertEquals("tags", tooLong.issues().single().field)
    }
}
