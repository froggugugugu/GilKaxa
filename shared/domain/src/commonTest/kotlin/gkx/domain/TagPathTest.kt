package gkx.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 階層タグ(FR-026)の書式と、アイテムの JSON での持ち方。 */
class TagPathTest {
    @Test
    fun normalizesSegmentsAndKnowsTheHierarchy() {
        assertEquals("銀行/メイン", TagPath.normalize(" 銀行 / メイン/"))
        assertEquals("a/b", TagPath.normalize("//a///b"))
        assertNull(TagPath.normalize(" / "))
        assertEquals(listOf("仕事", "銀行", "銀行/メイン"), TagPath.normalizeAll(listOf("銀行/メイン", "銀行", " 銀行 ", "", "仕事")))
        assertEquals("銀行", TagPath.parent("銀行/メイン"))
        assertNull(TagPath.parent("銀行"))
        assertEquals("メイン", TagPath.leaf("銀行/メイン"))
        assertTrue(TagPath.isUnder("銀行/メイン", "銀行"))
        assertTrue(TagPath.isUnder("銀行", "銀行"))
        assertFalse(TagPath.isUnder("銀行口座", "銀行"), "同じ文字で始まる別のタグは下ではない")
        assertFalse(TagPath.isStored("a/ b"))
        assertFalse(TagPath.isStored("a\nb"))
        assertFalse(TagPath.isStored("x".repeat(TagPath.MAX_LENGTH + 1)))
        assertTrue(TagPath.isStored("x".repeat(TagPath.MAX_LENGTH)))
    }

    @Test
    fun tagsRoundTripInTheItemJsonForEveryTypeAndAreOmittedWhenEmpty() {
        val items = listOf(
            LoginItem("銀行", "u", "p", "https://bank.example", null, null),
            SecureNoteItem("メモ", "本文"),
            CreditCardItem("カード", "4111111111111111", "2030-01"),
        )
        for (item in items) {
            assertTrue("tags" !in ItemSchema.encode(item).decodeToString(), "タグが無ければキーを出さない(既存の暗号文と同じ形)")
            val tagged = item.withTags(listOf("銀行/メイン", " 仕事 ", "銀行/メイン"))
            assertEquals(listOf("仕事", "銀行/メイン"), tagged.tags)
            val json = ItemSchema.encode(tagged).decodeToString()
            assertTrue(json.endsWith(",\"tags\":[\"仕事\",\"銀行/メイン\"]}"), json)
            assertEquals(tagged, assertIs<ItemOpenResult.Opened>(ItemSchema.decodeResult(json.encodeToByteArray(), ItemSchema.CURRENT)).content)
            assertEquals(item, tagged.withTags(emptyList()))
            // 衝突の印はタグの後ろ
            val both = ItemSchema.encode(tagged.withConflictOf("11111111-1111-4111-8111-111111111111")).decodeToString()
            assertTrue(both.endsWith(",\"tags\":[\"仕事\",\"銀行/メイン\"],\"conflict_of\":\"11111111-1111-4111-8111-111111111111\"}"), both)
        }
    }

    @Test
    fun readingToleratesOrderAndSpacingButNotBrokenTags() {
        fun read(tags: String) = ItemSchema.decodeResult("{\"type\":\"secure_note\",\"name\":\"n\",\"body\":\"b\",\"tags\":$tags}".encodeToByteArray(), ItemSchema.CURRENT)
        assertEquals(listOf("a", "b/c"), assertIs<ItemOpenResult.Opened>(read("[\"b / c\",\"a\",\"a\"]")).content.tags)
        assertEquals(emptyList(), assertIs<ItemOpenResult.Opened>(read("null")).content.tags)
        assertEquals(emptyList(), assertIs<ItemOpenResult.Opened>(read("[]")).content.tags)
        for (bad in listOf("\"a\"", "[1]", "[\"${"x".repeat(TagPath.MAX_LENGTH + 1)}\"]", (1..TagPath.MAX_TAGS + 1).joinToString(",", "[", "]") { "\"t$it\"" })) {
            assertEquals(ItemOpenResult.Failed(OpenFailure.INVALID_CONTENT), read(bad), bad.take(20))
        }
    }

    @Test
    fun savingRejectsTagsThatAreNotInStoredForm() {
        assertFailsWith<IllegalArgumentException> { ItemSchema.encode(SecureNoteItem("n", "b", tags = listOf("b", "a"))) }
        assertFailsWith<IllegalArgumentException> { ItemSchema.encode(SecureNoteItem("n", "b", tags = listOf(" a"))) }
        assertFailsWith<IllegalArgumentException> { ItemSchema.encode(SecureNoteItem("n", "b").withTags(List(TagPath.MAX_TAGS + 1) { "t$it" })) }
    }
}
