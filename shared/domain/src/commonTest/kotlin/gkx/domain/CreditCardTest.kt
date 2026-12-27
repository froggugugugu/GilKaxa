package gkx.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CreditCardTest {
    // 各ブランドが公開しているテスト用の番号(実在のカードではない)
    private val visa = "4111111111111111"
    private val amex = "378282246310005"

    @Test
    fun normalizeKeepsDigitsOnly() {
        assertEquals(visa, CardNumber.normalize("4111 1111 1111 1111"))
        assertEquals(visa, CardNumber.normalize("4111-1111-1111-1111"))
        assertEquals(visa, CardNumber.normalize(" 4111　1111 11111111 "))
        assertEquals(visa, CardNumber.normalize(visa))
        assertNull(CardNumber.normalize("4111 1111 1111 111x"))
        assertNull(CardNumber.normalize("４１１１１１１１１１１１１１１１")) // 全角数字は受け付けない(保存値は半角だけ)
        assertNull(CardNumber.normalize(""))
        assertNull(CardNumber.normalize("1234567")) // 7 桁
        assertNull(CardNumber.normalize("1".repeat(20)))
        assertEquals("1".repeat(19), CardNumber.normalize("1".repeat(19)))
    }

    @Test
    fun luhn() {
        assertTrue(CardNumber.passesLuhn(visa))
        assertTrue(CardNumber.passesLuhn(amex))
        assertFalse(CardNumber.passesLuhn("4111111111111112"))
        assertFalse(CardNumber.passesLuhn("4111 1111 1111 1111")) // 保存値の形でない
        assertFalse(CardNumber.passesLuhn(""))
    }

    @Test
    fun displayNeverChangesStoredValue() {
        assertEquals("4111 1111 1111 1111", CardNumber.grouped(visa))
        assertEquals("3782 8224 6310 005", CardNumber.grouped(amex))
        assertEquals("•••• 1111", CardNumber.masked(visa))
        assertEquals("•••• 0005", CardNumber.masked(amex)) // 桁数を漏らさない固定長
        assertEquals(ItemDisplay.MASK, CardNumber.masked("abc"))
        assertEquals("abc", CardNumber.grouped("abc"))
        // 表示値を入力に戻しても保存値は同じ
        assertEquals(visa, CardNumber.normalize(CardNumber.grouped(visa)))
        // 伏せ字の表示は保存値に戻らない(保存させない)
        assertNull(CardNumber.normalize(CardNumber.masked(visa)))
    }

    @Test
    fun expiryInputAndDisplay() {
        assertEquals("2031-07", CardExpiry.normalize("2031-07"))
        assertEquals("2031-07", CardExpiry.normalize("07/31"))
        assertEquals("2031-07", CardExpiry.normalize(" 7 / 2031 "))
        assertEquals("2031-12", CardExpiry.normalize("12/31"))
        for (bad in listOf("", "13/31", "0/31", "07-31", "07/3", "07/031", "2031-13", "July 2031")) assertNull(CardExpiry.normalize(bad), bad)
        assertEquals("07/31", CardExpiry.onCard("2031-07"))
        assertEquals("x", CardExpiry.onCard("x"))
        // 表示値を入力に戻しても保存値は同じ
        assertEquals("2031-07", CardExpiry.normalize(CardExpiry.onCard("2031-07")))
    }

    @Test
    fun schemaRoundTripAndDeterministicOrder() {
        val full = CreditCardItem("メインのカード", visa, "2031-07", "TARO YAMADA", "123", "年会費あり")
        val json = ItemSchema.encode(full).decodeToString()
        assertEquals(
            """{"type":"credit_card","name":"メインのカード","number":"$visa","expiry":"2031-07","holder":"TARO YAMADA","code":"123","notes":"年会費あり"}""",
            json,
        )
        assertEquals(full, ItemSchema.decode(json.encodeToByteArray(), 1))
        val bare = CreditCardItem("c", amex)
        assertEquals("""{"type":"credit_card","name":"c","number":"$amex"}""", ItemSchema.encode(bare).decodeToString())
        assertEquals(bare, ItemSchema.decode(ItemSchema.encode(bare), 1))
        assertEquals("CreditCardItem(<redacted>)", full.toString())
    }

    @Test
    fun validationRejectsBadValues() {
        fun errs(c: CreditCardItem) = ItemSchema.validate(c)
        assertTrue(errs(CreditCardItem("c", visa, "2031-12", null, "1234")).isEmpty())
        assertTrue(errs(CreditCardItem("c", "4111111111111112")).isEmpty()) // Luhn に合わなくても保存は拒まない
        assertEquals(listOf("number が数字 8〜19 桁でない"), errs(CreditCardItem("c", "4111 1111 1111 1111")))
        assertEquals(listOf("number が数字 8〜19 桁でない"), errs(CreditCardItem("c", "")))
        for (bad in listOf("2031-13", "2031-00", "31-07", "2031/07", "2031-7", "")) {
            assertEquals(listOf("expiry が年月(YYYY-MM)でない"), errs(CreditCardItem("c", visa, bad)), bad)
        }
        for (bad in listOf("12", "12345", "12a", "")) {
            assertEquals(listOf("code が数字 3〜4 桁でない"), errs(CreditCardItem("c", visa, code = bad)), bad)
        }
        assertEquals(listOf("name が空"), errs(CreditCardItem(" ", visa)))
        assertEquals(1, errs(CreditCardItem("c", visa, holder = "x".repeat(ItemSchema.MAX_FIELD + 1))).size)
    }

    @Test
    fun decodeRejectsWrongShapes() {
        fun dec(json: String) = ItemSchema.decodeResult(json.encodeToByteArray(), 1)
        val bad = ItemOpenResult.Failed(OpenFailure.INVALID_CONTENT)
        assertEquals(bad, dec("""{"type":"credit_card","name":"c"}"""))
        assertEquals(bad, dec("""{"type":"credit_card","name":"c","number":4111111111111111}"""))
        assertEquals(bad, dec("""{"type":"credit_card","name":"c","number":"4111 1111 1111 1111"}"""))
        assertEquals(bad, dec("""{"type":"credit_card","name":"c","number":"$visa","expiry":203107}"""))
        assertEquals(bad, dec("""{"type":"credit_card","name":"c","number":"$visa","code":"12"}"""))
        assertIs<ItemOpenResult.Opened>(dec("""{"type":"credit_card","name":"c","number":"$visa","expiry":null,"future":1}"""))
    }

    @Test
    fun displayMasksAllButLastFourAndKeepsItem() {
        val item = CreditCardItem("c", visa, "2031-07", "TARO", "123", "memo")
        val before = item.copy()
        val hidden = ItemDisplay.fields(item, revealSecrets = false).associate { it.label to it }
        assertEquals("•••• 1111", hidden.getValue("number").text)
        assertTrue(hidden.getValue("number").isSecret)
        assertEquals(ItemDisplay.MASK, hidden.getValue("code").text)
        assertEquals(ItemDisplay.MASK, hidden.getValue("notes").text)
        assertEquals("07/31", hidden.getValue("expiry").text)
        assertEquals("TARO", hidden.getValue("holder").text)
        assertFalse(hidden.values.any { it.text.contains(visa) || it.text.contains("123") && it.label == "code" })
        val shown = ItemDisplay.fields(item, revealSecrets = true).associate { it.label to it.text }
        assertEquals("4111 1111 1111 1111", shown["number"])
        assertEquals("123", shown["code"])
        assertEquals(before, item)
        assertEquals(listOf("name", "number"), ItemDisplay.fields(CreditCardItem("c", visa), false).map { it.label })
    }

    @Test
    fun sealedCardDoesNotContainTheNumber() {
        // サーバーと端末の DB に置くのはこの暗号文だけ(NFR-002)。番号・名義・コードの平文が入っていない
        val item = CreditCardItem("c", visa, "2031-07", "TARO YAMADA", "987")
        val vk = VaultKey(ByteArray(32) { it.toByte() })
        val kh = KeyHierarchy(CounterRandom())
        val sealed = kh.sealItem(vk, VAULT_A, ITEM_1, 1, item)
        val raw = sealed.blob.decodeToString()
        for (secret in listOf(visa, "TARO YAMADA", "credit_card", "2031-07")) assertFalse(raw.contains(secret), secret)
        assertEquals(ItemOpenResult.Opened(item), kh.openItem(vk, VAULT_A, ITEM_1, 1, sealed.schemaVer, sealed.blob))
    }
}
