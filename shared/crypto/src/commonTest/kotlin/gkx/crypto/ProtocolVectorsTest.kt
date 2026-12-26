package gkx.crypto

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `protocol/vectors の各 JSON`(T3。値は libsodium 本体で生成)を、`shared/crypto` の責務の範囲で通す。
 * JSON は Gradle の generateVectorSources で Kotlin 定数にしたもの(JVM / iOS 共通)。
 * 出典: protocol/vectors/README.md「各ベクタの使い方」。
 */
class ProtocolVectorsTest {
    /** ops 3 / 256 MiB の `ewrap-a2-target` も通す(約 0.3 秒/回。README は遅い環境で省略可としているが、ここでは常に実行)。 */
    @Test
    fun eWrap_deriveAndWrap() {
        var n = 0
        for (v in vectors(VectorFiles.eWrap).filter { it["mode"].str == "derive_and_wrap" }) {
            val i = v["input"]
            val e = v["expected"]
            val id = v["id"].str
            val pw = PasswordNormalizer.toKeyBytes(i["password_input"].str)
            assertEquals(e["password_nfc_trimmed_utf8_hex"].str, pw.hex(), "$id: 正規化")
            val params = KdfParams(i["kdf_params"]["opslimit"].long.toULong(), i["kdf_params"]["memlimit"].long)
            val salt = i["kdf_salt_hex"].bytes
            val sk = i["secret_key_hex"].bytes
            val accountId = i["account_id"].str

            val k1 = Kdf.stretch(pw, salt, params)
            assertEquals(e["k1_hex"].str, k1.hex(), "$id: k1")
            val skx = Kdf.secretKeyX(accountId, sk)
            assertEquals(e["sk_x_hex"].str, skx.hex(), "$id: SKx")
            val ak = Kdf.accountKey(skx, k1)
            assertEquals(e["ak_hex"].str, ak.hex(), "$id: AK")
            assertEquals(e["wrap_key_hex"].str, Kdf.wrapKey(ak).hex(), "$id: wrapKey")
            val authSeed = Kdf.authSeed(ak)
            assertEquals(e["auth_seed_hex"].str, authSeed.hex(), "$id: authSeed")
            assertEquals(e["auth_pk_hex"].str, Signer.keyPairFromSeed(authSeed).publicKey.hex(), "$id: auth_pk")

            // まとめ版も同じ結果
            val keys = Kdf.deriveAccountKeys(pw, sk, accountId, salt, params)
            assertEquals(e["ak_hex"].str, keys.ak.hex(), "$id: deriveAccountKeys")

            val personal = SealedBox.keyPairFromSeed(i["personal_seed_hex"].bytes)
            assertEquals(e["personal_pk_hex"].str, personal.publicKey.hex(), "$id: personal_pk")
            assertEquals(e["personal_sk_hex"].str, personal.secretKey.hex(), "$id: personal_sk")
            assertEquals(e["ad_hex"].str, Aad.ewrap(accountId).hex(), "$id: AD")
            val env = KeyEnvelope.wrapPersonalKey(keys.wrapKey, accountId, personal.secretKey, FixedRandom(i["wrap_nonce_hex"].bytes))
            assertEquals(e["e_wrap_hex"].str, env.hex(), "$id: E_wrap")
            assertContentEquals(personal.secretKey, KeyEnvelope.unwrapPersonalKey(keys.wrapKey, accountId, env), "$id: 開く")
            n++
        }
        assertEquals(3, n)
    }

    @Test
    fun eWrap_openFails() {
        var n = 0
        for (v in vectors(VectorFiles.eWrap).filter { it["mode"].str == "open_fails" }) {
            val i = v["input"]
            assertNull(KeyEnvelope.unwrapPersonalKey(i["wrap_key_hex"].bytes, i["account_id"].str, i["e_wrap_hex"].bytes), v["id"].str)
            n++
        }
        assertEquals(3, n)
    }

