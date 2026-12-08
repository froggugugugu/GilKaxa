@file:OptIn(ExperimentalUnsignedTypes::class)

package spike

import com.ionspin.kotlin.crypto.LibsodiumInitializer
import com.ionspin.kotlin.crypto.aead.AeadCorrupedOrTamperedDataException
import com.ionspin.kotlin.crypto.aead.AuthenticatedEncryptionWithAssociatedData as Aead
import com.ionspin.kotlin.crypto.box.Box
import com.ionspin.kotlin.crypto.generichash.GenericHash
import com.ionspin.kotlin.crypto.kdf.Kdf
import com.ionspin.kotlin.crypto.pwhash.PasswordHash
import com.ionspin.kotlin.crypto.pwhash.crypto_pwhash_argon2id_ALG_ARGON2ID13
import com.ionspin.kotlin.crypto.scalarmult.ScalarMultiplication
import com.ionspin.kotlin.crypto.signature.InvalidSignatureException
import com.ionspin.kotlin.crypto.signature.Signature
import com.ionspin.kotlin.crypto.util.LibsodiumUtil
import com.ionspin.kotlin.crypto.util.encodeToUByteArray
import com.ionspin.kotlin.crypto.util.hexStringToUByteArray
import com.ionspin.kotlin.crypto.util.toHexString
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.measureTime

/**
 * S-1: ionspin libsodium bindings の 6 API を公式ベクタで照合する(JVM / iosSimulatorArm64 共通)。
 * 参照実装: libsodium 1.0.18(Debian の libsodium-dev を Docker で実行、C 直呼び)と Python hashlib / PyNaCl。
 */
class SodiumVectorTest {
    private fun hex(s: String) = s.hexStringToUByteArray()
    private fun UByteArray.hex() = toHexString()

    @BeforeTest
    fun init() {
        if (!LibsodiumInitializer.isInitialized()) {
            var done = false
            LibsodiumInitializer.initializeWithCallback { done = true }
            assertTrue(done || LibsodiumInitializer.isInitialized(), "libsodium の初期化に失敗")
        }
    }

    // ---------------------------------------------------------------- 1. Argon2id (crypto_pwhash)

    /**
     * libsodium test/default/pwhash_argon2id.c の tv3(`crypto_pwhash_str_verify` 用の既知の文字列)。
     * https://github.com/jedisct1/libsodium/blob/master/test/default/pwhash_argon2id.c (tv3 の [2] [4] [5])
     * 期待結果は同ディレクトリ pwhash_argon2id.exp(失敗は [0] [1] [3] のみ = [2] [4] [5] は一致)。
     * tv/tv2 の生出力ベクタはパスワードが任意バイト列(UTF-8 でない)で、ionspin の API が String のため投入できない。
     */
    @Test
    fun argon2id_libsodiumStrVerifyVectors() {
        assertTrue(
            PasswordHash.strVerify(
                "\$argon2id\$v=19\$m=4882,t=2,p=1\$bA81arsiXysd3WbTRzmEOw\$Nm8QBM+7RH1DXo9rvp5cwKEOOOfD2g6JuxlXihoNcpE",
                "",
            ),
            "tv3[2]",
        )
        assertTrue(
            PasswordHash.strVerify(
                "\$argon2id\$v=19\$m=4096,t=19,p=1\$PkEgMTYtYnl0ZXMgc2FsdA\$ltB/ue1kPtBMBGfsysMpPigE6hiNEKZ9vs8vLNVDQGA",
                "^T5H\$JYt39n%K*j:W]!1s?vg!:jGi]Ax?..l7[p0v:1jHTpla9;]bUN;?bWyCbtqg ",
            ),
            "tv3[4]",
        )
        assertTrue(
            PasswordHash.strVerify(
                "\$argon2id\$v=19\$m=4096,t=1,p=3\$PkEgcHJldHR5IGxvbmcgc2FsdA\$HUqx5Z1b/ZypnUrvvJ5UC2Q+T6Q1WwASK/Kr9dRbGA0",
                "K3S=KyH#)36_?]LxeR8QNKw6X=gFbxai\$C%29V*",
            ),
            "tv3[5]",
        )
        // 負例: パスワード違いは false
        assertFalse(
            PasswordHash.strVerify(
                "\$argon2id\$v=19\$m=4882,t=2,p=1\$bA81arsiXysd3WbTRzmEOw\$Nm8QBM+7RH1DXo9rvp5cwKEOOOfD2g6JuxlXihoNcpE",
                "x",
            ),
        )
    }

