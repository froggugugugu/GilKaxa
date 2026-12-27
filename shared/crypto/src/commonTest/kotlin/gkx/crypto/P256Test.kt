package gkx.crypto

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** P-256 の鍵と ES256 の署名を OS の API で通す(JVM と iOS)。ベクタは `passkey`(ADR-019)。 */
@OptIn(ExperimentalEncodingApi::class)
class P256Test {
    private val all = vectors(VectorFiles.passkey)

    // ベクタ reg-basic / assert-basic の鍵(固定のテスト値)
    private val pkcs8: ByteArray = Base64.decode(all.first { it["id"].str == "assert-basic" }["input"]["private_key_pkcs8_b64"].str)
    private val message = "GilKaxa".encodeToByteArray()

    @Test
    fun verifyVectors() {
        val list = all.filter { it["mode"].str == "verify" }
        var positives = 0
        for (v in list) {
            val i = v["input"]
            val expected = v["expected"]["verifies"].bool
            assertEquals(expected, P256.verify(i["public_key_x963_hex"].bytes, i["signed_data_hex"].bytes, i["signature_hex"].bytes), v["id"].str)
            if (expected) positives++
        }
        assertEquals(9, list.size)
        assertEquals(3, positives)
    }

    @Test
    fun rejectedKeyVectors() {
        val list = all.filter { it["mode"].str == "key_rejected" }
        for (v in list) {
            val key = Base64.decode(v["input"]["private_key_b64"].str)
            assertFalse(P256.isAcceptablePkcs8(key), v["id"].str)
            assertFailsWith<IllegalArgumentException>(v["id"].str) { P256.sign(key, message) }
            assertFailsWith<IllegalArgumentException>(v["id"].str) { P256.publicKey(key) }
        }
        assertEquals(6, list.size)
    }

    @Test
    fun signsWithVectorKeys() {
        val list = all.filter { it["mode"].str == "assertion" }
        for (v in list) {
            val id = v["id"].str
            val key = Base64.decode(v["input"]["private_key_pkcs8_b64"].str)
            val before = key.copyOf()
            val publicKey = v["expected"]["public_key_x963_hex"].bytes
            val signed = v["expected"]["signed_data_hex"].bytes
            assertTrue(P256.isAcceptablePkcs8(key), id)
            assertContentEquals(publicKey, P256.publicKey(key), "$id: 公開鍵")
            // ベクタの署名(RFC 6979)は検証できる。自分の署名は乱数の k なので値は違うが、同じ公開鍵で検証できる
            assertTrue(P256.verify(publicKey, signed, v["expected"]["signature_der_hex"].bytes), "$id: ベクタの署名")
            val sig = P256.sign(key, signed)
            assertEquals(0x30, sig[0].toInt(), "$id: DER")
            assertTrue(P256.verify(publicKey, signed, sig), "$id: 自分の署名")
            assertFalse(P256.verify(publicKey, signed + byteArrayOf(0), sig), "$id: 別のメッセージ")
            assertContentEquals(before, key, "$id: 鍵を書き換えない")
        }
        assertEquals(2, list.size)
    }

    @Test
    fun generatedKeyHasThePublicKeyAndSigns() {
        val a = P256.generatePkcs8()
        val b = P256.generatePkcs8()
        assertEquals(P256.PKCS8_SIZE, a.size)
        assertTrue(P256.isAcceptablePkcs8(a))
        assertFalse(a.contentEquals(b))
        // 固定の部分はベクタの鍵と同じ並び(違うのは秘密の値 32 バイトと公開鍵 64 バイトだけ)
        assertContentEquals(pkcs8.copyOfRange(0, 36), a.copyOfRange(0, 36))
        assertContentEquals(pkcs8.copyOfRange(68, 74), a.copyOfRange(68, 74))
        val publicKey = P256.publicKey(a)
        assertEquals(P256.PUBLIC_KEY_SIZE, publicKey.size)
        assertContentEquals(a.copyOfRange(73, 138), publicKey)
        // 入っている公開鍵は秘密の値と対になっている
        assertTrue(P256.verify(publicKey, message, P256.sign(a, message)))
        assertFalse(P256.verify(P256.publicKey(b), message, P256.sign(a, message)))
    }

    @Test
    fun signaturesDifferButBothVerify() {
        val publicKey = P256.publicKey(pkcs8)
        val s1 = P256.sign(pkcs8, message)
        val s2 = P256.sign(pkcs8, message)
        assertFalse(s1.contentEquals(s2))
        assertTrue(P256.verify(publicKey, message, s1))
        assertTrue(P256.verify(publicKey, message, s2))
    }

    @Test
    fun emptyMessage() {
        val sig = P256.sign(pkcs8, ByteArray(0))
        assertTrue(P256.verify(P256.publicKey(pkcs8), ByteArray(0), sig))
        assertFalse(P256.verify(P256.publicKey(pkcs8), message, sig))
    }

