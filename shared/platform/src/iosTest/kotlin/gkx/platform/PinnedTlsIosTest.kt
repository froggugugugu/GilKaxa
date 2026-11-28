package gkx.platform

import io.ktor.client.request.get
import kotlinx.coroutines.runBlocking
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalEncodingApi::class)
class PinnedTlsIosTest {
    // keytool で作った P-256 の自己署名証明書(DER)。期待値は openssl(x509 -pubkey → pkey -outform der → sha256 → base64)で独立に求めた。
    private val certDerB64 = "MIIBPjCB5aADAgECAghJEZFYLYu+YDAKBggqhkjOPQQDAzAUMRIwEAYDVQQDEwlsb2NhbGhvc3QwHhcNMjYxMTI4MDgzODQ4WhcNMjYxMTMwMDgzODQ4WjAUMRIwEAYDVQQDEwlsb2NhbGhvc3QwWTATBgcqhkjOPQIBBggqhkjOPQMBBwNCAAR1mkI4RxDL0N3zMhn3j2QihC5fA0b17zVvuYbjJDWQGTbxdgbOHDStc9HHDZp/VXJODuJC9uZiLx/3OVN1X3SZoyEwHzAdBgNVHQ4EFgQUsvQrWcWU6abiOqKSXqE1cZmRXZcwCgYIKoZIzj0EAwMDSAAwRQIhANm488HxGa0XP5AR0DEUg6ueLVmxeEhVtpHyV1RKDULFAiBENaWtX22hwk8VAw4FuuFYkPdSf8O0PityCoXakXdGAA=="
    private val expected = "E7wYD0RyXZ1I2Jc22t/RmCWJtJzJr08D6ijsAT2WNKw="

    @Test
    fun spkiFingerprintMatchesOpenSslDefinition() {
        assertEquals(expected, spkiFingerprintFromCertificateDer(Base64.decode(certDerB64), TestSha256))
    }

    @Test
    fun garbageCertificateHasNoFingerprint() {
        assertNull(spkiFingerprintFromCertificateDer(byteArrayOf(1, 2, 3), TestSha256))
    }

    @Test
    fun pinnedHookIsAcceptedByDarwinEngineAndConnectionFailureIsNotAPinFailure() = runBlocking {
        val pin = PinnedTls(expected, TestSha256)
        val client = createHttpClient(HttpEngineOptions(tlsHook = pin.hook, connectTimeoutMillis = 3_000, requestTimeoutMillis = 5_000))
        try {
            val failure = runCatching { client.get("https://127.0.0.1:1/") }.exceptionOrNull()
            assertNotNull(failure)
            assertFalse(pin.isPinFailure(failure), "接続できないだけなら指紋不一致ではない")
        } finally {
            client.close()
        }
        assertTrue(true)
    }
}
