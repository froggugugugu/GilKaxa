package gkx.crypto

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** T30 の受け入れ条件のうち、ベクタ JSON ではなく性質で確認するもの。 */
class CryptoCoreTest {
    private val fast = KdfParams(1UL, 8192L)
    private val accountId = "a0c45baf-fc95-4dd3-b220-73076c133f3a"
    private val salt = ByteArray(16) { it.toByte() }

    // ---- Kdf: 決定論と SK 依存

    @Test
    fun sameInputsGiveSameAccountKey() {
        val pw = PasswordNormalizer.toKeyBytes("correct horse")
        val sk = ByteArray(16) { (it + 1).toByte() }
        val a = Kdf.deriveAccountKeys(pw, sk, accountId, salt, fast)
        val b = Kdf.deriveAccountKeys(pw, sk, accountId, salt, fast)
        assertContentEquals(a.ak, b.ak)
        assertContentEquals(a.wrapKey, b.wrapKey)
        assertContentEquals(a.authSeed, b.authSeed)
    }

    @Test
    fun differentSecretKeyGivesDifferentAccountKey() {
        val pw = PasswordNormalizer.toKeyBytes("correct horse")
        val sk1 = ByteArray(16) { (it + 1).toByte() }
        val sk2 = sk1.copyOf().also { it[15] = (it[15].toInt() xor 1).toByte() }
        assertNotEquals(
            Kdf.deriveAccountKeys(pw, sk1, accountId, salt, fast).ak.hex(),
            Kdf.deriveAccountKeys(pw, sk2, accountId, salt, fast).ak.hex(),
        )
    }

    @Test
    fun differentPasswordOrAccountOrSaltGivesDifferentKey() {
        val sk = ByteArray(16) { 7 }
        val base = Kdf.deriveAccountKeys("a".encodeToByteArray(), sk, accountId, salt, fast).ak.hex()
        assertNotEquals(base, Kdf.deriveAccountKeys("b".encodeToByteArray(), sk, accountId, salt, fast).ak.hex())
        assertNotEquals(base, Kdf.deriveAccountKeys("a".encodeToByteArray(), sk, "6b2140d6-9bc7-442a-8d87-ab986772af09", salt, fast).ak.hex())
        assertNotEquals(base, Kdf.deriveAccountKeys("a".encodeToByteArray(), sk, accountId, ByteArray(16) { 9 }, fast).ak.hex())
    }

    @Test
    fun accountKeysCanBeWiped() {
        val keys = Kdf.deriveAccountKeys("a".encodeToByteArray(), ByteArray(16), accountId, salt, fast)
        keys.wipe()
        assertTrue(keys.ak.all { it == 0.toByte() } && keys.wrapKey.all { it == 0.toByte() } && keys.authSeed.all { it == 0.toByte() })
    }

    @Test
    fun defaultParamsAreA2Target() {
        assertEquals(3UL, KdfParams.DEFAULT.opsLimit)
        assertEquals(268435456L, KdfParams.DEFAULT.memLimitBytes)
    }

    // ---- パスワード正規化

    @Test
    fun passwordNormalization() {
        // NFD の "が"(か + 結合濁点)は NFC の "が" と同じバイト列になる
        assertContentEquals(PasswordNormalizer.toKeyBytes("が"), PasswordNormalizer.toKeyBytes("が"))
        // 前後の SPACE / TAB / LF / CR は除去、内部の空白は保持
        assertEquals("a b".encodeToByteArray().hex(), PasswordNormalizer.toKeyBytes(" \t\r\na b\n\r\t ").hex())
        // 全角スペースは除去しない(仕様は 4 種のみ)
        assertEquals("　a".encodeToByteArray().hex(), PasswordNormalizer.toKeyBytes("　a").hex())
    }

    // ---- RandomSource / Aead

    @Test
    fun systemRandomGivesRequestedSizeAndVaries() {
        assertEquals(24, SystemRandom.nextBytes(24).size)
        assertEquals(0, SystemRandom.nextBytes(0).size)
        assertNotEquals(SystemRandom.nextBytes(32).hex(), SystemRandom.nextBytes(32).hex())
    }

    @Test
    fun aeadRoundTripAndFailures() {
        val key = ByteArray(32) { it.toByte() }
        val ad = "ad".encodeToByteArray()
        val env = Aead.seal(key, "hello".encodeToByteArray(), ad)
        assertEquals(5 + Aead.OVERHEAD, env.size)
        assertEquals("hello", Aead.open(key, env, ad)?.decodeToString())
        assertNull(Aead.open(key, env, "other".encodeToByteArray()))
        assertNull(Aead.open(key, env.copyOf().also { it[30] = (it[30].toInt() xor 1).toByte() }, ad))
        assertNull(Aead.open(key, env.copyOf(Aead.OVERHEAD - 1), ad), "短すぎる封筒")
        // ノンスは毎回違う
        assertNotEquals(env.hex(), Aead.seal(key, "hello".encodeToByteArray(), ad).hex())
    }

    @Test
    fun keyEnvelopeRejectsWrongSize() {
        val key = ByteArray(32) { 1 }
        val env = KeyEnvelope.wrapPersonalKey(key, accountId, ByteArray(32) { 2 })
        assertEquals(KeyEnvelope.SIZE, env.size)
        assertNull(KeyEnvelope.unwrapPersonalKey(key, accountId, env + byteArrayOf(0)))
    }

