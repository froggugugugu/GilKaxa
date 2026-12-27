package gkx.crypto

import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.measureTime

/**
 * S-1b: 自前ビルドの libsodium 1.0.22(JVM = JNA / iOS = cinterop)を、S-1(ionspin)と同じ公式ベクタで照合する。
 * commonTest なので JVM と iosSimulatorArm64 で同一コード。ベクタの出典は各テストの KDoc。
 * 参照値(C 参照実装 libsodium 1.0.18 / Python hashlib で生成した値)は S-1 のテストからそのまま移した。
 */
class SodiumVectorTest {
    private fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    private fun ByteArray.hex(): String = joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
    private fun ascii(s: String) = s.encodeToByteArray()
    private fun seq(n: Int, start: Int = 0) = ByteArray(n) { (it + start).toByte() }

    @BeforeTest
    fun init() = Sodium.init()

    // ---------------------------------------------------------------- 1. Argon2id (crypto_pwhash)

    /**
     * libsodium test/default/pwhash_argon2id.c の tv3(`crypto_pwhash_str_verify`)の [2] [4] [5]。.exp で一致が期待される行。
     * https://github.com/jedisct1/libsodium/blob/1.0.22-RELEASE/test/default/pwhash_argon2id.c
     */
    @Test
    fun argon2id_strVerifyVectors() {
        assertTrue(Sodium.pwhashStrVerify("\$argon2id\$v=19\$m=4882,t=2,p=1\$bA81arsiXysd3WbTRzmEOw\$Nm8QBM+7RH1DXo9rvp5cwKEOOOfD2g6JuxlXihoNcpE", ByteArray(0)), "tv3[2]")
        assertTrue(
            Sodium.pwhashStrVerify(
                "\$argon2id\$v=19\$m=4096,t=19,p=1\$PkEgMTYtYnl0ZXMgc2FsdA\$ltB/ue1kPtBMBGfsysMpPigE6hiNEKZ9vs8vLNVDQGA",
                ascii("^T5H\$JYt39n%K*j:W]!1s?vg!:jGi]Ax?..l7[p0v:1jHTpla9;]bUN;?bWyCbtqg "),
            ),
            "tv3[4]",
        )
        assertTrue(
            Sodium.pwhashStrVerify(
                "\$argon2id\$v=19\$m=4096,t=1,p=3\$PkEgcHJldHR5IGxvbmcgc2FsdA\$HUqx5Z1b/ZypnUrvvJ5UC2Q+T6Q1WwASK/Kr9dRbGA0",
                ascii("K3S=KyH#)36_?]LxeR8QNKw6X=gFbxai\$C%29V*"),
            ),
            "tv3[5]",
        )
        assertFalse(Sodium.pwhashStrVerify("\$argon2id\$v=19\$m=4882,t=2,p=1\$bA81arsiXysd3WbTRzmEOw\$Nm8QBM+7RH1DXo9rvp5cwKEOOOfD2g6JuxlXihoNcpE", ascii("x")))
    }

    private class PwCase(val name: String, val pwHex: String, val saltHex: String, val outLen: Int, val ops: ULong, val mem: Long, val expected: String?)

