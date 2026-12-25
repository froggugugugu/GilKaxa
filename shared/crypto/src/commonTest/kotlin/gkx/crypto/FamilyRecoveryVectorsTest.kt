package gkx.crypto

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * 家族リカバリー(ADR-004 改訂)の暗号のベクタ: `family_recovery_wrap.json`(導出と封筒)、`family_recovery_share.json`
 * (分割・承認者宛ての包み・包み直し・サーバーの封・通しの復旧)、`family_recovery_complete.json`(署名対象と照合の文字列のもと)。
 * 判定だけのモード(`collect_verify`・`family_recovery_state`)は `shared/domain`、照合の語は `shared/app` のテストが読む。
 */
@OptIn(ExperimentalEncodingApi::class)
class FamilyRecoveryVectorsTest {
    @Test
    fun wrap_deriveAndWrap() {
        var member = 0
        var admin = 0
        for (v in vectors(VectorFiles.familyRecoveryWrap)) {
            if (v["mode"].str != "derive_and_wrap") continue
            val i = v["input"]
            val e = v["expected"]
            val id = v["id"].str
            val rs = i["rs_hex"].bytes
            val account = i["account_id"].str
            assertEquals(e["rs_master_hex"].str, FamilyRecovery.master(rs, account).hex(), "$id: RSm")
            val keys = FamilyRecovery.deriveKeys(rs, account)
            assertEquals(e["k_fr_wrap_hex"].str, keys.wrapKey.hex(), "$id: K_fr_wrap")
            assertEquals(e["k_fr_auth_seed_hex"].str, keys.authSeed.hex(), "$id: K_fr_auth")
            assertEquals(e["family_auth_pk_hex"].str, Signer.keyPairFromSeed(keys.authSeed).publicKey.hex(), "$id: family_auth_pk")
            val personal = SealedBox.keyPairFromSeed(i["personal_seed_hex"].bytes)
            assertEquals(e["personal_pk_hex"].str, personal.publicKey.hex(), "$id: personal_pk")
            val adminSeed = if (i.has("admin_sign_seed_hex")) i["admin_sign_seed_hex"].bytes else null
            assertEquals(e["plaintext_hex"].str, (personal.secretKey + (adminSeed ?: ByteArray(0))).hex(), "$id: 平文")
            assertEquals(e["ad_hex"].str, Aad.family(account).hex(), "$id: AD")
            val env = FamilyRecovery.wrap(keys.wrapKey, account, personal.secretKey, adminSeed, FixedRandom(i["wrap_nonce_hex"].bytes))
            assertEquals(e["family_wrap_hex"].str, env.hex(), "$id: 封筒")
            assertEquals(e["family_wrap_b64"].str, Base64.encode(env), "$id: Base64")
            assertEquals(e["family_wrap_length"].long.toInt(), env.size)
            val opened = assertNotNull(FamilyRecovery.unwrap(keys.wrapKey, account, env), id)
            assertContentEquals(personal.secretKey, opened.personalSecretKey, id)
            if (adminSeed == null) {
                assertNull(opened.adminSignSeed, id)
                assertEquals(FamilyRecovery.MEMBER_WRAP_SIZE, env.size)
                member++
            } else {
                assertContentEquals(adminSeed, opened.adminSignSeed, id)
                assertEquals(FamilyRecovery.ADMIN_WRAP_SIZE, env.size)
                admin++
            }
            // recovery_wrap として(同じ鍵でも)開かない
            assertNull(RecoveryEnvelope.unwrap(keys.wrapKey, account, env), "$id: recovery の AD では開かない")
        }
        assertEquals(1, member)
        assertEquals(1, admin)
    }

