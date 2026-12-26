package gkx.crypto

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 復旧コード RC(FR-009)のベクタ `recovery_wrap` / `recover_signature` を、公開 API(Kdf / RecoveryEnvelope / SignedMessages)で通す。 */
class RecoveryVectorsTest {
    @Test
    fun recoveryWrap_deriveAndWrap() {
        var n = 0
        for (v in vectors(VectorFiles.recoveryWrap).filter { it["mode"].str == "derive_and_wrap" }) {
            val i = v["input"]
            val e = v["expected"]
            val id = v["id"].str
            val acc = i["account_id"].str
            val keys = Kdf.deriveRecoveryKeys(i["recovery_code_hex"].bytes, i["secret_key_hex"].bytes, acc)
            assertEquals(e["rc_master_hex"].str, keys.master.hex(), "$id: RCm")
            val rcWrap = Kdf.recoveryWrapKey(keys.master)
            assertEquals(e["k_rc_wrap_hex"].str, rcWrap.hex(), "$id: K_rc_wrap(中間値)")
            assertEquals(e["k_rcsk_wrap_hex"].str, keys.wrapKey.hex(), "$id: K_rcsk_wrap")
            assertEquals(e["k_rcsk_wrap_hex"].str, Kdf.recoveryEnvelopeKey(rcWrap, i["secret_key_hex"].bytes).hex(), "$id: K_rcsk_wrap(段ごと)")
            assertEquals(e["k_rc_auth_seed_hex"].str, keys.authSeed.hex(), "$id: K_rc_auth")
            assertEquals(e["recovery_auth_pk_hex"].str, Signer.keyPairFromSeed(keys.authSeed).publicKey.hex(), "$id: recovery_auth_pk")
            assertEquals(e["ad_hex"].str, Aad.recovery(acc).hex(), "$id: AD")
            val personal = SealedBox.keyPairFromSeed(i["personal_seed_hex"].bytes)
            assertEquals(e["personal_pk_hex"].str, personal.publicKey.hex(), "$id: personal_pk")
            val admin = if (i.has("admin_sign_seed_hex")) i["admin_sign_seed_hex"].bytes else null
            val env = RecoveryEnvelope.wrap(keys.wrapKey, acc, personal.secretKey, admin, FixedRandom(i["wrap_nonce_hex"].bytes))
            assertEquals(e["recovery_wrap_hex"].str, env.hex(), "$id: recovery_wrap")
            assertEquals(e["recovery_wrap_length"].long.toInt(), env.size, "$id: 長さ")
            @OptIn(ExperimentalEncodingApi::class)
            assertEquals(e["recovery_wrap_b64"].str, Base64.encode(env), "$id: Base64")
            val opened = assertNotNull(RecoveryEnvelope.unwrap(keys.wrapKey, acc, env), "$id: 開く")
            assertContentEquals(personal.secretKey, opened.personalSecretKey)
            if (admin == null) assertNull(opened.adminSignSeed) else assertContentEquals(admin, opened.adminSignSeed)
            n++
        }
        assertEquals(2, n)
    }

    @Test
    fun recoveryWrap_openFails() {
        var n = 0
        for (v in vectors(VectorFiles.recoveryWrap).filter { it["mode"].str == "open_fails" }) {
            val i = v["input"]
            val key = i["wrap_key_hex"].bytes
            val env = i["envelope_hex"].bytes
            val acc = i["account_id"].str
            val id = v["id"].str
            when (i["open_with_ad"].str) {
                "recovery" -> assertNull(RecoveryEnvelope.unwrap(key, acc, env), id)
                "ewrap" -> assertNull(Aead.open(key, env, Aad.ewrap(acc)), id)
                "admin_sign" -> assertNull(Aead.open(key, env, Aad.adminSign(acc)), id)
                else -> error("未知の open_with_ad")
            }
            n++
        }
        assertEquals(9, n)
    }

    @Test
    fun recoverSignature_messageAndSignature() {
        var n = 0
        for (v in vectors(VectorFiles.recoverSignature)) {
            val i = v["input"]
            val e = v["expected"]
            val id = v["id"].str
            val c = i["credentials"]
            val p = c["kdf_params"]
            val canonical = SignedMessages.credentialsCanonical(
                c["kdf_salt_b64"].str, KdfParams(p["opslimit"].long.toULong(), p["memlimit"].long),
                c["account_auth_pk_b64"].str, c["e_wrap_personal_sk_b64"].str,
                if (c["admin_sign_wrap_b64"].raw == null) null else c["admin_sign_wrap_b64"].str,
            )
            assertEquals(e["credentials_canonical_utf8"].str, canonical, "$id: canonical")
            assertEquals(e["credentials_sha256_hex"].str, Hashes.sha256Hex(canonical.encodeToByteArray()), "$id: sha256hex")
            val msg = SignedMessages.recover(i["member_id"].str, i["challenge_b64"].str, i["device_id"].str, i["device_sign_pk_b64"].str, canonical)
            assertEquals(e["message_utf8"].str, msg.decodeToString(), "$id: message")
            assertEquals(e["message_hex"].str, msg.hex(), "$id: message_hex")

            // 署名の鍵は RC だけから導く(SK に依存しない)
            val authSeed = Kdf.recoveryAuthSeed(Kdf.recoveryMaster(i["recovery_code_hex"].bytes, i["member_id"].str))
            val pk = Signer.keyPairFromSeed(authSeed).publicKey
            val sig = e["signature_hex"].bytes
            // 署名はベクタの recovery_auth_pk で検証する(`signature_verifies` が正例 / 負例を表す)
            assertEquals(e["signature_verifies"].bool, Signer.verify(sig, msg, e["recovery_auth_pk_hex"].bytes), "$id: verifies")
            if (e["signature_verifies"].bool) {
                assertEquals(e["recovery_auth_pk_hex"].str, pk.hex(), "$id: RC から導いた公開鍵")
                assertEquals(e["signature_hex"].str, Signer.signWithSeed(msg, authSeed).hex(), "$id: 署名は決定論")
            }
            n++
        }
        assertEquals(10, n)
    }

