package gkx.domain

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ItemSchemaTest {
    private fun enc(c: ItemContent) = ItemSchema.encode(c).decodeToString()
    private fun dec(json: String, ver: Int = 1) = ItemSchema.decodeResult(json.encodeToByteArray(), ver)

    @Test
    fun encodeIsDeterministicAndMatchesVectorShape() {
        // item_aead.json の item-v1 と同じ平文
        assertEquals(
            """{"type":"login","name":"Example","username":"alice","password":"p@ss"}""",
            enc(LoginItem("Example", "alice", "p@ss")),
        )
        assertEquals(
            """{"type":"login","name":"n","username":"u","password":"p","url":"https://e.com","notes":"a\nb"}""",
            enc(LoginItem("n", "u", "p", "https://e.com", "a\nb")),
        )
        assertEquals("""{"type":"secure_note","name":"メモ","body":"本文\"x\""}""", enc(SecureNoteItem("メモ", "本文\"x\"")))
    }

    @Test
    fun vectorPlaintextsParse() {
        for (v in vectors(VectorFiles.itemAead).filter { it["mode"].str == "encrypt" }) {
            val text = v["input"]["plaintext_utf8"].str
            val r = ItemSchema.decodeResult(text.encodeToByteArray(), 1)
            if (text.startsWith("{")) assertTrue(r is ItemOpenResult.Opened, v["id"].str) // 平文が JSON でないベクタ(item-exact-block)は暗号層の検証用
            else assertEquals(ItemOpenResult.Failed(OpenFailure.INVALID_CONTENT), r)
        }
    }

    @Test
    fun roundTrip() {
        val items = listOf(
            LoginItem("a", "", "", null, null),
            LoginItem("日本語", "花子", "pa\u0000ss\u001f", "https://例.jp/?a=1&b=\"2\"", "メモ\r\n\t行"),
            SecureNoteItem("n", ""),
            SecureNoteItem("emoji", "😀 \\ / \" '"),
        )
        for (c in items) assertEquals(ItemOpenResult.Opened(c), dec(enc(c)), "$c")
    }

    @Test
    fun validationRejectsBadItems() {
        assertTrue(ItemSchema.validate(LoginItem("", "u", "p")).isNotEmpty())
        assertTrue(ItemSchema.validate(LoginItem("   ", "u", "p")).isNotEmpty())
        assertTrue(ItemSchema.validate(LoginItem("x".repeat(ItemSchema.MAX_NAME + 1), "u", "p")).isNotEmpty())
        assertTrue(ItemSchema.validate(LoginItem("n", "u", "p".repeat(ItemSchema.MAX_FIELD + 1))).isNotEmpty())
        assertTrue(ItemSchema.validate(SecureNoteItem("n", "b".repeat(ItemSchema.MAX_TEXT + 1))).isNotEmpty())
        assertTrue(ItemSchema.validate(LoginItem("n", "u", "p")).isEmpty())
        kotlin.test.assertFailsWith<IllegalArgumentException> { ItemSchema.encode(LoginItem("", "u", "p")) }
    }

    @Test
    fun decodeRejectsInvalid() {
        val invalid = OpenFailure.INVALID_CONTENT
        val cases = listOf(
            "", "null", "[]", "42", "{", """{"type":"login"}""",
            """{"type":"login","name":"n","username":"u"}""", // password 無し
            """{"type":"login","name":"n","username":1,"password":"p"}""",
            """{"type":"login","name":"n","username":"u","password":"p","url":5}""",
            """{"type":"login","name":"n","username":"u","password":"p","notes":[]}""",
            """{"type":"card","name":"n"}""",
            """{"name":"n","body":"b"}""",
            """{"type":"secure_note","name":"n"}""",
            """{"type":"secure_note","name":"","body":"b"}""",
            """{"type":"secure_note","name":"n","body":"b"} x""",
            """{"type":"secure_note","name":"n","name":"m","body":"b"}""", // 重複キー
            """{"type":"secure_note","name":"n","body":"\q"}""",
            "{\"type\":\"secure_note\",\"name\":\"n\",\"body\":\"a\nb\"}", // 文字列内の生の改行
        )
        for (c in cases) assertEquals(ItemOpenResult.Failed(invalid), dec(c), c)
        assertEquals(ItemOpenResult.Failed(invalid), ItemSchema.decodeResult(byteArrayOf(0x7b, 0xc3.toByte(), 0x28, 0x7d), 1), "不正な UTF-8")
        assertNull(ItemSchema.decode("{}".encodeToByteArray(), 1))
    }

    @Test
    fun decodeToleratesUnknownKeysAndNullOptionals() {
        val r = dec("""{"type":"login","name":"n","username":"u","password":"p","url":null,"future":{"a":[1,2.5e3,true,null]}}""")
        assertEquals(ItemOpenResult.Opened(LoginItem("n", "u", "p")), r)
    }

    @Test
    fun unsupportedSchemaVersion() {
        val json = enc(SecureNoteItem("n", "b"))
        assertEquals(ItemOpenResult.Failed(OpenFailure.UNSUPPORTED_SCHEMA), dec(json, 2))
        assertEquals(ItemOpenResult.Failed(OpenFailure.UNSUPPORTED_SCHEMA), dec(json, 0))
        assertTrue(ItemSchema.isSupported(ItemSchema.CURRENT))
        assertFalse(ItemSchema.isSupported(ItemSchema.CURRENT + 1))
    }

    @Test
    fun jsonDepthLimit() {
        val deep = "{\"type\":\"secure_note\",\"name\":\"n\",\"body\":\"b\",\"x\":" + "[".repeat(100) + "]".repeat(100) + "}"
        assertEquals(ItemOpenResult.Failed(OpenFailure.INVALID_CONTENT), dec(deep))
    }

    // ---- 保存値と表示値の分離 ----

    @Test
    fun maskingDoesNotChangeStoredValue() {
        val stored = LoginItem("Bank", "alice", "s3cret-パス", "https://bank.example", "PIN 1234")
        val snapshot = stored.copy()
        val bytesBefore = ItemSchema.encode(stored)

        val masked = ItemDisplay.fields(stored, revealSecrets = false)
        assertEquals(ItemDisplay.MASK, masked.first { it.label == "password" }.text)
        assertEquals(ItemDisplay.MASK, masked.first { it.label == "notes" }.text)
        assertTrue(masked.filter { it.isSecret }.all { it.text == ItemDisplay.MASK })
        assertTrue(masked.none { "s3cret" in it.text || "1234" in it.text })
        assertEquals("alice", masked.first { it.label == "username" }.text)

        // 保存値は不変で、再エンコードも同じバイト列
        assertEquals(snapshot, stored)
        assertContentEquals(bytesBefore, ItemSchema.encode(stored))

        val revealed = ItemDisplay.fields(stored, revealSecrets = true)
        assertEquals("s3cret-パス", revealed.first { it.label == "password" }.text)
        assertEquals(snapshot, stored)
    }

    @Test
    fun maskHidesLength() {
        val a = ItemDisplay.fields(LoginItem("n", "u", "a"), false).first { it.label == "password" }.text
        val b = ItemDisplay.fields(LoginItem("n", "u", "a".repeat(100)), false).first { it.label == "password" }.text
        assertEquals(a, b)
        assertEquals(ItemDisplay.MASK, ItemDisplay.fields(SecureNoteItem("n", "秘密"), false).first { it.label == "body" }.text)
    }

    @Test
    fun toStringDoesNotLeakSecrets() {
        assertFalse("hunter2" in LoginItem("n", "u", "hunter2", notes = "hunter2").toString())
        assertFalse("hunter2" in SecureNoteItem("n", "hunter2").toString())
        assertFalse("hunter2" in ItemOpenResult.Opened(LoginItem("n", "u", "hunter2")).toString())
    }
}