    @Test
    fun wrap_openFails() {
        var n = 0
        for (v in vectors(VectorFiles.familyRecoveryWrap)) {
            if (v["mode"].str != "open_fails") continue
            val i = v["input"]
            val id = v["id"].str
            assertEquals(false, v["expected"]["opens"].bool)
            val keys = FamilyRecovery.deriveKeys(i["rs_candidate_hex"].bytes, i["key_account_id"].str)
            val env = i["envelope_hex"].bytes
            val adAccount = i["ad_account_id"].str
            when (i["open_with_ad"].str) {
                "family" -> assertNull(FamilyRecovery.unwrap(keys.wrapKey, adAccount, env), id)
                "recovery" -> assertNull(Aead.open(keys.wrapKey, env, Aad.recovery(adAccount)), id)
                "ewrap" -> assertNull(Aead.open(keys.wrapKey, env, Aad.ewrap(adAccount)), id)
                "admin_sign" -> assertNull(Aead.open(keys.wrapKey, env, Aad.adminSign(adAccount)), id)
                else -> error("未知の open_with_ad")
            }
            n++
        }
        assertEquals(11, n)
    }

    private fun assertReason(expected: String, failName: String, got: FamilyShareOpen, id: String) {
        when (expected) {
            failName -> assertEquals(FamilyShareOpen.OpenFailed, got, id)
            "context_mismatch" -> assertEquals(FamilyShareOpen.ContextMismatch, got, id)
            else -> error("未知の reason $expected")
        }
    }