    /** `credentials_change`(PUT /v1/me/credentials の current_auth_sig。旧 AK の authSeed で署名)を通す。 */
    @Test
    fun credentialsChange_messageAndSignature() {
        var pos = 0
        var neg = 0
        for (v in vectors(VectorFiles.credentialsChange)) {
            val i = v["input"]
            val e = v["expected"]
            val id = v["id"].str
            val c = i["credentials"]
            val r = i["recovery"]
            val canonical = if (c.raw == null) null else {
                val p = c["kdf_params"]
                SignedMessages.credentialsCanonical(
                    c["kdf_salt_b64"].str, KdfParams(p["opslimit"].long.toULong(), p["memlimit"].long),
                    c["account_auth_pk_b64"].str, c["e_wrap_personal_sk_b64"].str,
                    if (c["admin_sign_wrap_b64"].raw == null) null else c["admin_sign_wrap_b64"].str,
                )
            }
            val recCanonical = if (r.raw == null) null else SignedMessages.recoveryCanonical(r["recovery_wrap_b64"].str, r["recovery_auth_pk_b64"].str)
            assertEquals(e["credentials_canonical_utf8"].str, canonical ?: "", "$id: credentials canonical")
            assertEquals(e["recovery_canonical_utf8"].str, recCanonical ?: "", "$id: recovery canonical")
            val msg = SignedMessages.credentialsChange(i["member_id"].str, i["device_id"].str, canonical, recCanonical)
            assertEquals(e["message_utf8"].str, msg.decodeToString(), "$id: message")
            assertEquals(e["message_hex"].str, msg.hex(), "$id: message_hex")

            val seed = i["current_auth_seed_hex"].bytes
            assertEquals(e["current_auth_pk_hex"].str, Signer.keyPairFromSeed(seed).publicKey.hex(), "$id: 現在の account_auth 公開鍵")
            val sig = e["signature_hex"].bytes
            val verifies = e["signature_verifies"].bool
            assertEquals(verifies, Signer.verify(sig, msg, e["current_auth_pk_hex"].bytes), "$id: verify")
            if (verifies) {
                assertEquals(e["signature_hex"].str, Signer.signWithSeed(msg, seed).hex(), "$id: 署名は決定論")
                pos++
            } else {
                neg++
            }
        }
        assertEquals(4, pos)
        assertEquals(11, neg)
    }

    @Test
    fun credentialsChangeMessage_isDomainSeparatedAndBindsAllParts() {
        val cred = "a\nargon2id13:1:8192\nb\nc\n"
        val rec = SignedMessages.recoveryCanonical("W", "P")
        assertEquals("W\nP", rec)
        val base = SignedMessages.credentialsChange("m", "d", cred, rec).decodeToString()
        val h = { s: String -> Hashes.sha256Hex(s.encodeToByteArray()) }
        assertEquals("GKX-CREDCHANGE-v1\nm\nd\n${h(cred)}\n${h(rec)}", base)
        assertEquals("GKX-CREDCHANGE-v1\nm\nd\n${h(cred)}\n${h("")}", SignedMessages.credentialsChange("m", "d", cred, null).decodeToString())
        assertEquals("GKX-CREDCHANGE-v1\nm\nd\n${h("")}\n${h(rec)}", SignedMessages.credentialsChange("m", "d", null, rec).decodeToString())
        assertTrue(base != SignedMessages.credentialsChange("m", "d2", cred, rec).decodeToString())
    }

    @Test
    fun recoveryCodeCodec_roundTrip() {
        val rc = ByteArray(16) { (it * 7 + 2).toByte() }
        val text = RecoveryCodeCodec.encode(rc)
        assertEquals(text, SecretKeyCodec.encode(rc), "表示形式は SK と同じ")
        assertContentEquals(rc, RecoveryCodeCodec.decode(text.lowercase()))
        assertNull(RecoveryCodeCodec.decode(text.dropLast(1) + (if (text.last() == '0') "1" else "0")))
    }
}
