package gkx.app.passkey

import gkx.app.AppVectorFiles
import gkx.crypto.Hashes
import gkx.crypto.P256
import gkx.crypto.RandomSource
import gkx.domain.Pkcs8P256
import gkx.sync.Json
import gkx.sync.list
import gkx.sync.long
import gkx.sync.obj
import gkx.sync.str
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `protocol/vectors/passkey.json`(20 件)で、パスキーの応答の組み立てと署名を確かめる(T118。JVM と iOS)。
 * 登録は 1 バイトも違わないこと。利用の署名は乱数の k なのでベクタと値は違うが、ベクタの公開鍵で検証できること。
 */
@OptIn(ExperimentalEncodingApi::class)
class PasskeyVectorTest {
    private class Vec(val id: String, val mode: String, val input: Map<String, Any?>, val expected: Map<String, Any?>)

    private val vectors: List<Vec> = Json.parse(AppVectorFiles.passkey).obj("v")["vectors"].list("vectors").map {
        val v = it.obj("vec")
        Vec(v.str("id"), v.str("mode"), v["input"].obj("input"), v["expected"].obj("expected"))
    }

    private fun mode(name: String, count: Int): List<Vec> = vectors.filter { it.mode == name }.also { assertEquals(count, it.size, name) }

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun ByteArray.contains(part: ByteArray): Boolean =
        (0..size - part.size).any { at -> part.indices.all { this[at + it] == part[it] } }

    /** 138 バイトの形の PKCS#8 の中の秘密の値(32 バイト)。 */
    private fun scalarOf(pkcs8: ByteArray): ByteArray = pkcs8.copyOfRange(36, 68).also { assertEquals(P256.PKCS8_SIZE, pkcs8.size) }

    private fun assertNoPrivateKey(what: String, response: ByteArray, pkcs8: ByteArray) {
        assertFalse(response.contains(scalarOf(pkcs8)), "$what に秘密の値が入っている")
        assertFalse(response.contains(pkcs8), "$what に PKCS#8 が入っている")
    }

    @Test
    fun allTwentyVectorsAreCovered() {
        assertEquals(20, vectors.size)
        assertEquals(setOf("registration", "assertion", "verify", "key_rejected"), vectors.map { it.mode }.toSet())
    }