    /**
     * libsodium test/default/pwhash_argon2id.c の tv / tv2(パスワードは任意バイト列の hex、UTF-8 ではない)。
     * 期待値は同ディレクトリ pwhash_argon2id.exp(1.0.22-RELEASE)。tv[3] は outlen=5(最小 16 未満)で libsodium が失敗する想定(.exp の "[tv] pwhash failure ... [3]")。
     * salt は C 側が crypto_pwhash_SALTBYTES(16B)の配列へ hex2bin するため先頭 16B。passwd は C と同じ raw バイト列で渡す。
     */
    @Test
    fun argon2id_libsodiumRawVectors_tvAndTv2() {
        val cases = listOf(
        PwCase("tv[0]", "a347ae92bce9f80f6f595a4480fc9c2fe7e7d7148d371e9487d75f5c23008ffae065577a928febd9b1973a5a95073acdbeb6a030cfc0d79caa2dc5cd011cef02c08da232d76d52dfbca38ca8dcbd665b17d1665f7cf5fe59772ec909733b24de97d6f58d220b20c60d7c07ec1fd93c52c31020300c6c1facd77937a597c7a6", "5541fbc995d5c197ba290346d2c559de", 155, 5UL, 7256678L, "18acec5d6507739f203d1f5d9f1d862f7c2cdac4f19d2bdff64487e60d969e3ced615337b9eec6ac4461c6ca07f0939741e57c24d0005c7ea171a0ee1e7348249d135b38f222e4dad7b9a033ed83f5ca27277393e316582033c74affe2566a2bea47f91f0fd9fe49ece7e1f79f3ad6e9b23e0277c8ecc4b313225748dd2a80f5679534a0700e246a79a49b3f74eb89ec6205fe1eeb941c73b1fcf1"),
        PwCase("tv[1]", "e125cee61c8cb7778d9e5ad0a6f5d978ce9f84de213a8556d9ffe202020ab4a6ed9074a4eb3416f9b168f137510f3a30b70b96cbfa219ff99f6c6eaffb15c06b60e00cc2890277f0fd3c622115772f7048adaebed86e", "f1192dd5dc2368b9cd421338b2243345", 250, 4UL, 7849083L, "26bab5f101560e48c711da4f05e81f5a3802b7a93d5155b9cab153069cc42b8e9f910bfead747652a0708d70e4de0bada37218bd203a1201c36b42f9a269b675b1f30cfc36f35a3030e9c7f57dfba0d341a974c1886f708c3e8297efbfe411bb9d51375264bd7c70d57a8a56fc9de2c1c97c08776803ec2cd0140bba8e61dc0f4ad3d3d1a89b4b710af81bfe35a0eea193e18a6da0f5ec05542c9eefc4584458e1da715611ba09617384748bd43b9bf1f3a6df4ecd091d0875e08d6e2fd8a5c7ce08904b5160cd38167b76ec76ef2d310049055a564da23d4ebd2b87e421cc33c401e12d5cd8d936c9baf75ebdfb557d342d2858fc781da31860"),
        PwCase("tv[2]", "92263cbf6ac376499f68a4289d3bb59e5a22335eba63a32e6410249155b956b6a3b48d4a44906b18b897127300b375b8f834f1ceffc70880a885f47c33876717e392be57f7da3ae58da4fd1f43daa7e44bb82d3717af4319349c24cd31e46d295856b0441b6b289992a11ced1cc3bf3011604590244a3eb737ff221129215e4e4347f4915d41292b5173d196eb9add693be5319fdadc242906178bb6c0286c9b6ca6012746711f58c8c392016b2fdfc09c64f0f6b6ab7b", "3b840e20e9555e9fb031c4ba1f1747ce", 249, 3UL, 7994791L, "6eb45e668582d63788ca8f6e930ca60b045a795fca987344f9a7a135aa3b5132b50a34a3864c26581f1f56dd0bcbfafbfa92cd9bff6b24a734cfe88f854aef4bda0a7983120f44936e8ff31d29728ac08ccce6f3f916b3c63962755c23a1fa9bb4e8823fc867bfd18f28980d94bc5874423ab7f96cc0ab78d8fa21fbd00cd3a1d96a73fa439ccc3fc4eab1590677b06cc78b0f674dfb680f23022fb902022dd8620803229c6ddf79a8156ccfce48bbd76c05ab670634f206e5b2e896230baa74a856964dbd8511acb71d75a1506766a125d8ce037f1db72086ebc3bccaefbd8cd9380167c2530386544ebfbeadbe237784d102bb92a10fd242"),
        PwCase("tv[3]", "027b6d8e8c8c474e9b69c7d9ed4f9971e8e1ce2f6ba95048414c3970f0f09b70e3b6c5ae05872b3d8678705b7d381829c351a5a9c88c233569b35d6b0b809df44b6451a9c273f1150e2ef8a0b5437eb701e373474cd44b97ef0248ebce2ca0400e1b53f3d86221eca3f18eb45b702b9172440f774a82cbf1f6f525df30a6e293c873cce69bb078ed1f0d31e7f9b8062409f37f19f8550aae", "eb2a3056a09ad2d7d7f975bcd707598f", 5, 4UL, 1397645L, null),
        PwCase("tv[4]", "4a857e2ee8aa9b6056f2424e84d24a72473378906ee04a46cb05311502d5250b82ad86b83c8f20a23dbb74f6da60b0b6ecffd67134d45946ac8ebfb3064294bc097d43ced68642bfb8bbbdd0f50b30118f5e", "39d82eef32010b8b79cc5ba88ed539fb", 190, 3UL, 1432947L, "08d8cd330c57e1b4643241d05bb468ba4ee4e932cd0858816be9ef15360b27bbd06a87130ee92222be267a29b81f5ae8fe8613324cfc4832dc49387fd0602f1c57b4d0f3855db94fb7e12eb05f9a484aed4a4307abf586cd3d55c809bc081541e00b682772fb2066504ff935b8ebc551a2083882f874bc0fae68e56848ae34c91097c3bf0cca8e75c0797eef3efde3f75e005815018db3cf7c109a812264c4de69dcb22322dbbcfa447f5b00ecd1b04a7be1569c8e556adb7bba48adf81d"),
        PwCase("tv[5]", "c7b09aec680e7b42fedd7fc792e78b2f6c1bea8f4a884320b648f81e8cf515e8ba9dcfb11d43c4aae114c1734aa69ca82d44998365db9c93744fa28b63fd16000e8261cbbe083e7e2da1e5f696bde0834fe53146d7e0e35e7de9920d041f5a5621aabe02da3e2b09b405b77937efef3197bd5772e41fdb73fb5294478e45208063b5f58e089dbeb6d6342a909c1307b3fff5fe2cf4da56bdae50848f", "039c056d933b475032777edbaffac50f", 178, 3UL, 4886999L, "d6e9d6cabd42fb9ba7162fe9b8e41d59d3c7034756cb460c9affe393308bd0225ce0371f2e6c3ca32aca2002bf2d3909c6b6e7dfc4a00e850ff4f570f8f749d4bb6f0091e554be67a9095ae1eefaa1a933316cbec3c2fd4a14a5b6941bda9b7eabd821d79abde2475a53af1a8571c7ee46460be415882e0b393f48c12f740a6a72cba9773000602e13b40d3dfa6ac1d4ec43a838b7e3e165fecad4b2498389e60a3ff9f0f8f4b9fca1126e64f49501e38690"),
        PwCase("tv[6]", "b540beb016a5366524d4605156493f9874514a5aa58818cd0c6dfffaa9e90205f17b", "44071f6d181561670bda728d43fb79b4", 231, 1UL, 1631659L, "7fb72409b0987f8190c3729710e98c3f80c5a8727d425fdcde7f3644d467fe973f5b5fee683bd3fce812cb9ae5e9921a2d06c2f1905e4e839692f2b934b682f11a2fe2b90482ea5dd234863516dba6f52dc0702d324ec77d860c2e181f84472bd7104fedce071ffa93c5309494ad51623d214447a7b2b1462dc7d5d55a1f6fd5b54ce024118d86f0c6489d16545aaa87b6689dad9f2fb47fda9894f8e12b87d978b483ccd4cc5fd9595cdc7a818452f915ce2f7df95ec12b1c72e3788d473441d884f9748eb14703c21b45d82fd667b85f5b2d98c13303b3fe76285531a826b6fc0fe8e3dddecf"),
        PwCase("tv[7]", "a14975c26c088755a8b715ff2528d647cd343987fcf4aa25e7194a8417fb2b4b3f7268da9f3182b4cfb22d138b2749d673a47ecc7525dd15a0a3c66046971784bb63d7eae24cc84f2631712075a10e10a96b0e0ee67c43e01c423cb9c44e5371017e9c496956b632158da3fe12addecb88912e6759bc37f9af2f45af72c5cae3b179ffb676a697de6ebe45cd4c16d4a9d642d29ddc0186a0a48cb6cd62bfc3dd229d313b301560971e740e2cf1f99a9a090a5b283f35475057e96d7064e2e0fc81984591068d55a3b4169f22cccb0745a2689407ea1901a0a766eb99", "3d968b2752b8838431165059319f3ff8", 167, 3UL, 1784128L, "4e702bc5f891df884c6ddaa243aa846ce3c087fe930fef0f36b3c2be34164ccc295db509254743f18f947159c813bcd5dd8d94a3aec93bbe57605d1fad1aef1112687c3d4ef1cb329d21f1632f626818d766915d886e8d819e4b0b9c9307f4b6afc081e13b0cf31db382ff1bf05a16aac7af696336d75e99f82163e0f371e1d25c4add808e215697ad3f779a51a462f8bf52610af21fc69dba6b072606f2dabca7d4ae1d91d919"),
        PwCase("tv2[0]", "a347ae92bce9f80f6f595a4480fc9c2fe7e7d7148d371e9487d75f5c23008ffae065577a928febd9b1973a5a95073acdbeb6a030cfc0d79caa2dc5cd011cef02c08da232d76d52dfbca38ca8dcbd665b17d1665f7cf5fe59772ec909733b24de97d6f58d220b20c60d7c07ec1fd93c52c31020300c6c1facd77937a597c7a6", "5541fbc995d5c197ba290346d2c559de", 155, 4UL, 397645L, "20e7ba6faa2c0a4b07f3ff38e15e252a069c2c62bac3f2785d311764d73e67fd713be342ee938e6df4de6af1a89a44b8589838864457bcfe3cf0f2d329b800ab9f5810b6325588eb4e0c56f99192b2cc76dc8194dc1097fe5ed12ac4214481c03c3597131ba164a56e7187e2da565a8cd529668e9a37faa58a1701c49a14edf7a50dec4143b456cba6d14c957bb655e99ce96bc506961216ef887a"),
        PwCase("tv2[1]", "a347ae92bce9f80f6f595a4480fc9c2fe7e7d7148d371e9487d75f5c23008ffae065577a928febd9b1973a5a95073acdbeb6a030cfc0d79caa2dc5cd011cef02c08da232d76d52dfbca38ca8dcbd665b17d1665f7cf5fe59772ec909733b24de97d6f58d220b20c60d7c07ec1fd93c52c31020300c6c1facd77937a597c7a6", "5541fbc995d5c197ba290346d2c559de", 155, 3UL, 397645L, "8fb6ed1862cdd2a399e10956c60dc9b2670338ea59c3414d0443216925ba24c6e89a17f3e56c12893dcbc9bc498e8308aea9627d9c9e47912d6342b631008719edfa2db364b97e60cf47a97ad9aa3b7f139d80ddda44f1ef2af881ce027a15644218cac6cc74751469ae56be0469fbc760825882b3e8abca55daaae5753575106cf867cd69932602c63ec880ad8811d9aa4870a9e0b39fef47c92e"),
        )
        for (c in cases) {
            val out = Sodium.pwhashArgon2id(hex(c.pwHex), hex(c.saltHex), c.ops, c.mem, c.outLen)
            if (c.expected == null) assertNull(out, c.name) else assertEquals(c.expected, out?.hex(), c.name)
        }
    }