    /**
     * 生の `crypto_pwhash`(raw 出力、salt 16B)。libsodium 1.0.18 の C 参照実装(Docker)で生成した値。
     * password="password", salt=00..0f, out=32B。ARCH 付録 A.2 の既定(ops 3 / 256 MiB)と INTERACTIVE 相当(ops 2 / 64 MiB)。
     */
    @Test
    fun argon2id_rawPwhash_matchesReference() {
        val salt = UByteArray(16) { it.toUByte() }
        val interactive = PasswordHash.pwhash(32, "password", salt, 2UL, 67108864, crypto_pwhash_argon2id_ALG_ARGON2ID13)
        assertEquals("3fde0023e9c90652edac14784971e4258e084751bce00b5965d995c639b15cff", interactive.hex())
    }

    /** ARCH 付録 A.2 の目標パラメータ(ops 3 / 256 MiB)。所要時間は参考値(実機判定は S-3)。 */
    @Test
    fun argon2id_a2Params_matchesReferenceAndTiming() {
        val salt = UByteArray(16) { it.toUByte() }
        var out = UByteArray(0)
        val runs = (1..3).map { measureTime { out = PasswordHash.pwhash(32, "password", salt, 3UL, 268435456, crypto_pwhash_argon2id_ALG_ARGON2ID13) } }
        assertEquals("e66da918819597eff743fd6f8f38ec84083726c03cab1af7d5c5a9147940a209", out.hex())
        println("[S1-TIMING] argon2id ops=3 mem=256MiB: ${runs.joinToString { it.toString() }}")
    }

    // ---------------------------------------------------------------- 2. crypto_kdf

    /**
     * libsodium test/default/kdf.c / kdf.exp: master_key = 00..1f、context = "KDF test"。
     * https://github.com/jedisct1/libsodium/blob/master/test/default/kdf.c (tv_kdf)
     * (1) subkey_id=0/1, 64B  (2) 後半ループの i=16(長さ16, id16)と i=32(長さ32, id32)
     */
    @Test
    fun kdf_libsodiumVectors() {
        val master = UByteArray(32) { it.toUByte() }
        assertEquals(
            "a0c724404728c8bb95e5433eb6a9716171144d61efb23e74b873fcbeda51d8071b5d70aae12066dfc94ce943f145aa176c055040c3dd73b0a15e36254d450614",
            Kdf.deriveFromKey(0U, 64, "KDF test", master).hex(),
        )
        assertEquals(
            "02507f144fa9bf19010bf7c70b235b4c2663cc00e074f929602a5e2c10a780757d2a3993d06debc378a90efdac196dd841817b977d67b786804f6d3cd585bab5",
            Kdf.deriveFromKey(1U, 64, "KDF test", master).hex(),
        )
        assertEquals("a529216624ef9161e4cf117272aafff2", Kdf.deriveFromKey(16U, 16, "KDF test", master).hex())
        assertEquals(
            "154b291f11196737f8b7f491e4ca11764e0227d34f94295408a869f007aa8618",
            Kdf.deriveFromKey(32U, 32, "KDF test", master).hex(),
        )
    }

    /** ARCH 付録 A.2 の用途(ctx "GKXwrap1" id=1 / "GKXauth1" id=2)。libsodium 1.0.18 C 参照実装の値(master=00..1f)。 */
    @Test
    fun kdf_gkxContexts_matchReference() {
        val master = UByteArray(32) { it.toUByte() }
        assertEquals("66fba7efadcf5770992d4f553aa4e962608389fe23f0da42a7e2eca9bed8602f", Kdf.deriveFromKey(1U, 32, "GKXwrap1", master).hex())
        assertEquals("044f5a4858f1e4b24c5381333bfa27a98b0ec3eb1cfe4c1d40f77a86431434ad", Kdf.deriveFromKey(2U, 32, "GKXauth1", master).hex())
    }

    // ---------------------------------------------------------------- 3. crypto_generichash (BLAKE2b)

    /**
     * RFC 7693 付録 A: BLAKE2b-512("abc")。https://www.rfc-editor.org/rfc/rfc7693#appendix-A
     */
    @Test
    fun generichash_rfc7693_abc512() {
        assertEquals(
            "ba80a53f981c4d0d6a2797b69f12f6e94c212f14685ac4b74b12bb6fdbffa2d17d87c5392aab792dc252d5de4533cc9518d38aa8dbf1925ab92386edd4009923",
            GenericHash.genericHash("abc".encodeToUByteArray(), 64).hex(),
        )
    }

