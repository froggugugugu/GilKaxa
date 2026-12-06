package gkx.crypto

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** TOTP / HOTP のベクタ `totp`(RFC 6238 付録 B・RFC 4226 付録 D を含む)を OS の HMAC で通す(JVM と iOS)。 */
class OtpVectorsTest {
    @Test
    fun totpVectors() {
        var rfc = 0
        val list = vectors(VectorFiles.totp)
        for (v in list) {
            val i = v["input"]
            val e = v["expected"]
            val id = v["id"].str
            val alg = OtpAlgorithm.fromWire(i["algorithm"].str) ?: error("$id: algorithm")
            val secret = i["secret_hex"].bytes
            val period = i["period"].long.toInt()
            val digits = i["digits"].long.toInt()
            assertEquals(e["code"].str, Otp.totp(alg, secret, i["unix_time"].long, period, digits), id)
            assertEquals(e["code"].str, Otp.hotp(alg, secret, e["counter"].long, digits), "$id: HOTP")
            assertEquals(i["secret_hex"].str, secret.hex(), "$id: 鍵を書き換えない")
            if (id.startsWith("rfc")) rfc++
        }
        assertEquals(28, rfc)
        assertEquals(35, list.size)
    }

    @Test
    fun algorithmNames() {
        assertEquals(OtpAlgorithm.SHA256, OtpAlgorithm.fromWire("sha256"))
        assertEquals(OtpAlgorithm.SHA512, OtpAlgorithm.fromWire("SHA512"))
        assertEquals(OtpAlgorithm.SHA1, OtpAlgorithm.DEFAULT)
        assertNull(OtpAlgorithm.fromWire("MD5"))
        assertNull(OtpAlgorithm.fromWire(""))
    }

    @Test
    fun rejectsBadArguments() {
        val k = ByteArray(20) { 1 }
        assertFailsWith<IllegalArgumentException> { Otp.hotp(OtpAlgorithm.SHA1, ByteArray(0), 0, 6) }
        assertFailsWith<IllegalArgumentException> { Otp.hotp(OtpAlgorithm.SHA1, k, -1, 6) }
        assertFailsWith<IllegalArgumentException> { Otp.hotp(OtpAlgorithm.SHA1, k, 0, 5) }
        assertFailsWith<IllegalArgumentException> { Otp.hotp(OtpAlgorithm.SHA1, k, 0, 9) }
        assertFailsWith<IllegalArgumentException> { Otp.totp(OtpAlgorithm.SHA1, k, 0, 0, 6) }
        assertFailsWith<IllegalArgumentException> { Otp.totp(OtpAlgorithm.SHA1, k, -1, 30, 6) }
    }
}