    /** 生の crypto_pwhash。libsodium 1.0.18 の C 参照実装(Docker)で生成した値。password="password"、salt=00..0f、out=32B。 */
    @Test
    fun argon2id_rawPwhash_matchesReference() {
        val out = Sodium.pwhashArgon2id(ascii("password"), seq(16), 2UL, 67108864, 32)
        assertEquals("3fde0023e9c90652edac14784971e4258e084751bce00b5965d995c639b15cff", out?.hex())
    }

    /** ARCH 付録 A.2 の目標パラメータ(ops 3 / 256 MiB)。所要時間は参考値(実機判定は S-3)。 */
    @Test
    fun argon2id_a2Params_matchesReferenceAndTiming() {
        var out: ByteArray? = null
        val runs = (1..3).map { measureTime { out = Sodium.pwhashArgon2id(ascii("password"), seq(16), 3UL, 268435456, 32) } }
        assertEquals("e66da918819597eff743fd6f8f38ec84083726c03cab1af7d5c5a9147940a209", out?.hex())
        println("[S1B-TIMING] argon2id ops=3 mem=256MiB: ${runs.joinToString { it.toString() }}")
    }

    // ---------------------------------------------------------------- 2. crypto_kdf

    /** libsodium test/default/kdf.c / kdf.exp: master_key = 00..1f、context = "KDF test"。 */
    @Test
    fun kdf_libsodiumVectors() {
        val master = seq(32); val ctx = ascii("KDF test")
        assertEquals("a0c724404728c8bb95e5433eb6a9716171144d61efb23e74b873fcbeda51d8071b5d70aae12066dfc94ce943f145aa176c055040c3dd73b0a15e36254d450614", Sodium.kdfDeriveFromKey(64, 0UL, ctx, master).hex())
        assertEquals("02507f144fa9bf19010bf7c70b235b4c2663cc00e074f929602a5e2c10a780757d2a3993d06debc378a90efdac196dd841817b977d67b786804f6d3cd585bab5", Sodium.kdfDeriveFromKey(64, 1UL, ctx, master).hex())
        assertEquals("a529216624ef9161e4cf117272aafff2", Sodium.kdfDeriveFromKey(16, 16UL, ctx, master).hex())
        assertEquals("154b291f11196737f8b7f491e4ca11764e0227d34f94295408a869f007aa8618", Sodium.kdfDeriveFromKey(32, 32UL, ctx, master).hex())
    }

