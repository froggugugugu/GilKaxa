package gkx.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 衝突の写しの印(`conflict_of`。FR-024)は暗号文の中の JSON に置く。 */
class ConflictMarkTest {
    private val original = "11111111-1111-4111-8111-111111111111"

    @Test
    fun markRoundTripsForEveryTypeAndIsAbsentByDefault() {
        val items = listOf(
            LoginItem("銀行", "u", "p", "https://bank.example", null, null),
            SecureNoteItem("メモ", "本文"),
            CreditCardItem("カード", "4111111111111111", "2030-01"),
        )
        for (item in items) {
            assertNull(item.conflictOf)
            assertTrue("conflict_of" !in ItemSchema.encode(item).decodeToString(), "印が無ければキーを出さない(既存の暗号文と同じ形)")
            val marked = item.withConflictOf(original)
            val json = ItemSchema.encode(marked).decodeToString()
            assertTrue(json.endsWith(",\"conflict_of\":\"$original\"}"), json)
            val back = assertIs<ItemOpenResult.Opened>(ItemSchema.decodeResult(json.encodeToByteArray(), ItemSchema.CURRENT)).content
            assertEquals(marked, back)
            assertEquals(original, back.conflictOf)
            // 印を外すと元の保存値に戻る(ほかの項目は変えない)
            assertEquals(item, back.withConflictOf(null))
        }
    }

    @Test
    fun invalidMarkIsRejected() {
        assertFailsWith<IllegalArgumentException> { ItemSchema.encode(SecureNoteItem("メモ", "本文", "not-a-uuid")) }
        for (bad in listOf("\"x\"", "5", "\"ABCDEF00-1111-4111-8111-111111111111\"")) {
            val json = "{\"type\":\"secure_note\",\"name\":\"n\",\"body\":\"b\",\"conflict_of\":$bad}"
            assertEquals(ItemOpenResult.Failed(OpenFailure.INVALID_CONTENT), ItemSchema.decodeResult(json.encodeToByteArray(), ItemSchema.CURRENT), bad)
        }
        // null は「印なし」
        val json = "{\"type\":\"secure_note\",\"name\":\"n\",\"body\":\"b\",\"conflict_of\":null}"
        assertNull(assertIs<ItemOpenResult.Opened>(ItemSchema.decodeResult(json.encodeToByteArray(), ItemSchema.CURRENT)).content.conflictOf)
    }

    @Test
    fun keepBothPolicyAsksForACopyAndOrdersVersionsLikeLastWriterWins() {
        val latest = ItemVersion(3, 9, byteArrayOf(1))
        val r = assertIs<ConflictResolution.KeepBoth>(KeepBothOnConflict.onConflict(latest))
        assertEquals(3, r.fallback.newBaseVersion)
        assertEquals(LastWriterWins.compare(latest.stamp, ItemVersion(4, 10, byteArrayOf(2)).stamp), KeepBothOnConflict.compare(latest.stamp, ItemVersion(4, 10, byteArrayOf(2)).stamp))
    }
}