    @Test
    fun share_allModes() {
        val count = HashMap<String, Int>()
        val reasons = HashMap<String, Int>()
        for (v in vectors(VectorFiles.familyRecoveryShare)) {
            val i = v["input"]
            val e = v["expected"]
            val id = v["id"].str
            val mode = v["mode"].str
            when (mode) {
                "split" -> {
                    val appr = FamilyRecovery.xor(i["rs_hex"].bytes, i["share_srv_hex"].bytes)
                    assertEquals(e["share_appr_hex"].str, appr.hex(), "$id: 分割")
                    assertEquals(e["combined_hex"].str, FamilyRecovery.xor(appr, i["share_srv_hex"].bytes).hex(), "$id: 合成")
                }
                "approver_wrap" -> {
                    val sender = SealedBox.keyPairFromSeed(i["sender_seed_hex"].bytes)
                    val recipient = SealedBox.keyPairFromSeed(i["recipient_seed_hex"].bytes)
                    assertEquals(e["sender_pk_hex"].str, sender.publicKey.hex(), id)
                    assertEquals(e["recipient_pk_hex"].str, recipient.publicKey.hex(), id)
                    val share = i["share_appr_hex"].bytes
                    val member = i["member_id"].str
                    val version = i["config_version"].long
                    val w = FamilyShares.wrapForApprover(share, member, version, recipient.publicKey, sender.secretKey, FixedRandom(i["nonce_hex"].bytes))
                    assertEquals(e["wrapped_hex"].str, w.hex(), "$id: 包み")
                    assertEquals(e["wrapped_b64"].str, Base64.encode(w), id)
                    assertEquals(e["wrapped_length"].long.toInt(), w.size)
                    assertEquals(FamilyShares.APPROVER_SIZE, w.size)
                    assertEquals(e["plaintext_hex"].str, AuthBox.open(w, sender.publicKey, recipient.secretKey)?.hex(), "$id: 平文")
                    val opened = FamilyShares.openApproverShare(w, member, version, sender.publicKey, recipient.secretKey)
                    assertIs<FamilyShareOpen.Opened>(opened, id)
                    assertContentEquals(share, opened.share, id)
                    assertEquals(FamilyShareOpen.ContextMismatch, FamilyShares.openApproverShare(w, member, version + 1, sender.publicKey, recipient.secretKey), id)
                }
                "approver_wrap_fails" -> {
                    val got = FamilyShares.openApproverShare(
                        i["wrapped_hex"].bytes, i["member_id"].str, i["config_version"].long, i["sender_pk_hex"].bytes, i["recipient_sk_hex"].bytes,
                    )
                    assertEquals(false, e["opens"].bool)
                    assertReason(e["reason"].str, "box_open_failed", got, id)
                    reasons["$mode:${e["reason"].str}"] = (reasons["$mode:${e["reason"].str}"] ?: 0) + 1
                }
                "handoff" -> {
                    val sender = SealedBox.keyPairFromSeed(i["sender_seed_hex"].bytes)
                    val eph = SealedBox.keyPairFromSeed(i["ephemeral_seed_hex"].bytes)
                    assertEquals(e["sender_pk_hex"].str, sender.publicKey.hex(), id)
                    assertEquals(e["ephemeral_pk_hex"].str, eph.publicKey.hex(), id)
                    val share = i["share_appr_hex"].bytes
                    val w = assertNotNull(
                        FamilyShares.wrapHandoff(share, i["member_id"].str, i["request_id"].str, eph.publicKey, sender.secretKey, FixedRandom(i["nonce_hex"].bytes)),
                    )
                    assertEquals(e["wrapped_hex"].str, w.hex(), "$id: 包み直し")
                    assertEquals(e["wrapped_b64"].str, Base64.encode(w), id)
                    assertEquals(FamilyShares.HANDOFF_SIZE, w.size)
                    assertEquals(e["wrapped_length"].long.toInt(), w.size)
                    assertEquals(e["plaintext_hex"].str, AuthBox.open(w, sender.publicKey, eph.secretKey)?.hex(), "$id: 平文")
                    val opened = FamilyShares.openHandoff(w, i["member_id"].str, i["request_id"].str, sender.publicKey, eph.secretKey)
                    assertIs<FamilyShareOpen.Opened>(opened, id)
                    assertContentEquals(share, opened.share, id)
                }
                "handoff_fails" -> {
                    val got = FamilyShares.openHandoff(
                        i["wrapped_hex"].bytes, i["member_id"].str, i["request_id"].str, i["sender_pk_hex"].bytes, i["ephemeral_sk_hex"].bytes,
                    )
                    assertEquals(false, e["opens"].bool)
                    assertReason(e["reason"].str, "box_open_failed", got, id)
                    reasons["$mode:${e["reason"].str}"] = (reasons["$mode:${e["reason"].str}"] ?: 0) + 1
                }
                "server_seal" -> {
                    // 封は内部の一時鍵が乱数なので、開く側で確かめる
                    val eph = SealedBox.keyPairFromSeed(i["ephemeral_seed_hex"].bytes)
                    assertEquals(e["ephemeral_pk_hex"].str, eph.publicKey.hex(), id)
                    val sealed = e["sealed_hex"].bytes
                    assertEquals(e["sealed_length"].long.toInt(), sealed.size)
                    assertEquals(FamilyShares.SERVER_SEAL_SIZE, sealed.size)
                    assertEquals(e["sealed_b64"].str, Base64.encode(sealed), id)
                    assertEquals(e["plaintext_hex"].str, SealedBox.open(sealed, eph.publicKey, eph.secretKey)?.hex(), "$id: 平文")
                    val opened = FamilyShares.openServerSeal(sealed, i["member_id"].str, i["request_id"].str, eph.publicKey, eph.secretKey)
                    assertIs<FamilyShareOpen.Opened>(opened, id)
                    assertEquals(i["share_srv_hex"].str, opened.share.hex(), id)
                    // 自分で封じたものも同じ規則で開く
                    val mine = FamilyShares.sealServerShare(i["share_srv_hex"].bytes, i["member_id"].str, i["request_id"].str, eph.publicKey)
                    assertNotEquals(sealed.hex(), mine.hex(), "$id: 封は毎回変わる")
                    assertIs<FamilyShareOpen.Opened>(FamilyShares.openServerSeal(mine, i["member_id"].str, i["request_id"].str, eph.publicKey, eph.secretKey), id)
                }
                "server_seal_fails" -> {
                    val got = FamilyShares.openServerSeal(
                        i["sealed_hex"].bytes, i["member_id"].str, i["request_id"].str, i["ephemeral_pk_hex"].bytes, i["ephemeral_sk_hex"].bytes,
                    )
                    assertEquals(false, e["opens"].bool)
                    assertReason(e["reason"].str, "seal_open_failed", got, id)
                    reasons["$mode:${e["reason"].str}"] = (reasons["$mode:${e["reason"].str}"] ?: 0) + 1
                }
                "recover" -> {
                    val eph = SealedBox.keyPairFromSeed(i["ephemeral_seed_hex"].bytes)
                    val member = i["member_id"].str
                    val request = i["request_id"].str
                    val srv = FamilyShares.openServerSeal(i["server_share_hex"].bytes, member, request, eph.publicKey, eph.secretKey)
                    assertIs<FamilyShareOpen.Opened>(srv, id)
                    assertEquals(e["share_srv_hex"].str, srv.share.hex(), id)
                    val appr = FamilyShares.openHandoff(i["handoff_share_hex"].bytes, member, request, i["approver_pk_hex"].bytes, eph.secretKey)
                    assertIs<FamilyShareOpen.Opened>(appr, id)
                    assertEquals(e["share_appr_hex"].str, appr.share.hex(), id)
                    val rs = FamilyRecovery.xor(srv.share, appr.share)
                    assertEquals(e["rs_hex"].str, rs.hex(), "$id: RS")
                    val payload = assertNotNull(FamilyRecovery.unwrap(FamilyRecovery.deriveKeys(rs, member).wrapKey, member, i["family_wrap_hex"].bytes), id)
                    assertEquals(e["personal_sk_hex"].str, payload.personalSecretKey.hex(), "$id: 個人秘密鍵")
                    // 片方の断片だけでは開かない
                    assertNull(FamilyRecovery.unwrap(FamilyRecovery.deriveKeys(srv.share, member).wrapKey, member, i["family_wrap_hex"].bytes), id)
                    assertNull(FamilyRecovery.unwrap(FamilyRecovery.deriveKeys(appr.share, member).wrapKey, member, i["family_wrap_hex"].bytes), id)
                }
                "collect_verify" -> Unit // shared/domain のテストが読む
                else -> error("未知の mode $mode")
            }
            count[mode] = (count[mode] ?: 0) + 1
        }
        assertEquals(
            mapOf(
                "split" to 3, "approver_wrap" to 2, "approver_wrap_fails" to 7, "handoff" to 1, "handoff_fails" to 7,
                "server_seal" to 1, "server_seal_fails" to 6, "collect_verify" to 11, "recover" to 1,
            ),
            count,
        )
        assertEquals(
            mapOf(
                "approver_wrap_fails:context_mismatch" to 3, "approver_wrap_fails:box_open_failed" to 4,
                "handoff_fails:context_mismatch" to 2, "handoff_fails:box_open_failed" to 5,
                "server_seal_fails:context_mismatch" to 3, "server_seal_fails:seal_open_failed" to 3,
            ),
            reasons,
        )
    }

