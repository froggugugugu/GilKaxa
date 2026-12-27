package gkx.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs

/** 2 回目のレビュー指摘(SHOULD 4〜6)の負例。 */
class ReviewFixTest {
    private fun parseStr(body: String): String = (Json.parse("\"$body\"") as JsonString).value

    @Test
    fun unicodeEscapeAcceptsOnlyFourAsciiHexDigits() {
        assertEquals("A", parseStr("\\u0041"))
        assertEquals("\u00e9", parseStr("\\u00E9"))
        assertEquals("\u00e9", parseStr("\\u00e9"))
        for (bad in listOf("\\u+041", "\\u-041", "\\u\uFF10\uFF10\uFF14\uFF11", "\\u00\uFF21\uFF21", "\\u004", "\\u00g1", "\\u 041")) {
            assertFailsWith<JsonException>(bad) { parseStr(bad) }
        }
    }

    @Test
    fun loneSurrogatesAreRejected() {
        // 正しい対は受ける
        assertEquals("\uD83D\uDE00", parseStr("\\uD83D\\uDE00"))
        assertEquals("\uD83D\uDE00", parseStr("\uD83D\uDE00"))
        for (bad in listOf("\\uD83D", "\\uDE00", "\\uD83Dx", "\\uDE00\\uD83D", "\\uD83D\\u0041", "\uD83D", "\uDE00", "a\uD83D", "\uDE00\\uD83D")) {
            assertFailsWith<JsonException>("孤立サロゲート") { parseStr(bad) }
        }
    }

    @Test
    fun itemSchemaRejectsContentWithLoneSurrogate() {
        // 復号した本文に孤立サロゲートのエスケープがあれば INVALID_CONTENT(JVM と iOS で別の平文にならない)
        val json = """{"type":"secure_note","name":"n","body":"\uD83D"}""".replace("\uD83D", "\\uD83D")
        val r = ItemSchema.decodeResult(json.encodeToByteArray(), ItemSchema.CURRENT)
        assertEquals(ItemOpenResult.Failed(OpenFailure.INVALID_CONTENT), r)
        // 保存側も、孤立サロゲートを含む文字列は拒否する
        assertFailsWith<IllegalArgumentException> { ItemSchema.encode(SecureNoteItem("n", "x\uD83Dy")) }
        assertFailsWith<IllegalArgumentException> { ItemSchema.encode(LoginItem("n\uDE00", "u", "p")) }
    }

    @Test
    fun redeliveryWithDifferentNullableMetadataIsDuplicateNotWarning() {
        val blob = byteArrayOf(1, 2, 3)
        val h = ItemHistory()
        assertEquals(ApplyOutcome.Applied, h.offer(ItemVersion(1, 5, blob, authorMember = "m1", createdAt = 100), 0))
        // 同じ版の再配信。409 の latest などは author / created_at を持たないことがある
        assertEquals(ApplyOutcome.Duplicate, h.offer(ItemVersion(1, 5, blob.copyOf()), 5))
        assertEquals(ApplyOutcome.Duplicate, h.offer(ItemVersion(1, 5, blob.copyOf(), authorMember = "", createdAt = 0), 5))
        assertEquals(ItemVersion(1, 5, blob, authorMember = "m1", createdAt = 100), ItemVersion(1, 5, blob.copyOf()))
        assertEquals(ItemVersion(1, 5, blob, authorMember = "m1").hashCode(), ItemVersion(1, 5, blob.copyOf()).hashCode())
    }

    @Test
    fun redeliveryWithDifferentContentSeqOrTombstoneStillWarns() {
        val blob = byteArrayOf(1, 2, 3)
        val h = ItemHistory()
        assertEquals(ApplyOutcome.Applied, h.offer(ItemVersion(1, 5, blob), 0))
        assertIs<ApplyOutcome.RollbackWarning>(h.offer(ItemVersion(1, 5, byteArrayOf(9)), 5), "blob 違い")
        assertIs<ApplyOutcome.RollbackWarning>(h.offer(ItemVersion(1, 6, blob), 5), "seq 違い")
        assertIs<ApplyOutcome.RollbackWarning>(h.offer(ItemVersion(1, 5, blob, deleted = true), 5), "deleted 違い")
        assertEquals(1, h.all.size)
    }