    @Test
    fun registrationMatchesByteForByte() {
        for (v in mode("registration", 3)) {
            val rpId = v.input.str("rp_id_utf8")
            val credentialId = hex(v.input.str("credential_id_hex"))
            val key = Base64.decode(v.input.str("private_key_pkcs8_b64"))
            val publicKey = hex(v.expected.str("public_key_x963_hex"))
            assertEquals(PasskeyAuthenticator.FLAGS_REGISTRATION, v.input.str("flags_hex").toInt(16), v.id)
            assertEquals(v.input.str("aaguid").replace("-", ""), PasskeyAuthenticator.AAGUID.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }, v.id)
            assertEquals(0L, v.expected.long("sign_count"), v.id)
            assertTrue(Pkcs8P256.looksValid(key), "${v.id}: 保存できる鍵")
            assertContentEquals(publicKey, P256.publicKey(key), "${v.id}: 公開鍵")
            assertContentEquals(hex(v.expected.str("cose_key_hex")), PasskeyAuthenticator.coseKey(publicKey), "${v.id}: COSE 公開鍵")

            val r = PasskeyAuthenticator.registrationResponse(rpId, credentialId, key)
            assertContentEquals(hex(v.expected.str("auth_data_hex")), r.authenticatorData, "${v.id}: authenticatorData")
            assertContentEquals(hex(v.expected.str("attestation_object_hex")), r.attestationObject, "${v.id}: attestationObject")
            assertContentEquals(hex(v.expected.str("rp_id_hash_hex")), r.authenticatorData.copyOf(32), "${v.id}: rpIdHash")
            // 応答に入るのは公開鍵だけ
            assertNoPrivateKey("${v.id}: authenticatorData", r.authenticatorData, key)
            assertNoPrivateKey("${v.id}: attestationObject", r.attestationObject, key)
            assertTrue(r.attestationObject.contains(publicKey.copyOfRange(1, 33)), "${v.id}: 公開鍵の X は入る")
        }
    }

    @Test
    fun assertionSignsTheExpectedDataAndVerifies() {
        for (v in mode("assertion", 2)) {
            val rpId = v.input.str("rp_id_utf8")
            val key = Base64.decode(v.input.str("private_key_pkcs8_b64"))
            val before = key.copyOf()
            val clientDataHash = hex(v.input.str("client_data_hash_hex"))
            val publicKey = hex(v.expected.str("public_key_x963_hex"))
            val signed = hex(v.expected.str("signed_data_hex"))
            assertEquals(PasskeyAuthenticator.FLAGS_ASSERTION, v.input.str("flags_hex").toInt(16), v.id)
            assertEquals(0L, v.expected.long("sign_count"), v.id)

            val a = PasskeyAuthenticator.assertion(rpId, key, clientDataHash)
            assertContentEquals(hex(v.expected.str("auth_data_hex")), a.authenticatorData, "${v.id}: authenticatorData")
            assertEquals(PasskeyAuthenticator.ASSERTION_AUTH_DATA_SIZE, a.authenticatorData.size, v.id)
            assertContentEquals(signed, PasskeyAuthenticator.signedData(a.authenticatorData, clientDataHash), "${v.id}: 署名対象")
            // ベクタの署名(RFC 6979)を検証でき、自分の署名(乱数の k)もベクタの公開鍵で検証できる
            assertTrue(P256.verify(publicKey, signed, hex(v.expected.str("signature_der_hex"))), "${v.id}: ベクタの署名")
            assertTrue(P256.verify(publicKey, signed, a.signature), "${v.id}: 自分の署名")
            assertContentEquals(before, key, "${v.id}: 鍵を書き換えない")
            assertNoPrivateKey("${v.id}: authenticatorData", a.authenticatorData, key)
            assertNoPrivateKey("${v.id}: 署名", a.signature, key)
        }
    }

    @Test
    fun verifyVectors() {
        var positives = 0
        for (v in mode("verify", 9)) {
            val expected = v.expected["verifies"] as Boolean
            if (expected) positives++
            assertEquals(
                expected,
                P256.verify(hex(v.input.str("public_key_x963_hex")), hex(v.input.str("signed_data_hex")), hex(v.input.str("signature_hex"))),
                v.id,
            )
        }
        assertEquals(3, positives)
        // DER でない 64 バイト(r || s)は検証に通さない
        val raw = vectors.single { it.id == "verify-fails-raw-r-s" }
        assertEquals(64, hex(raw.input.str("signature_hex")).size)
        assertEquals(false, raw.expected["verifies"])
    }

    @Test
    fun rejectedKeysAreNeitherStoredNorUsed() {
        val hash = ByteArray(32) { 7 }
        for (v in mode("key_rejected", 6)) {
            assertEquals(false, v.expected["accepted"], v.id)
            val key = Base64.decode(v.input.str("private_key_b64"))
            assertFalse(Pkcs8P256.looksValid(key), "${v.id}: 保存しない")
            assertFailsWith<IllegalArgumentException>(v.id) { PasskeyAuthenticator.assertion("example.com", key, hash) }
            assertFailsWith<IllegalArgumentException>(v.id) { PasskeyAuthenticator.registrationResponse("example.com", byteArrayOf(1), key) }
        }
    }

    @Test
    fun keyWithoutPublicKeyIsNeitherStoredNorUsed() {
        // 公開鍵の入っていない PKCS#8(67 バイト)は受け入れない(ベクタには無い形)
        val full = Base64.decode(mode("assertion", 2).first().input.str("private_key_pkcs8_b64"))
        val bare = hex("3041020100301306072a8648ce3d020106082a8648ce3d030107042730250201010420") + scalarOf(full)
        assertEquals(67, bare.size)
        assertFalse(Pkcs8P256.looksValid(bare))
        assertFailsWith<IllegalArgumentException> { PasskeyAuthenticator.assertion("example.com", bare, ByteArray(32)) }
        assertFailsWith<IllegalArgumentException> { PasskeyAuthenticator.registrationResponse("example.com", byteArrayOf(1), bare) }
    }

    @Test
    fun keyWhosePublicKeyDoesNotMatchIsNeitherRegisteredNorUsed() {
        // 形は正しいが、公開鍵が秘密の値と対でない(すり替え)・秘密の値が 0・秘密の値が位数 n の PKCS#8
        val keys = mode("assertion", 2).map { Base64.decode(it.input.str("private_key_pkcs8_b64")) }
        val full = keys[0]
        assertFalse(full.contentEquals(keys[1]))
        val n = hex("ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551")
        val bad = listOf(
            "公開鍵のすり替え" to full.copyOf().also { P256.publicKey(keys[1]).copyInto(it, 73) },
            "K=0" to full.copyOf().also { it.fill(0, 36, 68) },
            "K=n" to full.copyOf().also { n.copyInto(it, 36) },
        )
        for ((what, key) in bad) {
            assertTrue(Pkcs8P256.looksValid(key), "$what: 形だけの検査は通る")
            assertTrue(P256.isAcceptablePkcs8(key), what)
            assertFalse(P256.isConsistentPkcs8(key), what)
            assertFailsWith<IllegalArgumentException>(what) { P256.sign(key, ByteArray(1)) }
            assertFailsWith<IllegalArgumentException>(what) { PasskeyAuthenticator.assertion("example.com", key, ByteArray(32)) }
            assertFailsWith<IllegalArgumentException>(what) { PasskeyAuthenticator.registrationResponse("example.com", byteArrayOf(1), key) }
        }
    }

    @Test
    fun createMakesAKeyOnTheDeviceAndReturnsOnlyThePublicKey() {
        val fixedId = ByteArray(PasskeyAuthenticator.CREDENTIAL_ID_SIZE) { (it + 1).toByte() }
        val created = PasskeyAuthenticator.create("example.com", RandomSource { size -> fixedId.copyOf(size) })
        val other = PasskeyAuthenticator.create("example.com")
        try {
            assertEquals(P256.PKCS8_SIZE, created.privateKey.size)
            assertTrue(Pkcs8P256.looksValid(created.privateKey))
            assertContentEquals(fixedId, created.credentialId)
            assertEquals(PasskeyAuthenticator.CREDENTIAL_ID_SIZE, other.credentialId.size)
            assertFalse(created.privateKey.contentEquals(other.privateKey), "鍵は毎回新しい")
            assertFalse(created.credentialId.contentEquals(other.credentialId), "ID は毎回新しい")
            assertEquals("NewPasskey(<redacted>)", created.toString())

            // 応答は同じ入力から組み立て直したものと同じで、公開鍵だけが入る
            val again = PasskeyAuthenticator.registrationResponse("example.com", created.credentialId, created.privateKey)
            assertContentEquals(again.authenticatorData, created.response.authenticatorData)
            assertContentEquals(again.attestationObject, created.response.attestationObject)
            val publicKey = P256.publicKey(created.privateKey)
            val authData = created.response.authenticatorData
            assertEquals(37 + 16 + 2 + PasskeyAuthenticator.CREDENTIAL_ID_SIZE + 77, authData.size)
            assertContentEquals(Hashes.sha256("example.com".encodeToByteArray()), authData.copyOf(32))
            assertEquals(PasskeyAuthenticator.FLAGS_REGISTRATION, authData[32].toInt() and 0xff)
            assertContentEquals(ByteArray(4), authData.copyOfRange(33, 37), "回数は 0")
            assertContentEquals(PasskeyAuthenticator.AAGUID, authData.copyOfRange(37, 53))
            assertContentEquals(PasskeyAuthenticator.coseKey(publicKey), authData.copyOfRange(authData.size - 77, authData.size))
            assertNoPrivateKey("authenticatorData", authData, created.privateKey)
            assertNoPrivateKey("attestationObject", created.response.attestationObject, created.privateKey)

            // 作った鍵でそのまま利用でき、登録した公開鍵で検証できる
            val hash = Hashes.sha256("challenge".encodeToByteArray())
            val a = PasskeyAuthenticator.assertion("example.com", created.privateKey, hash)
            assertTrue(P256.verify(publicKey, PasskeyAuthenticator.signedData(a.authenticatorData, hash), a.signature))
            assertFalse(P256.verify(P256.publicKey(other.privateKey), PasskeyAuthenticator.signedData(a.authenticatorData, hash), a.signature))
            assertNoPrivateKey("署名", a.signature, created.privateKey)
        } finally {
            created.wipe()
            other.wipe()
        }
        assertContentEquals(ByteArray(P256.PKCS8_SIZE), created.privateKey, "wipe でゼロになる")
    }

    @Test
    fun rejectsBadArguments() {
        val key = Base64.decode(mode("assertion", 2).first().input.str("private_key_pkcs8_b64"))
        assertFailsWith<IllegalArgumentException> { PasskeyAuthenticator.assertion("", key, ByteArray(32)) }
        assertFailsWith<IllegalArgumentException> { PasskeyAuthenticator.assertion("example.com", key, ByteArray(31)) }
        assertFailsWith<IllegalArgumentException> { PasskeyAuthenticator.registrationResponse("", byteArrayOf(1), key) }
        assertFailsWith<IllegalArgumentException> { PasskeyAuthenticator.registrationResponse("example.com", ByteArray(0), key) }
        assertFailsWith<IllegalArgumentException> { PasskeyAuthenticator.registrationResponse("example.com", ByteArray(1024), key) }
        assertFailsWith<IllegalArgumentException> { PasskeyAuthenticator.create("") }
        assertFailsWith<IllegalArgumentException> { PasskeyAuthenticator.coseKey(ByteArray(64)) }
    }
}
