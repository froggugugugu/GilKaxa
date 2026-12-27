package gkx.crypto

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** `protocol/vectors/restore_declaration.json`(正例 5 + 負例 8)。出典: README「restore_declaration」。 */
class RestoreDeclarationVectorsTest {
    @Test
    fun declaration_vectors() {
        var pos = 0
        var neg = 0
        val list = vectors(VectorFiles.restoreDeclaration)
        for (v in list) {
            val i = v["input"]
            val e = v["expected"]
            val id = v["id"].str
            val msg = SignedMessages.restoreDeclaration(i["server_id"].str, i["restore_id"].str, i["base_restore_id"].str, i["head_seq"].long, i["declared_at"].long)
            assertEquals(e["message_utf8"].str, msg.decodeToString(), "$id: 署名対象")
            assertEquals(e["message_hex"].str, msg.hex(), "$id: 署名対象 hex")
            assertEquals(
                e["confirm_code"].str,
                SignedMessages.restoreConfirmCode(i["server_id"].str, i["restore_id"].str, i["base_restore_id"].str, i["head_seq"].long),
                "$id: 確認コード",
            )
            val kp = Signer.keyPairFromSeed(i["admin_sign_seed_hex"].bytes)
            assertEquals(e["admin_sign_pk_hex"].str, kp.publicKey.hex(), "$id: 管理者署名公開鍵")
            val expectedSig = e["signature_hex"].bytes
            val verifies = e["signature_verifies"].bool
            assertEquals(verifies, Signer.verify(expectedSig, msg, kp.publicKey), "$id: verify")
            val mine = Signer.sign(msg, kp.secretKey)
            if (verifies) {
                assertEquals(e["signature_hex"].str, mine.hex(), "$id: 署名の一致")
                pos++
            } else {
                assertNotEquals(e["signature_hex"].str, mine.hex(), "$id: 負例は元入力の署名と異なる")
                neg++
            }
        }
        assertEquals(13, list.size)
        assertEquals(5, pos)
        assertEquals(8, neg)
    }

    private val sid = "f64490f05c6453fac7cc2d8e76b77683"
    private val rid = "d98eb576359ef23b8c956ecc2dec0822"
    private val base = "02a042af0c45928a2d88232371451b7d"

    @Test
    fun confirmCode_format() {
        val code = SignedMessages.restoreConfirmCode(sid, rid, base, 100)
        assertEquals("ANDB-B1MD-50M1-4AYP", code)
        assertEquals(19, code.length)
        assertTrue(code.split("-").all { it.length == 4 })
        // declared_at を含まないので、署名対象とは独立
        assertEquals(code, SignedMessages.restoreConfirmCode(sid, rid, base, 100))
    }

    @Test
    fun rejectsMalformedFields() {
        assertFailsWith<IllegalArgumentException> { SignedMessages.restoreDeclaration(sid.uppercase(), rid, base, 1, 1) }
        assertFailsWith<IllegalArgumentException> { SignedMessages.restoreDeclaration(sid, rid + "\n1", base, 1, 1) }
        assertFailsWith<IllegalArgumentException> { SignedMessages.restoreDeclaration(sid, rid.dropLast(1), base, 1, 1) }
        assertFailsWith<IllegalArgumentException> { SignedMessages.restoreDeclaration(sid, rid, base, -1, 1) }
        assertFailsWith<IllegalArgumentException> { SignedMessages.restoreDeclaration(sid, rid, base, 1, -1) }
        assertFailsWith<IllegalArgumentException> { SignedMessages.restoreConfirmCode(sid, rid, "", 1) }
    }

    @Test
    fun restoreIds_canonical() {
        assertTrue(RestoreIds.isCanonical(sid))
        assertFalse(RestoreIds.isCanonical(sid.uppercase()))
        assertFalse(RestoreIds.isCanonical("f64490f0-5c64-53fa-c7cc-2d8e76b77683"))
        assertFalse(RestoreIds.isCanonical(sid + "0"))
        assertFalse(RestoreIds.isCanonical(""))
        assertFalse(RestoreIds.isCanonical("ｆ64490f05c6453fac7cc2d8e76b77683")) // 全角
        assertFalse(RestoreIds.isCanonical("g64490f05c6453fac7cc2d8e76b77683"))
    }
}