    /** ARCH 付録 A.2 の用途(ctx "GKXwrap1" id=1 / "GKXauth1" id=2)。libsodium 1.0.18 C 参照実装の値(master=00..1f)。 */
    @Test
    fun kdf_gkxContexts_matchReference() {
        val master = seq(32)
        assertEquals("66fba7efadcf5770992d4f553aa4e962608389fe23f0da42a7e2eca9bed8602f", Sodium.kdfDeriveFromKey(32, 1UL, ascii("GKXwrap1"), master).hex())
        assertEquals("044f5a4858f1e4b24c5381333bfa27a98b0ec3eb1cfe4c1d40f77a86431434ad", Sodium.kdfDeriveFromKey(32, 2UL, ascii("GKXauth1"), master).hex())
    }

    // ---------------------------------------------------------------- 3. crypto_generichash (BLAKE2b)

    /** RFC 7693 付録 A: BLAKE2b-512("abc")。 */
    @Test
    fun generichash_rfc7693_abc512() {
        assertEquals("ba80a53f981c4d0d6a2797b69f12f6e94c212f14685ac4b74b12bb6fdbffa2d17d87c5392aab792dc252d5de4533cc9518d38aa8dbf1925ab92386edd4009923", Sodium.genericHash(ascii("abc"), 64).hex())
    }