    /**
     * BLAKE2 公式 KAT(blake2b-kat.txt)の先頭行: key=00..3f(64B)、in=空、out=64B。
     * https://github.com/BLAKE2/BLAKE2/blob/master/testvectors/blake2b-kat.txt
     * (Python hashlib の blake2b でも同値を確認済み)
     */
    @Test
    fun generichash_blake2Kat_keyedEmpty() {
        val key = UByteArray(64) { it.toUByte() }
        assertEquals(
            "10ebb67700b1868efb4417987acf4690ae9d972fb7a590c2f02871799aaa4786b5e996e8f0f4eb981fc214b005f42d2ff4233499391653df7aefcbc13fc51568",
            GenericHash.genericHash(UByteArray(0), 64, key).hex(),
        )
    }

    /**
     * ARCH 付録 A.2 の形(BLAKE2b-256、鍵付き / 鍵なし)。libsodium 1.0.18 C 参照実装と Python hashlib の双方で一致を確認した値。
     * 鍵なし "abc" の 256 ビット出力: bddd813c...(BLAKE2b-256("abc"))。
     */
    @Test
    fun generichash_a2Shapes() {
        assertEquals(
            "bddd813c634239723171ef3fee98579b94964e3bb1cb3e427262c8c068d52319",
            GenericHash.genericHash("abc".encodeToUByteArray(), 32).hex(),
        )
        val key = UByteArray(32) { it.toUByte() }
        assertEquals(
            "81b6e048aface8dab94ea1ddc3f6492cc313858cc3e16ce0186a7f5ddf615d0f",
            GenericHash.genericHash("GKX-AK-v1abc".encodeToUByteArray(), 32, key).hex(),
        )
    }

    // ---------------------------------------------------------------- 4. XChaCha20-Poly1305 (IETF)

    /**
     * draft-irtf-cfrg-xchacha 付録 A.3.1(AEAD_XCHACHA20_POLY1305 のテストベクタ)。
     * https://datatracker.ietf.org/doc/html/draft-irtf-cfrg-xchacha-03#appendix-A.3.1
     */
    @Test
    fun xchacha_draftA31() {
        val pt = "Ladies and Gentlemen of the class of '99: If I could offer you only one tip for the future, sunscreen would be it."
            .encodeToUByteArray()
        val aad = hex("50515253c0c1c2c3c4c5c6c7")
        val key = hex("808182838485868788898a8b8c8d8e8f909192939495969798999a9b9c9d9e9f")
        val nonce = hex("404142434445464748494a4b4c4d4e4f5051525354555657")
        val expected = hex(
            "bd6d179d3e83d43b9576579493c0e939572a1700252bfaccbed2902c21396cbb731c7f1b0b4aa6440bf3a82f4eda7e39" +
                "ae64c6708c54c216cb96b72e1213b4522f8c9ba40db5d945b11b69b982c1bb9e3f3fac2bc369488f76b2383565d3fff9" +
                "21f9664c97637da9768812f615c68b13b52e" + "c0875924c1c7987947deafd8780acf49",
        )
        val ct = Aead.xChaCha20Poly1305IetfEncrypt(pt, aad, nonce, key)
        assertContentEquals(expected, ct)
        assertContentEquals(pt, Aead.xChaCha20Poly1305IetfDecrypt(ct, aad, nonce, key))
        // 改ざん(暗号文 1 バイト / AAD 違い)は例外
        val bad = ct.copyOf().also { it[0] = (it[0].toInt() xor 1).toUByte() }
        assertFailsWith<AeadCorrupedOrTamperedDataException> { Aead.xChaCha20Poly1305IetfDecrypt(bad, aad, nonce, key) }
        assertFailsWith<AeadCorrupedOrTamperedDataException> { Aead.xChaCha20Poly1305IetfDecrypt(ct, hex("00"), nonce, key) }
    }

    // ---------------------------------------------------------------- 5. crypto_box_seal + X25519

