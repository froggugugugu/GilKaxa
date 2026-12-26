package gkx.app.admin

import gkx.app.AppVectorFiles
import gkx.crypto.Signer
import gkx.sync.Json
import gkx.sync.list
import gkx.sync.obj
import gkx.sync.str
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * `protocol/vectors/approve_signature.json`(10 件)で承認の署名対象と検証を確かめる(T39)。
 * Go 側(`server/internal/auth`)が同じベクタを読み、署名の検証を行う。
 */
@OptIn(ExperimentalEncodingApi::class)
class ApprovalVectorTest {
    private class Vec(val id: String, val input: Map<String, Any?>, val expected: Map<String, Any?>)

    private val vectors: List<Vec> = Json.parse(AppVectorFiles.approveSignature).obj("v")["vectors"].list("vectors").map {
        val v = it.obj("vec")
        Vec(v.str("id"), v["input"].obj("input"), v["expected"].obj("expected"))
    }

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    @Test
    fun messageAndVerificationMatchAllTenVectors() {
        assertEquals(10, vectors.size)
        var positives = 0
        for (v in vectors) {
            val memberId = v.input.str("member_id")
            val pk = hex(v.input.str("personal_pk_hex"))
            val adminPk = hex(v.expected.str("admin_sign_pk_hex"))
            val sig = hex(v.expected.str("signature_hex"))
            assertContentEquals(hex(v.expected.str("message_hex")), ApprovalMessage.build(memberId, pk), "${v.id}: 署名対象")
            assertContentEquals(adminPk, Signer.keyPairFromSeed(hex(v.input.str("admin_sign_seed_hex"))).publicKey, "${v.id}: 公開鍵")
            assertEquals(v.expected.str("signature_b64"), Base64.encode(sig), v.id)
            val expected = v.expected["signature_verifies"] as Boolean
            if (expected) {
                positives++
                // Ed25519 は決定論: 同じ種で署名し直すとベクタの署名と一致する
                assertContentEquals(sig, Signer.signWithSeed(ApprovalMessage.build(memberId, pk), hex(v.input.str("admin_sign_seed_hex"))), "${v.id}: 署名")
            }
            assertEquals(expected, ApprovalMessage.verify(sig, memberId, pk, adminPk), v.id)
        }
        assertEquals(3, positives)
    }
}
