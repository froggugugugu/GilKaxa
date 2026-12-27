package gkx.domain

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PasskeyItemTest {
    // テスト用に openssl で作った使い捨ての P-256 の鍵(PKCS#8 の DER)。どのサイトにも登録していない
    private val pkcs8 = hex(
        "308187020100301306072a8648ce3d020106082a8648ce3d030107046d306b0201010420e2f6b5d655905b4691c99db715216938102b39928a4bcc6fde6eba8955ba6007" +
            "a144034200046e035e99d8bd433744f2239c518e9dcd69734b27e7b0b45964dfc5dea8a17db832357971b542932aa00928d83d776f42e7ca685dc768b9eebc30a4745ee36110",
    )

    private fun passkey(
        key: ByteArray = pkcs8, rp: String = "example.com", handle: ByteArray = byteArrayOf(1, 2, 3), id: ByteArray = ByteArray(32) { it.toByte() },
        createdAt: Long? = 1_795_000_000,
    ) = PasskeyItem("Example", rp, "alice@example.com", "Alice", handle, id, key, createdAt)

    @Test
    fun pkcs8ShapeCheck() {
        assertTrue(Pkcs8P256.looksValid(pkcs8))
        assertEquals(138, pkcs8.size)
        // 生の値(32 バイト)・iOS の並び(97 バイト。先頭 04)・別の曲線(P-384 の識別子)・切れた DER・長さの不一致は通さない
        assertFalse(Pkcs8P256.looksValid(ByteArray(32) { 7 }))
        assertFalse(Pkcs8P256.looksValid(ByteArray(97) { if (it == 0) 4 else 9 }))
        assertFalse(Pkcs8P256.looksValid(hex("3081b6020100301006072a8648ce3d020106052b8104002204819e30819b0201010430") + ByteArray(148)))
        assertFalse(Pkcs8P256.looksValid(pkcs8.copyOf(pkcs8.size - 1)))
        assertFalse(Pkcs8P256.looksValid(pkcs8 + byteArrayOf(0)))
        assertFalse(Pkcs8P256.looksValid(pkcs8.copyOf().also { it[5] = 1 })) // 版が 0 でない
        assertFalse(Pkcs8P256.looksValid(pkcs8.copyOf().also { it[25] = 8 })) // 曲線の識別子が違う
        assertFalse(Pkcs8P256.looksValid(ByteArray(0)))
        // 公開鍵の入っていない形(67 バイト。JCA の既定の出力など)は通さない
        val withoutPublicKey = hex("3041020100301306072a8648ce3d020106082a8648ce3d030107042730250201010420") + pkcs8.copyOfRange(36, 68)
        assertEquals(67, withoutPublicKey.size)
        assertFalse(Pkcs8P256.looksValid(withoutPublicKey))
        assertFalse(Pkcs8P256.looksValid(ByteArray(600) { 0x30 }))
    }

    @Test
    fun schemaRoundTripIsDeterministic() {
        val item = passkey()
        val json = ItemSchema.encode(item).decodeToString()
        assertTrue(json.startsWith("""{"type":"passkey","name":"Example","rp_id":"example.com","username":"alice@example.com","display_name":"Alice","user_handle":"AQID","credential_id":""""), json)
        assertTrue(json.endsWith(""","created_at":1795000000}"""), json)
        assertEquals(json, ItemSchema.encode(item).decodeToString())
        val back = assertIs<ItemOpenResult.Opened>(ItemSchema.decodeResult(json.encodeToByteArray(), 1)).content
        assertEquals(item, back)
        assertContentEquals(pkcs8, (back as PasskeyItem).privateKey)
        // 任意の項目なし
        val bare = PasskeyItem("n", "example.com", "", null, byteArrayOf(1), byteArrayOf(2), pkcs8, null)
        assertEquals(bare, ItemSchema.decode(ItemSchema.encode(bare), 1))
        assertFalse(ItemSchema.encode(bare).decodeToString().contains("created_at"))
    }

    @Test
    fun arraysAreCopiedSoCallersCanWipeTheirs() {
        val key = pkcs8.copyOf()
        val item = passkey(key = key)
        key.fill(0)
        assertContentEquals(pkcs8, item.privateKey)
    }

    @Test
    fun validationRejectsBadValues() {
        fun errs(p: PasskeyItem) = ItemSchema.validate(p)
        assertTrue(errs(passkey()).isEmpty())
        assertEquals(listOf("private_key が P-256 の鍵として読めない"), errs(passkey(key = ByteArray(32) { 1 })))
        assertEquals(listOf("rp_id が空"), errs(passkey(rp = " ")))
        assertEquals(1, errs(passkey(handle = ByteArray(0))).size)
        assertEquals(1, errs(passkey(handle = ByteArray(65))).size)
        assertEquals(1, errs(passkey(id = ByteArray(0))).size)
        assertEquals(1, errs(passkey(id = ByteArray(1024))).size)
        assertEquals(listOf("created_at が負"), errs(passkey(createdAt = -1)))
    }

    @Test
    fun decodeRejectsWrongShapes() {
        fun dec(json: String) = ItemSchema.decodeResult(json.encodeToByteArray(), 1)
        val bad = ItemOpenResult.Failed(OpenFailure.INVALID_CONTENT)
        val good = ItemSchema.encode(passkey()).decodeToString()
        assertIs<ItemOpenResult.Opened>(dec(good))
        assertEquals(bad, dec(good.replace("\"user_handle\":\"AQID\"", "\"user_handle\":\"AQID=\""))) // 正規形でない Base64
        assertEquals(bad, dec(good.replace("\"user_handle\":\"AQID\"", "\"user_handle\":\"!!\"")))
        assertEquals(bad, dec(good.replace("\"user_handle\":\"AQID\",", "")))
        assertEquals(bad, dec(good.replace("\"created_at\":1795000000", "\"created_at\":\"x\"")))
        assertEquals(bad, dec(good.replace("\"created_at\":1795000000", "\"created_at\":1.5")))
        assertEquals(bad, dec(good.replace("\"rp_id\":\"example.com\"", "\"rp_id\":1")))
        assertEquals(bad, dec("""{"type":"passkey","name":"n","rp_id":"e.com","username":"u","user_handle":"AQ==","credential_id":"Ag==","private_key":"AQID"}"""))
    }

    @Test
    fun displayAndToStringNeverShowTheKey() {
        val item = passkey()
        val keyText = ItemBytes.encode(pkcs8)
        for (reveal in listOf(false, true)) {
            val fields = ItemDisplay.fields(item, reveal)
            assertEquals(listOf("name", "site", "username"), fields.map { it.label })
            assertEquals("example.com", fields[1].text)
            assertFalse(fields.any { it.text.contains(keyText) || it.isSecret })
        }
        assertEquals("PasskeyItem(<redacted>)", item.toString())
    }

    @Test
    fun sealedPasskeyDoesNotContainTheKey() {
        val item = passkey()
        val vk = VaultKey(ByteArray(32) { it.toByte() })
        val kh = KeyHierarchy(CounterRandom())
        val sealed = kh.sealItem(vk, VAULT_A, ITEM_1, 1, item)
        val raw = sealed.blob.decodeToString()
        for (secret in listOf(ItemBytes.encode(pkcs8), "example.com", "alice@example.com")) assertFalse(raw.contains(secret), secret)
        assertEquals(ItemOpenResult.Opened(item), kh.openItem(vk, VAULT_A, ITEM_1, 1, sealed.schemaVer, sealed.blob))
        assertNull(ItemBytes.decode("AQID=="))
    }
}
