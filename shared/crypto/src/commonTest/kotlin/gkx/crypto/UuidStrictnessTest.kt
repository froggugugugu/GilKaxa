package gkx.crypto

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** MUST-7: ID は正規形(小文字 16 進・8-4-4-4-12)だけを受ける。AD が単射であること。 */
class UuidStrictnessTest {
    private val key = ByteArray(32) { 7 }
    private val vault = "d4ce0595-6bdf-46cc-9a09-ac0442dd6789"
    private val item = "8791b126-7738-4d3b-8cf3-ec38a64a9abc"
    private val account = "a0c45baf-fc95-4dd3-b220-73076c133f3a"
    private val plain = "hello".encodeToByteArray()

    private val badIds = mapOf(
        "大文字" to "8791B126-7738-4D3B-8CF3-EC38A64A9ABC",
        "末尾だけ大文字" to "8791b126-7738-4d3b-8cf3-ec38a64a9abC",
        "全角数字" to "8791b126-7738-4d3b-8cf3-ec38a64a9ab\uFF11",
        "全角英字" to "8791b126-7738-4d3b-8cf3-ec38a64a9ab\uFF43",
        "ハイフンずれ" to "8791b1267-738-4d3b-8cf3-ec38a64a9abc",
        "ハイフンなし + 空白埋め" to "8791b12677384d3b8cf3ec38a64a9abc    ",
        "ハイフン 5 個" to "8791b126-7738-4d3b-8cf3-ec38-64a9abc",
        "短い" to "8791b126-7738-4d3b-8cf3-ec38a64a9ab",
        "長い" to "8791b126-7738-4d3b-8cf3-ec38a64a9abcd",
        "16 進でない" to "8791b126-7738-4d3b-8cf3-ec38a64a9abg",
        "符号" to "+791b126-7738-4d3b-8cf3-ec38a64a9abc",
        "空" to "",
    )

    @Test
    fun decryptRejectsNonCanonicalItemIdWithoutThrowing() {
        val blob = ItemCipher.encrypt(key, vault, item, 1, 1, plain)
        assertContentEquals(plain, ItemCipher.decrypt(key, vault, item, 1, 1, blob))
        for ((label, bad) in badIds) {
            assertNull(ItemCipher.decrypt(key, vault, bad, 1, 1, blob), "item_id: $label")
            assertNull(ItemCipher.decrypt(key, bad, item, 1, 1, blob), "vault_id: $label")
        }
    }

    @Test
    fun encryptFailsExplicitlyOnNonCanonicalId() {
        for ((label, bad) in badIds) {
            assertFailsWith<IllegalArgumentException>("item_id: $label") { ItemCipher.encrypt(key, vault, bad, 1, 1, plain) }
            assertFailsWith<IllegalArgumentException>("vault_id: $label") { ItemCipher.encrypt(key, bad, item, 1, 1, plain) }
        }
    }

    @Test
    fun keyEnvelopeRejectsNonCanonicalAccountId() {
        val secret = ByteArray(32) { 2 }
        for ((label, bad) in badIds) {
            // 不正な ID で包めてしまった封筒(旧実装の想定)も、開く側は null を返す
            assertFailsWith<IllegalArgumentException>("wrap: $label") { KeyEnvelope.wrapPersonalKey(key, bad, secret) }
            assertFailsWith<IllegalArgumentException>("wrap admin: $label") { KeyEnvelope.wrapAdminSignSeed(key, bad, secret) }
            assertFailsWith<IllegalArgumentException>("recovery wrap: $label") { RecoveryEnvelope.wrap(key, bad, secret, null) }
        }
        val env = KeyEnvelope.wrapPersonalKey(key, account, secret)
        val adm = KeyEnvelope.wrapAdminSignSeed(key, account, secret)
        val rec = RecoveryEnvelope.wrap(key, account, secret, null)
        assertContentEquals(secret, KeyEnvelope.unwrapPersonalKey(key, account, env))
        for ((label, bad) in badIds) {
            assertNull(KeyEnvelope.unwrapPersonalKey(key, bad, env), "unwrap: $label")
            assertNull(KeyEnvelope.unwrapAdminSignSeed(key, bad, adm), "unwrap admin: $label")
            assertNull(RecoveryEnvelope.unwrap(key, bad, rec), "recovery unwrap: $label")
        }
    }

    @Test
    fun uuidParsingAcceptsOnlyCanonicalForm() {
        assertTrue(Uuid.isCanonical(item))
        assertEquals("8791b12677384d3b8cf3ec38a64a9abc", Uuid.toBytes(item).hex())
        assertEquals("00000000000000000000000000000000", Uuid.toBytesOrNull("00000000-0000-0000-0000-000000000000")!!.hex())
        assertEquals("ffffffffffffffffffffffffffffffff", Uuid.toBytesOrNull("ffffffff-ffff-ffff-ffff-ffffffffffff")!!.hex())
        for ((label, bad) in badIds) {
            assertFalse(Uuid.isCanonical(bad), label)
            assertNull(Uuid.toBytesOrNull(bad), label)
            assertFailsWith<IllegalArgumentException>(label) { Uuid.toBytes(bad) }
            assertNull(Aad.itemOrNull(vault, bad, 1, 1), label)
            assertNull(Aad.ewrapOrNull(bad), label)
            assertNull(Aad.adminSignOrNull(bad), label)
            assertNull(Aad.recoveryOrNull(bad), label)
            assertFailsWith<IllegalArgumentException>(label) { Aad.ewrap(bad) }
            assertFailsWith<IllegalArgumentException>(label) { Aad.adminSign(bad) }
            assertFailsWith<IllegalArgumentException>(label) { Aad.recovery(bad) }
        }
        assertNull(Aad.itemOrNull(vault, item, -1, 1))
        assertNull(Aad.itemOrNull(vault, item, 1, -1))
    }

    /** AD の単射性: 文字列として違う 2 つの ID が同じ AD になることはない(片方は必ず拒否される)。 */
    @Test
    fun differentIdStringsNeverShareAnAd() {
        val ad = Aad.item(vault, item, 1, 1).hex()
        for ((label, bad) in badIds) {
            assertFalse(Aad.itemOrNull(vault, bad, 1, 1)?.hex() == ad, label)
        }
    }
}