    /**
     * RFC 7748 §5.2(1 つ目の X25519 ベクタ)と §6.1(Alice/Bob の鍵交換)。
     * https://www.rfc-editor.org/rfc/rfc7748#section-5.2 / #section-6.1
     */
    @Test
    fun x25519_rfc7748() {
        assertEquals(
            "c3da55379de9c6908e94ea4df28d084f32eccf03491c71f754b4075577a28552",
            ScalarMultiplication.scalarMultiplication(
                hex("a546e36bf0527c9d3b16154b82465edd62144c0ac1fc5a18506a2244ba449ac4"),
                hex("e6db6867583030db3594c1a424b15f7c726624ec26b3353b10a903a6d0ab1c4c"),
            ).hex(),
        )
        val a = hex("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
        val b = hex("5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb")
        val aPub = ScalarMultiplication.scalarMultiplicationBase(a)
        val bPub = ScalarMultiplication.scalarMultiplicationBase(b)
        assertEquals("8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a", aPub.hex())
        assertEquals("de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f", bPub.hex())
        val shared = "4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742"
        assertEquals(shared, ScalarMultiplication.scalarMultiplication(a, bPub).hex())
        assertEquals(shared, ScalarMultiplication.scalarMultiplication(b, aPub).hex())
    }

    /** crypto_box_seal の往復(ランダム)。受信者以外の鍵では開けないこと、改ざんで失敗することも確認。 */
    @Test
    fun boxSeal_roundTrip() {
        val kp = Box.keypair()
        val msg = "vault key 32 bytes ........".encodeToUByteArray()
        val sealed = Box.seal(msg, kp.publicKey)
        assertEquals(msg.size + 48, sealed.size)
        assertContentEquals(msg, Box.sealOpen(sealed, kp.publicKey, kp.secretKey))
        val other = Box.keypair()
        assertFailsWith<Exception> { Box.sealOpen(sealed, other.publicKey, other.secretKey) }
        val bad = sealed.copyOf().also { it[sealed.size - 1] = (it[sealed.size - 1].toInt() xor 1).toUByte() }
        assertFailsWith<Exception> { Box.sealOpen(bad, kp.publicKey, kp.secretKey) }
    }

    /**
     * 外部(libsodium 1.0.18 の C 参照実装、Docker 上)が固定鍵ペアで作った封筒を開ける。
     * 鍵ペアは crypto_box_seed_keypair(seed=00..1f)。ionspin の Box.seedKeypair が同じ鍵を出すことも確認する。
     * 参照: https://doc.libsodium.org/public-key_cryptography/sealed_boxes
     */
    @Test
    fun boxSeal_opensExternalEnvelope() {
        val seed = UByteArray(32) { it.toUByte() }
        val kp = Box.seedKeypair(seed)
        assertEquals("4701d08488451f545a409fb58ae3e58581ca40ac3f7f114698cd71deac73ca01", kp.publicKey.hex())
        assertEquals("3d94eea49c580aef816935762be049559d6d1440dede12e6a125f1841fff8e6f", kp.secretKey.hex())
        val envelope = hex(
            "510ed49e5a0c2f510ddc6806b266d89fe47a9d07cc85f7f1c84b48e00dd70e11557468c1c672609c22925c9fb484c153c1c3ac5107ef3797d8921e6eb65aea8733c9866dffbbb4d3fa6b9bfc6a170b202fa52b79c684d1ea2577",
        )
        val opened = Box.sealOpen(envelope, kp.publicKey, kp.secretKey)
        assertEquals("GilKaxa sealed box fixture: vault key wrap", opened.asByteArray().decodeToString())
    }

    // ---------------------------------------------------------------- 6. Ed25519 (crypto_sign)

    /**
     * RFC 8032 §7.1 TEST 1(空メッセージ)/ TEST 2(1 バイト 0x72)。署名は決定的なので完全一致を見る。
     * https://www.rfc-editor.org/rfc/rfc8032#section-7.1
     */
    @Test
    fun ed25519_rfc8032() {
        val cases = listOf(
            Triple("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60" to "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a", "",
                "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e065224901555fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b"),
            Triple("4ccd089b28ff96da9db6c346ec114e0f5b8a319f35aba624da8cf6ed4fb8a6fb" to "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c", "72",
                "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00"),
        )
        for ((keys, msgHex, sigHex) in cases) {
            val kp = Signature.seedKeypair(hex(keys.first))
            assertEquals(keys.second, kp.publicKey.hex())
            val msg = hex(msgHex)
            val sig = Signature.detached(msg, kp.secretKey)
            assertEquals(sigHex, sig.hex())
            Signature.verifyDetached(sig, msg, kp.publicKey)
            // sign(署名+メッセージ)形式も同じ署名を先頭に持つ
            val signed = Signature.sign(msg, kp.secretKey)
            assertEquals(sigHex, signed.copyOfRange(0, 64).hex())
            assertContentEquals(msg, Signature.open(signed, kp.publicKey))
            // 改ざん
            val tampered = msg + ubyteArrayOf(1U)
            assertFailsWith<InvalidSignatureException> { Signature.verifyDetached(sig, tampered, kp.publicKey) }
        }
    }

    // ---------------------------------------------------------------- メモリゼロ化 / パディング(付録 A.1 の周辺 API)

    @Test
    fun memzeroAndPad() {
        val k = UByteArray(32) { 0xFFU }
        LibsodiumUtil.memzero(k)
        assertTrue(k.all { it == 0.toUByte() }, "memzero が配列をゼロにしない")
        val padded = LibsodiumUtil.pad("hello".encodeToUByteArray(), 32)
        assertEquals(32, padded.size)
        assertContentEquals("hello".encodeToUByteArray(), LibsodiumUtil.unpad(padded, 32))
    }
}
