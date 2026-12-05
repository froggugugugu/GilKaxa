package gkx.domain

import gkx.crypto.SealedBox
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KeyHierarchyTest {
    private val kh = KeyHierarchy(CounterRandom())

    private fun personal(seedByte: Int): PersonalKeys {
        val kp = SealedBox.keyPairFromSeed(ByteArray(32) { (seedByte + it).toByte() })
        return PersonalKeys(kp.publicKey, kp.secretKey)
    }

    // ---- ベクタ: item_aead(6 件の encrypt は 5 件 + open_fails 6 件) ----

    @Test
    fun itemAeadVectors_encryptAndOpenAndNegative() {
        var enc = 0
        var neg = 0
        for (v in vectors(VectorFiles.itemAead)) {
            val i = v["input"]
            val id = v["id"].str
            val vk = VaultKey(i["vault_key_hex"].bytes)
            when (v["mode"].str) {
                "encrypt" -> {
                    val plain = i["plaintext_utf8"].str.encodeToByteArray()
                    val k = KeyHierarchy(FixedRandom(i["nonce_hex"].bytes))
                    val sealed = k.sealItemBytes(vk, i["vault_id"].str, i["item_id"].str, i["version"].long, i["schema_ver"].long.toInt(), plain)
                    assertEquals(v["expected"]["blob_hex"].str, sealed.blob.hex(), "$id: blob")
                    assertEquals(i["schema_ver"].long.toInt(), sealed.schemaVer, "$id: schemaVer")
                    val opened = kh.openItemBytes(vk, i["vault_id"].str, i["item_id"].str, i["version"].long, i["schema_ver"].long.toInt(), sealed.blob)
                    assertContentEquals(plain, opened, "$id: 開く")
                    enc++
                }
                "open_fails" -> {
                    val opened = kh.openItemBytes(vk, i["vault_id"].str, i["item_id"].str, i["version"].long, i["schema_ver"].long.toInt(), i["blob_hex"].bytes)
                    assertNull(opened, "$id: 開けないこと")
                    val typed = kh.openItem(vk, i["vault_id"].str, i["item_id"].str, i["version"].long, i["schema_ver"].long.toInt(), i["blob_hex"].bytes)
                    assertEquals(ItemOpenResult.Failed(OpenFailure.AUTHENTICATION_FAILED), typed, "$id: 型付き")
                    neg++
                }
            }
        }
        assertEquals(5, enc)
        assertEquals(6, neg)
    }

    // ---- AD を変えた暗号文は復号失敗(入れ替え検出) ----

    @Test
    fun swappedAdFailsToOpen() {
        val vk = kh.newVaultKey()
        val content = LoginItem("Example", "alice", "p@ss")
        val sealed = kh.sealItem(vk, VAULT_A, ITEM_1, 2, content)
        assertEquals(ItemOpenResult.Opened(content), kh.openItem(vk, VAULT_A, ITEM_1, 2, ItemSchema.CURRENT, sealed.blob))
        val failed = ItemOpenResult.Failed(OpenFailure.AUTHENTICATION_FAILED)
        assertEquals(failed, kh.openItem(vk, VAULT_B, ITEM_1, 2, ItemSchema.CURRENT, sealed.blob), "保管庫 ID")
        assertEquals(failed, kh.openItem(vk, VAULT_A, ITEM_2, 2, ItemSchema.CURRENT, sealed.blob), "アイテム ID")
        assertEquals(failed, kh.openItem(vk, VAULT_A, ITEM_1, 1, ItemSchema.CURRENT, sealed.blob), "版(古い版として渡す)")
        assertEquals(failed, kh.openItem(vk, VAULT_A, ITEM_1, 3, ItemSchema.CURRENT, sealed.blob), "版(新しい版として渡す)")
        // schema_ver を変えても AD が変わるので認証失敗(版 2 の暗号文を schema_ver=2 として開く)
        assertEquals(failed, kh.openItem(vk, VAULT_A, ITEM_1, 2, 2, sealed.blob), "schema_ver")
        val other = kh.newVaultKey()
        assertEquals(failed, kh.openItem(other, VAULT_A, ITEM_1, 2, ItemSchema.CURRENT, sealed.blob), "別の鍵")
    }

    @Test
    fun unsupportedSchemaAfterSuccessfulDecryptIsReported() {
        val vk = kh.newVaultKey()
        // schema_ver=7 で作った暗号文(将来の版)は、正しい AD で開けても本文は読めない
        val sealed = kh.sealItemBytes(vk, VAULT_A, ITEM_1, 1, 7, """{"type":"login"}""".encodeToByteArray())
        assertEquals(ItemOpenResult.Failed(OpenFailure.UNSUPPORTED_SCHEMA), kh.openItem(vk, VAULT_A, ITEM_1, 1, 7, sealed.blob))
    }

    @Test
    fun invalidContentIsRejectedAfterDecrypt() {
        val vk = kh.newVaultKey()
        val sealed = kh.sealItemBytes(vk, VAULT_A, ITEM_1, 1, 1, """{"type":"login","name":"x"}""".encodeToByteArray())
        assertEquals(ItemOpenResult.Failed(OpenFailure.INVALID_CONTENT), kh.openItem(vk, VAULT_A, ITEM_1, 1, 1, sealed.blob))
    }

    @Test
    fun sealItemSameInputSameNonceIsDeterministic() {
        val vk = VaultKey(ByteArray(32) { it.toByte() })
        val c = SecureNoteItem("memo", "本文")
        val a = KeyHierarchy(FixedRandom(ByteArray(24) { 1 })).sealItem(vk, VAULT_A, ITEM_1, 1, c)
        val b = KeyHierarchy(FixedRandom(ByteArray(24) { 1 })).sealItem(vk, VAULT_A, ITEM_1, 1, c)
        assertContentEquals(a.blob, b.blob)
        // 版ごとに新しいノンス(通常の乱数なら同じ入力でも暗号文は変わる)
        val x = kh.sealItem(vk, VAULT_A, ITEM_1, 1, c)
        val y = kh.sealItem(vk, VAULT_A, ITEM_1, 1, c)
        assertTrue(!x.blob.contentEquals(y.blob))
    }

    // ---- FR-004: 別メンバーの保管庫の鍵を自分の秘密鍵で開けない ----

    @Test
    fun otherMembersVaultKeyCannotBeOpened() {
        val alice = personal(1)
        val bob = personal(100)
        val vk = kh.newVaultKey()
        val forAlice = kh.wrapVaultKey(vk, alice.publicKey)
        val forBob = kh.wrapVaultKey(vk, bob.publicKey)

        val opened = assertNotNull(kh.openVaultKey(forAlice, alice))
        assertContentEquals(vk.bytes, opened.bytes)
        assertNull(kh.openVaultKey(forAlice, bob), "bob は alice 宛てを開けない")
        assertNull(kh.openVaultKey(forBob, alice), "alice は bob 宛てを開けない")
        assertNotNull(kh.openVaultKey(forBob, bob))
        // 公開鍵だけ他人のものにしても開けない
        assertNull(kh.openVaultKey(forAlice, PersonalKeys(alice.publicKey, bob.secretKey)))
    }

    @Test
    fun tamperedVaultKeyWrapIsRejected() {
        val alice = personal(1)
        val wrap = kh.wrapVaultKey(kh.newVaultKey(), alice.publicKey)
        wrap[wrap.size - 1] = (wrap[wrap.size - 1].toInt() xor 1).toByte()
        assertNull(kh.openVaultKey(wrap, alice))
    }

    @Test
    fun sealVectorsOpenWithRecipientKey() {
        var ok = 0
        var ng = 0
        for (v in vectors(VectorFiles.seal)) {
            val i = v["input"]
            val e = v["expected"]
            val src = if (v["mode"].str == "seal_open") e else i
            val keys = PersonalKeys(hex(src["recipient_pk_hex"].str), hex(src["recipient_sk_hex"].str))
            if (v["mode"].str == "seal_open") {
                val sealed = hex(e["sealed_hex"].str)
                val msg = hex(i["message_hex"].str)
                val opened = kh.openVaultKey(sealed, keys)
                if (msg.size == 32) {
                    assertContentEquals(msg, assertNotNull(opened, v["id"].str).bytes)
                } else {
                    assertNull(opened, "${v["id"].str}: VK は 32 バイトでなければ受け付けない")
                }
                ok++
            } else {
                assertNull(kh.openVaultKey(hex(i["sealed_hex"].str), keys), v["id"].str)
                ng++
            }
        }
        assertEquals(2, ok)
        assertEquals(3, ng)
    }

    // ---- 個人鍵(E_wrap) ----

    @Test
    fun personalKeysRoundTripAndWrongKeyFails() {
        val wrapKey = ByteArray(32) { it.toByte() }
        val (keys, eWrap) = kh.createPersonalKeys(wrapKey, VAULT_A)
        assertEquals(72, eWrap.size)
        val back = assertNotNull(kh.unlockPersonalKeys(wrapKey, VAULT_A, eWrap))
        assertContentEquals(keys.secretKey, back.secretKey)
        assertContentEquals(keys.publicKey, back.publicKey)
        assertNull(kh.unlockPersonalKeys(ByteArray(32) { 9 }, VAULT_A, eWrap), "wrapKey 違い")
        assertNull(kh.unlockPersonalKeys(wrapKey, VAULT_B, eWrap), "accountId 違い")
    }

    @Test
    fun eWrapVectorsUnlock() {
        var ok = 0
        var ng = 0
        for (v in vectors(VectorFiles.eWrap)) {
            val i = v["input"]
            val e = v["expected"]
            when (v["mode"].str) {
                "derive_and_wrap" -> {
                    val keys = assertNotNull(kh.unlockPersonalKeys(hex(e["wrap_key_hex"].str), i["account_id"].str, hex(e["e_wrap_hex"].str)))
                    assertEquals(e["personal_sk_hex"].str, keys.secretKey.hex(), v["id"].str)
                    assertEquals(e["personal_pk_hex"].str, keys.publicKey.hex(), v["id"].str)
                    ok++
                }
                "open_fails" -> {
                    assertNull(kh.unlockPersonalKeys(hex(i["wrap_key_hex"].str), i["account_id"].str, hex(i["e_wrap_hex"].str)), v["id"].str)
                    ng++
                }
            }
        }
        assertEquals(3, ok)
        assertEquals(3, ng)
    }

    @Test
    fun hierarchyEndToEnd() {
        // AK 由来の wrapKey → 個人鍵 → VK → アイテム
        val wrapKey = ByteArray(32) { (it * 3).toByte() }
        val (alice, eWrap) = kh.createPersonalKeys(wrapKey, VAULT_A)
        val vk = kh.newVaultKey()
        val wrap = kh.wrapVaultKey(vk, alice.publicKey)
        val sealed = kh.sealItem(vk, VAULT_A, ITEM_1, 1, LoginItem("n", "u", "p"))

        val keys2 = assertNotNull(kh.unlockPersonalKeys(wrapKey, VAULT_A, eWrap))
        val vk2 = assertNotNull(kh.openVaultKey(wrap, keys2))
        val r = kh.openItem(vk2, VAULT_A, ITEM_1, 1, sealed.schemaVer, sealed.blob)
        assertIs<ItemOpenResult.Opened>(r)
        assertEquals(LoginItem("n", "u", "p"), r.content)
    }
}
