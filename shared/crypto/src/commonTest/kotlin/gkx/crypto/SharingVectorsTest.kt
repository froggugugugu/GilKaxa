package gkx.crypto

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 共有の保管庫(ADR-020)の暗号のベクタ: `vault_key_wrap_v2.json`(送り主つきの包み)、`member_roster.json` の `sign`
 * (名簿の署名対象と署名)、`key_rotation.json` の `open`(世代の違う鍵で開けないこと)。
 * 判定だけのモード(`acceptance` / `wrap_sender` / `device_generation` / `history`)は `shared/domain` のテストが読む。
 */
@OptIn(ExperimentalEncodingApi::class)
class SharingVectorsTest {
    @Test
    fun vaultKeyWrapV2_wrapAndOpenFails() {
        var wraps = 0
        val reasons = HashMap<String, Int>()
        for (v in vectors(VectorFiles.vaultKeyWrapV2)) {
            val i = v["input"]
            val e = v["expected"]
            val id = v["id"].str
            when (v["mode"].str) {
                "wrap" -> {
                    val sender = SealedBox.keyPairFromSeed(i["sender_seed_hex"].bytes)
                    val recipient = SealedBox.keyPairFromSeed(i["recipient_seed_hex"].bytes)
                    assertEquals(e["sender_pk_hex"].str, sender.publicKey.hex(), "$id: 送り主の公開鍵")
                    assertEquals(e["recipient_pk_hex"].str, recipient.publicKey.hex(), "$id: 宛先の公開鍵")
                    val vk = i["vault_key_hex"].bytes
                    val vault = i["vault_id"].str
                    val gen = i["key_generation"].long
                    val wrapped = VaultKeyWrapV2.wrap(vk, vault, gen, recipient.publicKey, sender.secretKey, FixedRandom(i["nonce_hex"].bytes))
                    assertEquals(e["wrapped_vk_hex"].str, wrapped.hex(), "$id: 包み")
                    assertEquals(e["wrapped_vk_b64"].str, Base64.encode(wrapped), "$id: Base64")
                    assertEquals(e["wrapped_length"].long.toInt(), wrapped.size)
                    assertEquals(VaultKeyWrapV2.SIZE, wrapped.size)
                    // 箱の中身(平文)が契約どおり
                    assertEquals(e["plaintext_hex"].str, AuthBox.open(wrapped, sender.publicKey, recipient.secretKey)?.hex(), "$id: 平文")
                    val opened = VaultKeyWrapV2.open(wrapped, vault, gen, sender.publicKey, recipient.secretKey)
                    assertIs<VaultKeyWrapOpen.Opened>(opened, id)
                    assertContentEquals(vk, opened.vaultKey, "$id: 開く")
                    // 世代を 1 つずらすと文脈が合わない
                    assertEquals(VaultKeyWrapOpen.ContextMismatch, VaultKeyWrapV2.open(wrapped, vault, gen + 1, sender.publicKey, recipient.secretKey), id)
                    wraps++
                }
                "open_fails" -> {
                    val recipient = SealedBox.keyPairFromSeed(i["recipient_seed_hex"].bytes)
                    val got = VaultKeyWrapV2.open(
                        i["wrapped_vk_hex"].bytes, i["vault_id"].str, i["key_generation"].long, i["sender_pk_hex"].bytes, recipient.secretKey,
                    )
                    assertEquals(false, e["opens"].bool)
                    val reason = e["reason"].str
                    when (reason) {
                        "box_open_failed" -> assertEquals(VaultKeyWrapOpen.BoxOpenFailed, got, id)
                        "context_mismatch" -> assertEquals(VaultKeyWrapOpen.ContextMismatch, got, id)
                        else -> error("未知の reason $reason")
                    }
                    reasons[reason] = (reasons[reason] ?: 0) + 1
                }
                else -> error("未知の mode")
            }
        }
        assertEquals(4, wraps)
        assertEquals(mapOf("context_mismatch" to 3, "box_open_failed" to 7), reasons)
    }

    @Test
    fun vaultKeyWrapV2_rejectsBadInputsWithoutThrowingOnServerValues() {
        val a = SealedBox.keyPairFromSeed(ByteArray(32) { 1 })
        val b = SealedBox.keyPairFromSeed(ByteArray(32) { 2 })
        val vault = "93f86ce8-40b8-4fe5-b532-40d16cea6b13"
        val w = VaultKeyWrapV2.wrap(ByteArray(32) { 9 }, vault, 1, b.publicKey, a.secretKey)
        assertNotEquals(w.hex(), VaultKeyWrapV2.wrap(ByteArray(32) { 9 }, vault, 1, b.publicKey, a.secretKey).hex(), "ノンスは毎回新しい")
        assertEquals(VaultKeyWrapOpen.ContextMismatch, VaultKeyWrapV2.open(w, "NOT-A-UUID", 1, a.publicKey, b.secretKey))
        assertEquals(VaultKeyWrapOpen.ContextMismatch, VaultKeyWrapV2.open(w, vault, 0, a.publicKey, b.secretKey))
        assertEquals(VaultKeyWrapOpen.BoxOpenFailed, VaultKeyWrapV2.open(ByteArray(0), vault, 1, a.publicKey, b.secretKey))
        assertFailsWith<IllegalArgumentException> { VaultKeyWrapV2.wrap(ByteArray(31), vault, 1, b.publicKey, a.secretKey) }
        assertFailsWith<IllegalArgumentException> { VaultKeyWrapV2.wrap(ByteArray(32), vault, 0, b.publicKey, a.secretKey) }
        assertFailsWith<IllegalArgumentException> { VaultKeyWrapV2.wrap(ByteArray(32), "x", 1, b.publicKey, a.secretKey) }
        assertNull(AuthBox.open(ByteArray(39), a.publicKey, b.secretKey))
    }