    /** BLAKE2 公式 KAT(blake2b-kat.txt)先頭行: key=00..3f(64B)、in=空、out=64B。https://github.com/BLAKE2/BLAKE2/blob/master/testvectors/blake2b-kat.txt */
    @Test
    fun generichash_blake2Kat_keyedEmpty() {
        assertEquals("10ebb67700b1868efb4417987acf4690ae9d972fb7a590c2f02871799aaa4786b5e996e8f0f4eb981fc214b005f42d2ff4233499391653df7aefcbc13fc51568", Sodium.genericHash(ByteArray(0), 64, seq(64)).hex())
    }

    /** ARCH 付録 A.2 の形(BLAKE2b-256、鍵付き / 鍵なし)。C 参照実装と hashlib で一致を確認した値。 */
    @Test
    fun generichash_a2Shapes() {
        assertEquals("bddd813c634239723171ef3fee98579b94964e3bb1cb3e427262c8c068d52319", Sodium.genericHash(ascii("abc"), 32).hex())
        assertEquals("81b6e048aface8dab94ea1ddc3f6492cc313858cc3e16ce0186a7f5ddf615d0f", Sodium.genericHash(ascii("GKX-AK-v1abc"), 32, seq(32)).hex())
    }

    // ---------------------------------------------------------------- 4. XChaCha20-Poly1305 (IETF)