    @Test
    fun shares_rejectBadInputsWithoutThrowingOnServerValues() {
        val a = SealedBox.keyPairFromSeed(ByteArray(32) { 1 })
        val b = SealedBox.keyPairFromSeed(ByteArray(32) { 2 })
        val m = "9a061f4c-0cd1-4486-bc37-4fe7a1b2c3d4"
        val r = "e1adef62-ef56-42da-9ec2-ca11a1b2c3d4"
        val share = ByteArray(32) { 7 }
        val w = FamilyShares.wrapForApprover(share, m, 1, b.publicKey, a.secretKey)
        assertEquals(FamilyShareOpen.ContextMismatch, FamilyShares.openApproverShare(w, "NOT-A-UUID", 1, a.publicKey, b.secretKey))
        assertEquals(FamilyShareOpen.ContextMismatch, FamilyShares.openApproverShare(w, m, 0, a.publicKey, b.secretKey))
        assertEquals(FamilyShareOpen.OpenFailed, FamilyShares.openApproverShare(ByteArray(0), m, 1, a.publicKey, b.secretKey))
        // 承認者宛ての包みは、包み直しとしては使えない(長さも接頭辞も違う)
        assertEquals(FamilyShareOpen.OpenFailed, FamilyShares.openHandoff(w, m, r, a.publicKey, b.secretKey))
        val h = assertNotNull(FamilyShares.wrapHandoff(share, m, r, b.publicKey, a.secretKey))
        assertEquals(FamilyShareOpen.ContextMismatch, FamilyShares.openHandoff(h, m, "x", a.publicKey, b.secretKey))
        assertEquals(FamilyShareOpen.OpenFailed, FamilyShares.openServerSeal(ByteArray(123), m, r, b.publicKey, b.secretKey))
        // 位数の小さい一時公開鍵(すべて 0)には包めない
        assertNull(FamilyShares.wrapHandoff(share, m, r, ByteArray(32), a.secretKey))
        assertFailsWith<IllegalArgumentException> { FamilyShares.wrapForApprover(ByteArray(31), m, 1, b.publicKey, a.secretKey) }
        assertFailsWith<IllegalArgumentException> { FamilyShares.wrapForApprover(share, m, 0, b.publicKey, a.secretKey) }
        assertFailsWith<IllegalArgumentException> { FamilyShares.wrapForApprover(share, "x", 1, b.publicKey, a.secretKey) }
        assertFailsWith<IllegalArgumentException> { FamilyRecovery.xor(ByteArray(31), ByteArray(32)) }
        assertFailsWith<IllegalArgumentException> { FamilyRecovery.deriveKeys(ByteArray(16), m) }
        assertFailsWith<IllegalArgumentException> { FamilyRecovery.deriveKeys(ByteArray(32), "x") }
        assertNull(FamilyRecovery.unwrap(ByteArray(32), m, ByteArray(71)))
        assertNull(FamilyRecovery.unwrap(ByteArray(32), "x", ByteArray(72)))
    }