    @Test
    fun toStringDoesNotLeakItemNameOrSecrets() {
        val login = LoginItem("MyBankName", "user-x", "pw-secret", "https://bank.example", "note-secret")
        val note = SecureNoteItem("DiaryTitle", "body-secret")
        for (leak in listOf("MyBankName", "user-x", "pw-secret", "bank.example", "note-secret")) {
            assertFalse(leak in login.toString(), "LoginItem.toString が $leak を出す")
            assertFalse(leak in ItemOpenResult.Opened(login).toString(), "Opened.toString が $leak を出す")
        }
        assertFalse("DiaryTitle" in note.toString())
        assertFalse("body-secret" in note.toString())
    }

    // --- MUST-6: seq の使い回し ---

    @Test
    fun seqReusedByAnotherVersionOfSameItemIsRollbackWarning() {
        val h = ItemHistory()
        assertEquals(ApplyOutcome.Applied, h.offer(ItemVersion(1, 5, byteArrayOf(1)), 0))
        assertEquals(ApplyOutcome.Applied, h.offer(ItemVersion(2, 6, byteArrayOf(2)), 5))
        assertIs<ApplyOutcome.RollbackWarning>(h.offer(ItemVersion(3, 6, byteArrayOf(3)), 6), "最新版と同じ seq の別の版")
        assertIs<ApplyOutcome.RollbackWarning>(h.offer(ItemVersion(4, 5, byteArrayOf(4)), 0), "古い版と同じ seq")
        assertEquals(listOf(1L, 2L), h.all.map { it.version })
    }

    @Test
    fun seqOwnedByAnotherItemVaultOrVersionIsRollbackWarning() {
        val owner = SeqOwner(VAULT_A, ITEM_1, 2)
        assertIs<ApplyOutcome.RollbackWarning>(RollbackDetector.checkSeqReuse(owner, VAULT_A, ITEM_2, 1, 10), "別のアイテム")
        assertIs<ApplyOutcome.RollbackWarning>(RollbackDetector.checkSeqReuse(owner, VAULT_B, ITEM_1, 2, 10), "別の保管庫")
        assertIs<ApplyOutcome.RollbackWarning>(RollbackDetector.checkSeqReuse(owner, VAULT_A, ITEM_1, 3, 10), "別の版")
    }

    @Test
    fun seqOwnedBySameVersionOrUnusedIsNotAWarning() {
        assertEquals(null, RollbackDetector.checkSeqReuse(null, VAULT_A, ITEM_1, 1, 10), "未使用の seq")
        assertEquals(null, RollbackDetector.checkSeqReuse(SeqOwner(VAULT_A, ITEM_1, 2), VAULT_A, ITEM_1, 2, 10), "同じ版の再配信")
    }

    @Test
    fun canonicalUuidCheck() {
        assertEquals(true, isCanonicalUuid(ITEM_1))
        assertEquals(true, isCanonicalUuid("00000000-0000-0000-0000-000000000000"))
        for (bad in listOf(
            ITEM_1.uppercase(), ITEM_1.dropLast(1) + "A", ITEM_1.dropLast(1), ITEM_1 + "0", ITEM_1.dropLast(1) + "g",
            ITEM_1.dropLast(1) + "\uFF11", ITEM_1.replace("-", ""), "8791b1267-738-4d3b-8cf3-ec38a64a9a18", " $ITEM_1", "",
        )) {
            assertFalse(isCanonicalUuid(bad), bad)
        }
    }

    @Test
    fun openItemWithNonCanonicalIdFailsWithoutThrowing() {
        val kh = KeyHierarchy(CounterRandom())
        val vk = kh.newVaultKey()
        val sealed = kh.sealItem(vk, VAULT_A, ITEM_1, 1, SecureNoteItem("n", "b"))
        assertIs<ItemOpenResult.Opened>(kh.openItem(vk, VAULT_A, ITEM_1, 1, sealed.schemaVer, sealed.blob))
        for (bad in listOf(ITEM_1.uppercase(), "not-a-uuid-not-a-uuid-not-a-uuid-xxxx", "")) {
            assertEquals(
                ItemOpenResult.Failed(OpenFailure.AUTHENTICATION_FAILED),
                kh.openItem(vk, VAULT_A, bad, 1, sealed.schemaVer, sealed.blob), bad,
            )
            assertEquals(null, kh.openItemBytes(vk, bad, ITEM_1, 1, sealed.schemaVer, sealed.blob), bad)
            assertFailsWith<IllegalArgumentException>(bad) { kh.sealItem(vk, VAULT_A, bad, 1, SecureNoteItem("n", "b")) }
        }
    }
}