    @Test
    fun itemAdUsesBigEndianFixedWidth() {
        val ad = Aad.item("d4ce0595-6bdf-46cc-9a09-ac0442dd6789", "8791b126-7738-4d3b-8cf3-ec38a64a9a18", 0x0102030405L, 0x0A0B0C0D)
        assertEquals("0000000102030405", ad.copyOfRange(32, 40).hex())
        assertEquals("0a0b0c0d", ad.copyOfRange(40, 44).hex())
    }

    @Test
    fun paddingBoundaries() {
        assertEquals(32, Padding.pad(ByteArray(0)).size)
        assertEquals(32, Padding.pad(ByteArray(31)).size)
        assertEquals(64, Padding.pad(ByteArray(32)).size)
        assertNull(Padding.unpad(ByteArray(32)))
    }

    // ---- SealedBox / X25519 / Signer

    @Test
    fun sealedBoxRoundTripWithInjectedKeySeed() {
        val kp = SealedBox.generate(FixedRandom(ByteArray(32) { 5 }))
        assertEquals(SealedBox.keyPairFromSeed(ByteArray(32) { 5 }).publicKey.hex(), kp.publicKey.hex())
        val vk = ByteArray(32) { 9 }
        val sealed = SealedBox.seal(vk, kp.publicKey)
        assertEquals(32 + SealedBox.OVERHEAD, sealed.size)
        assertContentEquals(vk, SealedBox.open(sealed, kp.publicKey, kp.secretKey))
    }

    @Test
    fun x25519SharedSecretAgrees() {
        val a = SealedBox.generate()
        val b = SealedBox.generate()
        assertContentEquals(X25519.scalarMult(a.secretKey, b.publicKey), X25519.scalarMult(b.secretKey, a.publicKey))
    }

    @Test
    fun signerRejectsTamperingAndBadSizes() {
        val kp = Signer.generate(FixedRandom(ByteArray(32) { 3 }))
        assertEquals(Signer.keyPairFromSeed(ByteArray(32) { 3 }).publicKey.hex(), kp.publicKey.hex())
        val sig = Signer.sign("m".encodeToByteArray(), kp.secretKey)
        assertTrue(Signer.verify(sig, "m".encodeToByteArray(), kp.publicKey))
        assertFalse(Signer.verify(sig, "n".encodeToByteArray(), kp.publicKey))
        assertFalse(Signer.verify(sig.copyOf(63), "m".encodeToByteArray(), kp.publicKey))
        assertFalse(Signer.verify(sig, "m".encodeToByteArray(), kp.publicKey.copyOf(31)))
    }

    // ---- SecretKeyCodec

    @Test
    fun secretKeyCodecRoundTrip() {
        val sk = ByteArray(16) { (it * 17 + 3).toByte() }
        val text = SecretKeyCodec.encode(sk)
        assertEquals(27 + 5, text.length) // 27 文字 + ハイフン 5 つ
        assertContentEquals(sk, SecretKeyCodec.decode(text))
        assertContentEquals(sk, SecretKeyCodec.decode(text.lowercase().replace("-", " ")), "小文字・空白区切りも読める")
        assertContentEquals(ByteArray(16), SecretKeyCodec.decode(SecretKeyCodec.encode(ByteArray(16))))
        assertContentEquals(ByteArray(16) { 0xFF.toByte() }, SecretKeyCodec.decode(SecretKeyCodec.encode(ByteArray(16) { 0xFF.toByte() })))
    }

    @Test
    fun secretKeyCodecReadsCrockfordAmbiguousLetters() {
        val sk = ByteArray(16) { 0 }
        val text = SecretKeyCodec.encode(sk) // 全部 0 -> "0" だらけ。O / o は 0、I / L は 1 として読める
        assertContentEquals(sk, SecretKeyCodec.decode(text.replace('0', 'O')))
    }

    @Test
    fun secretKeyCodecDetectsEverySingleCharacterChange() {
        val sk = ByteArray(16) { (it * 29 + 5).toByte() }
        val text = SecretKeyCodec.encode(sk)
        val symbols = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
        var checked = 0
        for (pos in text.indices) {
            if (text[pos] == '-') continue
            for (c in symbols) {
                if (c == text[pos]) continue
                val mutated = text.substring(0, pos) + c + text.substring(pos + 1)
                // 1 文字違いは、I/L/O の読み替えで同じ値になる場合を除き必ず失敗する
                assertNull(SecretKeyCodec.decode(mutated), "pos=$pos c=$c")
                checked++
            }
        }
        assertTrue(checked >= 27 * 31)
    }

    @Test
    fun secretKeyCodecDetectsAdjacentTranspositionAndBadLength() {
        val sk = ByteArray(16) { (it * 11 + 1).toByte() }
        val raw = SecretKeyCodec.encode(sk).replace("-", "")
        for (p in 0 until 25) {
            if (raw[p] == raw[p + 1]) continue
            val swapped = raw.substring(0, p) + raw[p + 1] + raw[p] + raw.substring(p + 2)
            assertNull(SecretKeyCodec.decode(swapped), "swap@$p")
        }
        assertNull(SecretKeyCodec.decode(raw.dropLast(1)))
        assertNull(SecretKeyCodec.decode(raw + "0"))
        assertNull(SecretKeyCodec.decode(""))
        assertNull(SecretKeyCodec.decode("U" + raw.substring(1)), "U は Base32 の文字ではない")
        assertNotNull(SecretKeyCodec.decode(raw))
        assertEquals(16, SecretKeyCodec.generate().size)
    }
}
