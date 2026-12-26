package gkx.domain

import gkx.crypto.OtpAlgorithm
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TotpTest {
    // RFC 6238 付録 B の秘密("12345678901234567890")の Base32
    private val rfcSecret = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ"

    @Test
    fun parsesDefaultsAndGeneratesRfcCode() {
        val c = assertNotNull(TotpUri.parse("otpauth://totp/Example:alice@example.com?secret=$rfcSecret&issuer=Example"))
        assertEquals(OtpAlgorithm.DEFAULT, c.algorithm)
        assertEquals(6, c.digits)
        assertEquals(30, c.periodSeconds)
        assertContentEquals("12345678901234567890".encodeToByteArray(), c.secret)
        // RFC 6238 付録 B の 8 桁 94287082 の下 6 桁
        assertEquals("287082", c.code(59))
        assertEquals(1, c.secondsRemaining(59))
        assertEquals(30, c.secondsRemaining(60))
        assertEquals("TotpConfig(<redacted>)", c.toString())
    }

    @Test
    fun parsesExplicitParameters() {
        val c = assertNotNull(TotpUri.parse("OTPAUTH://TOTP/x?digits=8&period=30&algorithm=${OtpAlgorithm.DEFAULT.wire.lowercase()}&secret=$rfcSecret"))
        assertEquals("94287082", c.code(59))
        assertEquals("07081804", c.code(1111111109))
        val s256 = assertNotNull(TotpUri.parse("otpauth://totp/x?secret=GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQGEZA&algorithm=SHA256&digits=8"))
        assertEquals("46119246", s256.code(59))
        assertEquals(60, assertNotNull(TotpUri.parse("otpauth://totp/?secret=$rfcSecret&period=60")).periodSeconds)
    }

    @Test
    fun secretSpellingVariants() {
        val expected = "12345678901234567890".encodeToByteArray()
        for (s in listOf(rfcSecret.lowercase(), "GEZD GNBV GY3T QOJQ GEZD GNBV GY3T QOJQ".replace(" ", "%20"), "$rfcSecret%3D%3D", "GEZDGNBV-GY3TQOJQ-GEZDGNBV-GY3TQOJQ")) {
            assertContentEquals(expected, assertNotNull(TotpUri.parse("otpauth://totp/x?secret=$s"), s).secret, s)
        }
    }

    @Test
    fun rejectsMalformedWithoutThrowing() {
        val bad = listOf(
            "", "otpauth://", "otpauth://totp/x", "otpauth://totp/x?", "otpauth://totp/x?secret=",
            "otpauth://hotp/x?secret=$rfcSecret&counter=1", // カウンター式は対象外
            "https://example.com/?secret=$rfcSecret",
            "otpauth://totp/x?secret=$rfcSecret&secret=$rfcSecret", // 同じ項目が 2 回
            "otpauth://totp/x?secret=GEZDGNBV1", // Base32 に無い文字
            "otpauth://totp/x?secret=$rfcSecret&digits=5", "otpauth://totp/x?secret=$rfcSecret&digits=9",
            "otpauth://totp/x?secret=$rfcSecret&digits=six", "otpauth://totp/x?secret=$rfcSecret&digits=",
            "otpauth://totp/x?secret=$rfcSecret&period=0", "otpauth://totp/x?secret=$rfcSecret&period=3601",
            "otpauth://totp/x?secret=$rfcSecret&period=99999999999",
            "otpauth://totp/x?secret=$rfcSecret&algorithm=SHA3",
            "otpauth://totp/x?secret=$rfcSecret&issuer=%", "otpauth://totp/x?secret=$rfcSecret&issuer=%4", "otpauth://totp/x?secret=$rfcSecret&issuer=%zz",
            "otpauth://totp/x?secret=$rfcSecret&issuer=%ff", // UTF-8 として不正
            "otpauth://totp/x?secret=$rfcSecret&noequals",
            "otpauth://totp/x?secret=" + "A".repeat(5000),
        )
        for (u in bad) assertNull(TotpUri.parse(u), u)
        // 端数のビットが 0 でない(8 文字に満たない最後の塊)
        assertNull(TotpUri.base32Decode("GEZDGNBVGY3TQOJQB"))
        assertNull(TotpUri.base32Decode("GH"))
        assertNotNull(TotpUri.base32Decode("GE"))
        assertNull(TotpUri.base32Decode("A".repeat(TotpUri.MAX_SECRET_BYTES * 8 / 5 + 8)))
    }

    @Test
    fun base32RoundTrip() {
        for (n in 1..40) {
            val b = ByteArray(n) { (it * 37 + n).toByte() }
            assertContentEquals(b, TotpUri.base32Decode(TotpUri.base32Encode(b)), "n=$n")
        }
    }

    @Test
    fun normalizeAcceptsUriOrBareSecret() {
        val uri = "otpauth://totp/Example:alice?secret=$rfcSecret&digits=8"
        assertEquals(uri, TotpUri.normalize("  $uri\n"))
        val bare = assertNotNull(TotpUri.normalize("gezd gnbv gy3t qojq gezd gnbv gy3t qojq"))
        assertEquals("otpauth://totp/?secret=$rfcSecret", bare)
        assertEquals("287082", assertNotNull(TotpUri.parse(bare)).code(59))
        assertNull(TotpUri.normalize("not base32 !"))
        assertNull(TotpUri.normalize("otpauth://totp/x?secret="))
        assertNull(TotpUri.normalize(""))
    }

    @Test
    fun loginCarriesTotpThroughSchema() {
        val uri = "otpauth://totp/x?secret=$rfcSecret"
        val item = LoginItem("n", "u", "p", totp = uri)
        val json = ItemSchema.encode(item).decodeToString()
        assertEquals("""{"type":"login","name":"n","username":"u","password":"p","totp":"$uri"}""", json)
        assertEquals(item, ItemSchema.decode(json.encodeToByteArray(), 1))
        // 無い / null は「無し」、文字列以外・読めない URI は不正
        assertEquals(LoginItem("n", "u", "p"), ItemSchema.decode("""{"type":"login","name":"n","username":"u","password":"p","totp":null}""".encodeToByteArray(), 1))
        assertNull(ItemSchema.decode("""{"type":"login","name":"n","username":"u","password":"p","totp":1}""".encodeToByteArray(), 1))
        assertNull(ItemSchema.decode("""{"type":"login","name":"n","username":"u","password":"p","totp":"otpauth://totp/x"}""".encodeToByteArray(), 1))
        assertTrue(ItemSchema.validate(LoginItem("n", "u", "p", totp = "x")).any { it.startsWith("totp ") })
        // 表示は伏せ字(設定の URI は秘密)
        val shown = ItemDisplay.fields(item, revealSecrets = false).single { it.label == "totp" }
        assertTrue(shown.isSecret)
        assertFalse(shown.text.contains(rfcSecret))
    }
}