    private fun entries(members: List<J>) = members.map {
        RosterEntry(it["member_id"].str, Base64.decode(it["personal_pk_b64"].str), it["display_name"].str, it["status"].str)
    }

    @Test
    fun memberRoster_signAndVerify() {
        var pos = 0
        var neg = 0
        for (v in vectors(VectorFiles.memberRoster)) {
            if (v["mode"].str != "sign") continue
            val i = v["input"]
            val e = v["expected"]
            val id = v["id"].str
            val msg = SignedMessages.memberRoster(i["server_id"].str, i["version"].long, entries(i["members"].list))
            assertEquals(e["message_utf8"].str, msg.decodeToString(), "$id: 署名対象")
            assertEquals(e["message_hex"].str, msg.hex(), "$id: 署名対象 hex")
            val kp = Signer.keyPairFromSeed(i["admin_sign_seed_hex"].bytes)
            assertEquals(e["admin_sign_pk_hex"].str, kp.publicKey.hex(), "$id: 管理者署名公開鍵")
            val expectedSig = e["signature_hex"].bytes
            assertEquals(e["signature_b64"].str, Base64.encode(expectedSig), "$id: Base64")
            val verifies = e["signature_verifies"].bool
            assertEquals(verifies, Signer.verify(expectedSig, msg, kp.publicKey), "$id: 検証")
            val mine = Signer.sign(msg, kp.secretKey)
            if (verifies) {
                assertEquals(e["signature_hex"].str, mine.hex(), "$id: 署名の一致")
                pos++
            } else {
                assertNotEquals(e["signature_hex"].str, mine.hex(), "$id: 負例")
                neg++
            }
        }
        assertEquals(5, pos)
        assertEquals(12, neg)
    }

    @Test
    fun memberRoster_rejectsMalformedInput() {
        val sid = "7f6da245c43917730cc02eed45b218b2"
        val pk = ByteArray(32) { 3 }
        val m = "7cc2db1d-c88d-47cf-9e3f-4e73dc9a0572"
        fun roster(vararg e: RosterEntry, server: String = sid, version: Long = 1) = SignedMessages.memberRoster(server, version, e.toList())
        assertTrue(roster(RosterEntry(m, pk, "a", "active")).isNotEmpty())
        assertFailsWith<IllegalArgumentException> { roster() }
        assertFailsWith<IllegalArgumentException> { roster(RosterEntry(m, pk, "a", "active"), RosterEntry(m, pk, "b", "active")) }
        assertFailsWith<IllegalArgumentException> { roster(RosterEntry(m.uppercase(), pk, "a", "active")) }
        assertFailsWith<IllegalArgumentException> { roster(RosterEntry(m, ByteArray(31), "a", "active")) }
        assertFailsWith<IllegalArgumentException> { roster(RosterEntry(m, pk, "a", "pending")) }
        assertFailsWith<IllegalArgumentException> { roster(RosterEntry(m, pk, "a", "active\nx")) }
        assertFailsWith<IllegalArgumentException> { roster(RosterEntry(m, pk, "a", "active"), server = "$sid\n") }
        assertFailsWith<IllegalArgumentException> { roster(RosterEntry(m, pk, "a", "active"), version = 0) }
    }

    @Test
    fun keyRotation_openWithGenerationKeys() {
        var opens = 0
        var fails = 0
        for (v in vectors(VectorFiles.keyRotation)) {
            if (v["mode"].str != "open") continue
            val i = v["input"]
            val e = v["expected"]
            val id = v["id"].str
            val key = i["vault_keys_hex"][i["open_key_generation"].long.toString()].bytes
            val ad = Aad.item(i["vault_id"].str, i["item_id"].str, i["version"].long, i["schema_ver"].long.toInt())
            val padded = Aead.open(key, i["blob_hex"].bytes, ad)
            if (e["opens"].bool) {
                assertEquals(e["padded_plaintext_hex"].str, padded?.hex(), id)
                opens++
            } else {
                assertNull(padded, id)
                fails++
            }
        }
        assertEquals(2, opens)
        assertEquals(3, fails)
    }
}