    private fun credentialsCanonical(c: J): String {
        val p = c["kdf_params"]
        return SignedMessages.credentialsCanonical(
            c["kdf_salt_b64"].str, KdfParams(p["opslimit"].long.toULong(), p["memlimit"].long),
            c["account_auth_pk_b64"].str, c["e_wrap_personal_sk_b64"].str,
            if (c["admin_sign_wrap_b64"].raw == null) null else c["admin_sign_wrap_b64"].str,
        )
    }

    @Test
    fun complete_signConfigUndoAndVerifyDigest() {
        val pos = HashMap<String, Int>()
        val neg = HashMap<String, Int>()
        fun tally(mode: String, verifies: Boolean) {
            val m = if (verifies) pos else neg
            m[mode] = (m[mode] ?: 0) + 1
        }
        for (v in vectors(VectorFiles.familyRecoveryComplete)) {
            val i = v["input"]
            val e = v["expected"]
            val id = v["id"].str
            val mode = v["mode"].str
            when (mode) {
                "sign" -> {
                    val cred = credentialsCanonical(i["credentials"])
                    val rec = SignedMessages.recoveryCanonical(i["recovery"]["recovery_wrap_b64"].str, i["recovery"]["recovery_auth_pk_b64"].str)
                    assertEquals(e["credentials_canonical_utf8"].str, cred, "$id: 資格情報の canonical")
                    assertEquals(e["recovery_canonical_utf8"].str, rec, "$id: 復旧コードの canonical")
                    assertEquals(e["credentials_sha256_hex"].str, Hashes.sha256Hex(cred.encodeToByteArray()), id)
                    assertEquals(e["recovery_sha256_hex"].str, Hashes.sha256Hex(rec.encodeToByteArray()), id)
                    val msg = SignedMessages.familyRecoveryComplete(
                        i["member_id"].str, i["request_id"].str, i["device_id"].str, i["device_sign_pk_b64"].str, cred, rec,
                    )
                    assertEquals(e["message_utf8"].str, msg.decodeToString(), "$id: 署名対象")
                    assertEquals(e["message_hex"].str, msg.hex(), id)
                    val sig = e["signature_hex"].bytes
                    assertEquals(e["signature_b64"].str, Base64.encode(sig), id)
                    val verifies = e["signature_verifies"].bool
                    assertEquals(verifies, Signer.verify(sig, msg, e["family_auth_pk_hex"].bytes), "$id: 検証")
                    val seed = FamilyRecovery.deriveKeys(i["rs_hex"].bytes, i["member_id"].str).authSeed
                    if (verifies) {
                        assertEquals(e["family_auth_pk_hex"].str, Signer.keyPairFromSeed(seed).publicKey.hex(), "$id: RS から導いた公開鍵")
                        assertEquals(e["signature_hex"].str, Signer.signWithSeed(msg, seed).hex(), "$id: 署名は決定論")
                    }
                    tally(mode, verifies)
                }
                "config_sign" -> {
                    val msg = SignedMessages.familyRecoveryConfig(
                        i["member_id"].str, i["device_id"].str, i["version"].long, i["approver_member_id"].str,
                        i["share_srv_b64"].str, i["approver_share_b64"].str, i["family_wrap_b64"].str, i["family_auth_pk_b64"].str,
                    )
                    assertEquals(e["message_utf8"].str, msg.decodeToString(), "$id: 署名対象")
                    assertEquals(e["message_hex"].str, msg.hex(), id)
                    assertEquals(e["content_sha256_hex"].str, msg.decodeToString().substringAfterLast('\n'), "$id: 内容のハッシュ")
                    val kp = Signer.keyPairFromSeed(i["account_auth_seed_hex"].bytes)
                    assertEquals(e["account_auth_pk_hex"].str, kp.publicKey.hex(), id)
                    val sig = e["signature_hex"].bytes
                    val verifies = e["signature_verifies"].bool
                    assertEquals(verifies, Signer.verify(sig, msg, kp.publicKey), "$id: 検証")
                    if (verifies) assertEquals(e["signature_hex"].str, Signer.sign(msg, kp.secretKey).hex(), "$id: 署名")
                    tally(mode, verifies)
                }
                "undo_sign" -> {
                    val msg = SignedMessages.familyRecoveryUndo(i["member_id"].str, i["request_id"].str, i["device_id"].str)
                    assertEquals(e["message_utf8"].str, msg.decodeToString(), "$id: 署名対象")
                    assertEquals(e["message_hex"].str, msg.hex(), id)
                    val kp = Signer.keyPairFromSeed(i["old_account_auth_seed_hex"].bytes)
                    assertEquals(e["old_account_auth_pk_hex"].str, kp.publicKey.hex(), id)
                    val verifies = e["signature_verifies"].bool
                    assertEquals(verifies, Signer.verify(e["signature_hex"].bytes, msg, kp.publicKey), "$id: 検証")
                    if (verifies) assertEquals(e["signature_hex"].str, Signer.sign(msg, kp.secretKey).hex(), "$id: 署名")
                    tally(mode, verifies)
                }
                "verification_words" -> {
                    val d = SignedMessages.familyRecoveryVerifyDigest(i["server_id"].str, i["member_id"].str, i["request_id"].str, i["ephemeral_pk_hex"].bytes)
                    assertEquals(e["digest_hex"].str, d.hex(), "$id: ハッシュ")
                    tally(mode, true)
                }
                else -> error("未知の mode $mode")
            }
        }
        assertEquals(mapOf("sign" to 2, "config_sign" to 2, "undo_sign" to 1, "verification_words" to 5), pos)
        assertEquals(mapOf("sign" to 13, "config_sign" to 10, "undo_sign" to 4), neg)
    }

    @Test
    fun signedMessages_rejectMalformedIds() {
        val m = "9a061f4c-0cd1-4486-bc37-4fe7a1b2c3d4"
        assertFailsWith<IllegalArgumentException> { SignedMessages.familyRecoveryUndo("$m\nx", m, m) }
        assertFailsWith<IllegalArgumentException> { SignedMessages.familyRecoveryUndo(m, m.uppercase(), m) }
        assertFailsWith<IllegalArgumentException> { SignedMessages.familyRecoveryConfig(m, m, 0, m, "a", "b", "c", "d") }
        assertFailsWith<IllegalArgumentException> { SignedMessages.familyRecoveryComplete(m, m, "x", "pk", "c", "r") }
        assertFailsWith<IllegalArgumentException> { SignedMessages.familyRecoveryVerifyDigest("short", m, m, ByteArray(32)) }
        assertFailsWith<IllegalArgumentException> { SignedMessages.familyRecoveryVerifyDigest("0".repeat(32), m, m, ByteArray(31)) }
    }
}