    /** draft-irtf-cfrg-xchacha-03 付録 A.3.1。https://datatracker.ietf.org/doc/html/draft-irtf-cfrg-xchacha-03#appendix-A.3.1 */
    @Test
    fun xchacha_draftA31() {
        val pt = ascii("Ladies and Gentlemen of the class of '99: If I could offer you only one tip for the future, sunscreen would be it.")
        val aad = hex("50515253c0c1c2c3c4c5c6c7")
        val key = hex("808182838485868788898a8b8c8d8e8f909192939495969798999a9b9c9d9e9f")
        val nonce = hex("404142434445464748494a4b4c4d4e4f5051525354555657")
        val expected = hex(
            "bd6d179d3e83d43b9576579493c0e939572a1700252bfaccbed2902c21396cbb731c7f1b0b4aa6440bf3a82f4eda7e39" +
                "ae64c6708c54c216cb96b72e1213b4522f8c9ba40db5d945b11b69b982c1bb9e3f3fac2bc369488f76b2383565d3fff9" +
                "21f9664c97637da9768812f615c68b13b52e" + "c0875924c1c7987947deafd8780acf49",
        )
        val ct = Sodium.xchachaEncrypt(pt, aad, nonce, key)
        assertContentEquals(expected, ct)
        assertContentEquals(pt, Sodium.xchachaDecrypt(ct, aad, nonce, key))
        val bad = ct.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        assertNull(Sodium.xchachaDecrypt(bad, aad, nonce, key))
        assertNull(Sodium.xchachaDecrypt(ct, hex("00"), nonce, key))
        // 空メッセージ・空 AAD(境界)
        val c0 = Sodium.xchachaEncrypt(ByteArray(0), ByteArray(0), nonce, key)
        assertEquals(16, c0.size)
        assertContentEquals(ByteArray(0), Sodium.xchachaDecrypt(c0, ByteArray(0), nonce, key))
    }

    // ---------------------------------------------------------------- 5. crypto_box_seal + X25519