    @Test
    fun keyWithoutPublicKeyIsNotAccepted() {
        // 公開鍵の入っていない PKCS#8(67 バイト。JCA の既定の出力など)は保存も署名もしない
        val bare = hex("3041020100301306072a8648ce3d020106082a8648ce3d030107042730250201010420") + pkcs8.copyOfRange(36, 68)
        assertEquals(67, bare.size)
        assertFalse(P256.isAcceptablePkcs8(bare))
        assertFailsWith<IllegalArgumentException> { P256.sign(bare, message) }
        assertFailsWith<IllegalArgumentException> { P256.publicKey(bare) }
    }

    /** 形は正しいが鍵として使えない PKCS#8: 公開鍵のすり替え・秘密の値が 0・秘密の値が位数 n。 */
    private fun inconsistentKeys(): List<Pair<String, ByteArray>> {
        val otherKey = Base64.decode(all.first { it["id"].str == "assert-subdomain-rp" }["input"]["private_key_pkcs8_b64"].str)
        assertFalse(otherKey.contentEquals(pkcs8))
        val n = hex("ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551")
        return listOf(
            "公開鍵のすり替え" to pkcs8.copyOf().also { P256.publicKey(otherKey).copyInto(it, 73) },
            "K=0" to pkcs8.copyOf().also { it.fill(0, 36, 68) },
            "K=n" to pkcs8.copyOf().also { n.copyInto(it, 36) },
        )
    }

    @Test
    fun keyWhosePublicKeyDoesNotMatchIsNotUsed() {
        assertTrue(P256.isConsistentPkcs8(pkcs8))
        assertTrue(P256.isConsistentPkcs8(P256.generatePkcs8()))
        for ((what, key) in inconsistentKeys()) {
            val before = key.copyOf()
            // 形だけの検査は通る(一覧の復号のたびに署名を走らせないため)。使う前の確認と署名で止める
            assertTrue(P256.isAcceptablePkcs8(key), what)
            assertFalse(P256.isConsistentPkcs8(key), what)
            assertFailsWith<IllegalArgumentException>(what) { P256.sign(key, message) }
            assertContentEquals(before, key, "$what: 鍵を書き換えない")
        }
        // 形が不正なものも false(例外を投げない)
        assertFalse(P256.isConsistentPkcs8(ByteArray(0)))
        assertFalse(P256.isConsistentPkcs8(pkcs8.copyOf(137)))
    }

    @Test
    fun keyWithCurveParametersIsAccepted() {
        // ECPrivateKey に曲線の識別子([0])も入れる書き方(150 バイト)。同じ鍵として読める
        val k = pkcs8.copyOfRange(36, 68)
        val tail = pkcs8.copyOfRange(68, 138)
        val curve = hex("a00a06082a8648ce3d030107")
        val head = hex("308193020100301306072a8648ce3d020106082a8648ce3d030107047930770201010420")
        val withCurve = head + k + curve + tail
        assertEquals(150, withCurve.size)
        assertTrue(P256.isAcceptablePkcs8(withCurve))
        assertContentEquals(P256.publicKey(pkcs8), P256.publicKey(withCurve))
        assertTrue(P256.verify(P256.publicKey(pkcs8), message, P256.sign(withCurve, message)))
        // 別の曲線の識別子が入っていれば通さない
        val other = head + k + hex("a00a06082a8648ce3d030106") + tail
        assertFalse(P256.isAcceptablePkcs8(other))
    }

    @Test
    fun malformedDerIsNotAccepted() {
        fun changed(index: Int, value: Int) = pkcs8.copyOf().also { it[index] = value.toByte() }
        assertFalse(P256.isAcceptablePkcs8(ByteArray(0)))
        assertFalse(P256.isAcceptablePkcs8(ByteArray(600) { 0x30 }))
        assertFalse(P256.isAcceptablePkcs8(changed(33, 2)), "ECPrivateKey の版が 1 でない")
        assertFalse(P256.isAcceptablePkcs8(changed(35, 0x21)), "秘密の値の長さが 32 でない")
        assertFalse(P256.isAcceptablePkcs8(changed(72, 1)), "BIT STRING の余りのビットが 0 でない")
        assertFalse(P256.isAcceptablePkcs8(changed(73, 2)), "圧縮した点")
        assertFalse(P256.isAcceptablePkcs8(hex("30820087") + pkcs8.copyOfRange(3, 138)), "長さの表記が最短でない")
    }

    @Test
    fun verifyRejectsMalformedInputs() {
        val publicKey = P256.publicKey(pkcs8)
        val sig = P256.sign(pkcs8, message)
        assertFalse(P256.verify(publicKey.copyOf(64), message, sig))
        assertFalse(P256.verify(publicKey.copyOf().also { it[0] = 2 }, message, sig))
        // 曲線の上に無い点
        assertFalse(P256.verify(ByteArray(65) { if (it == 0) 4 else 1 }, message, sig))
        assertFalse(P256.verify(publicKey, message, ByteArray(0)))
        assertFalse(P256.verify(publicKey, message, sig.copyOf(sig.size - 1)))
    }
}