    @Test
    fun adminSignWrap_wrapAndOpenFails() {
        var wraps = 0
        var fails = 0
        for (v in vectors(VectorFiles.adminSignWrap)) {
            val i = v["input"]
            val e = v["expected"]
            val id = v["id"].str
            when (v["mode"].str) {
                "wrap" -> {
                    val key = i["wrap_key_hex"].bytes
                    val acc = i["account_id"].str
                    val seed = i["admin_sign_seed_hex"].bytes
                    assertEquals(e["admin_sign_pk_hex"].str, Signer.keyPairFromSeed(seed).publicKey.hex(), "$id: pk")
                    assertEquals(e["ad_hex"].str, Aad.adminSign(acc).hex(), "$id: AD")
                    assertEquals(e["ewrap_ad_hex"].str, Aad.ewrap(acc).hex(), "$id: E_wrap の AD")
                    val nonce = i["wrap_nonce_hex"].bytes
                    val env = KeyEnvelope.wrapAdminSignSeed(key, acc, seed, FixedRandom(nonce))
                    assertEquals(e["admin_sign_wrap_hex"].str, env.hex(), "$id: admin_sign_wrap")
                    assertEquals(72, env.size)
                    assertContentEquals(seed, KeyEnvelope.unwrapAdminSignSeed(key, acc, env), "$id: 開く")
                    // 同じ入力を E_wrap の AD で包むと別の封筒になる
                    val underEwrap = KeyEnvelope.wrapPersonalKey(key, acc, seed, FixedRandom(nonce))
                    assertEquals(e["envelope_under_ewrap_ad_hex"].str, underEwrap.hex(), "$id: E_wrap の AD で包む")
                    assertNotEquals(env.hex(), underEwrap.hex())
                    wraps++
                }
                "open_fails" -> {
                    val env = i["envelope_hex"].bytes
                    val key = i["wrap_key_hex"].bytes
                    val acc = i["account_id"].str
                    val opened = when (i["open_with_ad"].str) {
                        "admin_sign" -> KeyEnvelope.unwrapAdminSignSeed(key, acc, env)
                        "ewrap" -> KeyEnvelope.unwrapPersonalKey(key, acc, env)
                        else -> error("未知の open_with_ad")
                    }
                    assertNull(opened, id)
                    fails++
                }
            }
        }
        assertEquals(1, wraps)
        assertEquals(4, fails)
    }

    @Test
    fun itemAead_encryptAndOpenFails() {
        var enc = 0
        var fails = 0
        for (v in vectors(VectorFiles.itemAead)) {
            val i = v["input"]
            val e = v["expected"]
            val id = v["id"].str
            val key = i["vault_key_hex"].bytes
            val version = i["version"].long
            val schema = i["schema_ver"].long.toInt()
            when (v["mode"].str) {
                "encrypt" -> {
                    val ad = Aad.item(i["vault_id"].str, i["item_id"].str, version, schema)
                    assertEquals(e["ad_hex"].str, ad.hex(), "$id: AD")
                    assertEquals(44, ad.size)
                    val pt = i["plaintext_utf8"].str.encodeToByteArray()
                    val padded = Padding.pad(pt, i["pad_block_size"].long.toInt())
                    assertEquals(e["padded_plaintext_hex"].str, padded.hex(), "$id: パディング")
                    val blob = ItemCipher.encrypt(key, i["vault_id"].str, i["item_id"].str, version, schema, pt, FixedRandom(i["nonce_hex"].bytes))
                    assertEquals(e["blob_hex"].str, blob.hex(), "$id: blob")
                    assertEquals(e["blob_length"].long.toInt(), blob.size)
                    assertContentEquals(pt, ItemCipher.decrypt(key, i["vault_id"].str, i["item_id"].str, version, schema, blob), "$id: 復号")
                    assertEquals(e["padded_plaintext_hex"].str, Aead.open(key, blob, ad)?.hex(), "$id: 復号(パディング付き)")
                    enc++
                }
                "open_fails" -> {
                    val blob = i["blob_hex"].bytes
                    assertNull(ItemCipher.decrypt(key, i["vault_id"].str, i["item_id"].str, version, schema, blob), id)
                    fails++
                }
            }
        }
        assertEquals(5, enc)
        assertEquals(6, fails)
    }