    /** RFC 7748 §5.2(1 つ目)と §6.1(Alice/Bob)。 */
    @Test
    fun x25519_rfc7748() {
        assertEquals(
            "c3da55379de9c6908e94ea4df28d084f32eccf03491c71f754b4075577a28552",
            Sodium.scalarmult(hex("a546e36bf0527c9d3b16154b82465edd62144c0ac1fc5a18506a2244ba449ac4"), hex("e6db6867583030db3594c1a424b15f7c726624ec26b3353b10a903a6d0ab1c4c")).hex(),
        )
        val a = hex("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
        val b = hex("5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb")
        val aPub = Sodium.scalarmultBase(a); val bPub = Sodium.scalarmultBase(b)
        assertEquals("8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a", aPub.hex())
        assertEquals("de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f", bPub.hex())
        val shared = "4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742"
        assertEquals(shared, Sodium.scalarmult(a, bPub).hex())
        assertEquals(shared, Sodium.scalarmult(b, aPub).hex())
    }

    @Test
    fun boxSeal_roundTrip() {
        val kp = Sodium.boxKeypair()
        val msg = ascii("vault key 32 bytes ........")
        val sealed = Sodium.boxSeal(msg, kp.publicKey)
        assertEquals(msg.size + 48, sealed.size)
        assertContentEquals(msg, Sodium.boxSealOpen(sealed, kp.publicKey, kp.secretKey))
        val other = Sodium.boxKeypair()
        assertNull(Sodium.boxSealOpen(sealed, other.publicKey, other.secretKey))
        val bad = sealed.copyOf().also { it[sealed.size - 1] = (it[sealed.size - 1].toInt() xor 1).toByte() }
        assertNull(Sodium.boxSealOpen(bad, kp.publicKey, kp.secretKey))
    }

    /** libsodium 1.0.18 C 参照実装が固定鍵ペア(crypto_box_seed_keypair, seed=00..1f)で作った封筒を開ける。 */
    @Test
    fun boxSeal_opensExternalEnvelope() {
        val kp = Sodium.boxSeedKeypair(seq(32))
        assertEquals("4701d08488451f545a409fb58ae3e58581ca40ac3f7f114698cd71deac73ca01", kp.publicKey.hex())
        assertEquals("3d94eea49c580aef816935762be049559d6d1440dede12e6a125f1841fff8e6f", kp.secretKey.hex())
        val envelope = hex("510ed49e5a0c2f510ddc6806b266d89fe47a9d07cc85f7f1c84b48e00dd70e11557468c1c672609c22925c9fb484c153c1c3ac5107ef3797d8921e6eb65aea8733c9866dffbbb4d3fa6b9bfc6a170b202fa52b79c684d1ea2577")
        val opened = Sodium.boxSealOpen(envelope, kp.publicKey, kp.secretKey)
        assertNotNull(opened)
        assertEquals("GilKaxa sealed box fixture: vault key wrap", opened.decodeToString())
    }

    // ---------------------------------------------------------------- 6. Ed25519 (crypto_sign)

    /** RFC 8032 §7.1 TEST 1(空)/ TEST 2(0x72)。署名は決定的なので完全一致。 */
    @Test
    fun ed25519_rfc8032() {
        val cases = listOf(
            Triple("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60" to "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a", "",
                "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e065224901555fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b"),
            Triple("4ccd089b28ff96da9db6c346ec114e0f5b8a319f35aba624da8cf6ed4fb8a6fb" to "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c", "72",
                "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00"),
        )
        for ((keys, msgHex, sigHex) in cases) {
            val kp = Sodium.signSeedKeypair(hex(keys.first))
            assertEquals(keys.second, kp.publicKey.hex())
            val msg = hex(msgHex)
            val sig = Sodium.signDetached(msg, kp.secretKey)
            assertEquals(sigHex, sig.hex())
            assertTrue(Sodium.signVerifyDetached(sig, msg, kp.publicKey))
            val signed = Sodium.sign(msg, kp.secretKey)
            assertEquals(sigHex, signed.copyOfRange(0, 64).hex())
            assertContentEquals(msg, Sodium.signOpen(signed, kp.publicKey))
            assertFalse(Sodium.signVerifyDetached(sig, msg + byteArrayOf(1), kp.publicKey))
            assertNull(Sodium.signOpen(signed.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }, kp.publicKey))
        }
    }

    // ---------------------------------------------------------------- メモリゼロ化 / パディング

    @Test
    fun memzeroAndPad() {
        val k = ByteArray(32) { 0xFF.toByte() }
        Sodium.memzero(k)
        assertTrue(k.all { it == 0.toByte() }, "memzero が配列をゼロにしない")
        val padded = Sodium.pad(ascii("hello"), 32)
        assertEquals(32, padded.size)
        assertContentEquals(ascii("hello"), Sodium.unpad(padded, 32))
        assertEquals(64, Sodium.pad(ByteArray(32), 32).size) // 境界: ちょうどブロック長 -> 1 ブロック追加
        assertNull(Sodium.unpad(ByteArray(32), 32)) // 不正なパディング
    }

    /** パスワードを ByteArray で受け、使用後にゼロ化できる(ADR-002 の「ゼロ化できる形」)。 */
    @Test
    fun passwordByteArrayCanBeZeroedAfterUse() {
        val pw = ascii("correct horse battery staple")
        val out = Sodium.pwhashArgon2id(pw, seq(16), 2UL, 67108864, 32)
        assertNotNull(out)
        Sodium.memzero(pw)
        assertTrue(pw.all { it == 0.toByte() })
        assertEquals(32, out.size)
    }
}