    @Test
    fun seal_open() {
        var ok = 0
        var fails = 0
        for (v in vectors(VectorFiles.seal)) {
            val i = v["input"]
            val e = v["expected"]
            val id = v["id"].str
            when (v["mode"].str) {
                "seal_open" -> {
                    val kp = SealedBox.keyPairFromSeed(i["recipient_seed_hex"].bytes)
                    assertEquals(e["recipient_pk_hex"].str, kp.publicKey.hex(), "$id: pk")
                    assertEquals(e["recipient_sk_hex"].str, kp.secretKey.hex(), "$id: sk")
                    assertEquals(e["recipient_pk_hex"].str, SealedBox.publicKeyOf(kp.secretKey).hex(), "$id: scalarmult_base")
                    val sealed = e["sealed_hex"].bytes
                    assertEquals(e["sealed_length"].long.toInt(), sealed.size)
                    assertContentEquals(i["message_hex"].bytes, SealedBox.open(sealed, kp.publicKey, kp.secretKey), "$id: 開く")
                    ok++
                }
                "open_fails" -> {
                    assertNull(SealedBox.open(i["sealed_hex"].bytes, i["recipient_pk_hex"].bytes, i["recipient_sk_hex"].bytes), id)
                    fails++
                }
            }
        }
        assertEquals(2, ok)
        assertEquals(3, fails)
    }

    @Test
    fun requestSignature() {
        var pos = 0
        var neg = 0
        for (v in vectors(VectorFiles.requestSignature)) {
            val i = v["input"]
            val e = v["expected"]
            val id = v["id"].str
            val body = i["body_hex"].bytes
            assertEquals(e["body_sha256_hex"].str, Sodium.sha256(body).hex(), "$id: body sha256")
            val canonical = SignedMessages.requestCanonical(i["method"].str, i["path_and_query"].str, body, i["ts"].long, i["nonce_b64"].str, i["proto"].long.toInt())
            assertEquals(e["canonical_utf8"].str, canonical.decodeToString(), "$id: canonical")
            assertEquals(e["canonical_hex"].str, canonical.hex(), "$id: canonical hex")
            val kp = Signer.keyPairFromSeed(i["device_seed_hex"].bytes)
            assertEquals(e["device_pk_hex"].str, kp.publicKey.hex(), "$id: device_pk")
            val expectedSig = e["signature_hex"].bytes
            val verifies = e["signature_verifies"].bool
            assertEquals(verifies, Signer.verify(expectedSig, canonical, kp.publicKey), "$id: verify")
            val mine = Signer.sign(canonical, kp.secretKey)
            if (verifies) {
                assertEquals(e["signature_hex"].str, mine.hex(), "$id: 署名の一致(Ed25519 は決定論)")
                pos++
            } else {
                assertNotEquals(e["signature_hex"].str, mine.hex(), "$id: 負例は元入力の署名と異なる")
                neg++
            }
        }
        // 件数は protocol/vectors/request_signature.json に合わせる(正例 7 = GET sync など 6 + PUT /v1/me/credentials)
        assertEquals(7, pos)
        assertEquals(5, neg)
    }

    @Test
    fun enrollSignature() {
        val list = vectors(VectorFiles.enrollSignature)
        for (v in list) {
            val i = v["input"]
            val e = v["expected"]
            val id = v["id"].str
            val msg = SignedMessages.enrollDevice(i["member_id"].str, i["challenge_b64"].str, i["device_id"].str, i["device_sign_pk_b64"].str)
            assertEquals(e["message_utf8"].str, msg.decodeToString(), "$id: 署名対象")
            assertEquals(e["message_hex"].str, msg.hex(), "$id: 署名対象 hex")
            val kp = Signer.keyPairFromSeed(i["auth_seed_hex"].bytes)
            assertEquals(e["auth_pk_hex"].str, kp.publicKey.hex(), "$id: auth_pk")
            val sig = Signer.sign(msg, kp.secretKey)
            assertEquals(e["signature_hex"].str, sig.hex(), "$id: 署名")
            assertTrue(Signer.verify(sig, msg, kp.publicKey))
            assertEquals(sig.hex(), Signer.signWithSeed(msg, i["auth_seed_hex"].bytes).hex(), "$id: signWithSeed")
        }
        assertEquals(2, list.size)
    }
}
