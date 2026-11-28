@file:OptIn(ExperimentalForeignApi::class, ExperimentalEncodingApi::class, kotlinx.cinterop.BetaInteropApi::class)

package gkx.platform

import io.ktor.client.request.get
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.runBlocking
import platform.CoreFoundation.CFRelease
import platform.Foundation.CFBridgingRelease
import platform.Foundation.CFBridgingRetain
import platform.Foundation.NSData
import platform.Foundation.NSURLAuthenticationMethodHTTPBasic
import platform.Foundation.NSURLAuthenticationMethodServerTrust
import platform.Foundation.create
import platform.Security.SecCertificateCreateWithData
import platform.Security.SecPolicyCreateBasicX509
import platform.Security.SecTrustCreateWithCertificates
import platform.Security.SecTrustRef
import platform.Security.SecTrustRefVar
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * iOS の SPKI 固定の照合ロジック。`handleChallenge` に渡るのと同じ型の `SecTrust` を証明書 DER から組み立てて、
 * 判定関数 [decidePin] を直接検査する(外部のサーバーも環境変数も要らない。常に走る)。
 * 実 Darwin エンジンでの接続は [PinnedTlsIosServerTest]。
 */
class PinnedTlsIosTest {
    // keytool で作った自己署名証明書(DER)。期待値は openssl(x509 -pubkey → pkey -outform der → sha256 → base64)で独立に求めた。
    private val certA = "MIIBPjCB5aADAgECAghJEZFYLYu+YDAKBggqhkjOPQQDAzAUMRIwEAYDVQQDEwlsb2NhbGhvc3QwHhcNMjYxMTI4MDgzODQ4WhcNMjYxMTMwMDgzODQ4WjAUMRIwEAYDVQQDEwlsb2NhbGhvc3QwWTATBgcqhkjOPQIBBggqhkjOPQMBBwNCAAR1mkI4RxDL0N3zMhn3j2QihC5fA0b17zVvuYbjJDWQGTbxdgbOHDStc9HHDZp/VXJODuJC9uZiLx/3OVN1X3SZoyEwHzAdBgNVHQ4EFgQUsvQrWcWU6abiOqKSXqE1cZmRXZcwCgYIKoZIzj0EAwMDSAAwRQIhANm488HxGa0XP5AR0DEUg6ueLVmxeEhVtpHyV1RKDULFAiBENaWtX22hwk8VAw4FuuFYkPdSf8O0PityCoXakXdGAA=="
    private val fpA = "E7wYD0RyXZ1I2Jc22t/RmCWJtJzJr08D6ijsAT2WNKw="

    // 別の P-256 鍵の証明書(固定した鍵と違うサーバーの代役)
    private val certB = "MIIBNzCB3qADAgECAgkAlPcqHuMhtpQwCgYIKoZIzj0EAwMwEDEOMAwGA1UEAxMFb3RoZXIwHhcNMjYxMTI4MTMwNDA3WhcNMzYxMTI1MTMwNDA3WjAQMQ4wDAYDVQQDEwVvdGhlcjBZMBMGByqGSM49AgEGCCqGSM49AwEHA0IABA6G9wsmr1hFBUAjkY7SVgSylFUrfb3d4xrhEkpUXZebC4wslRh0Ye/1RhBbU82tZBcP50oZFI5bkkK2N5fbeWujITAfMB0GA1UdDgQWBBRhlKK/wJ/2vGmvICozl32ZVWhlxDAKBggqhkjOPQQDAwNIADBFAiEAlTT1IsEmqC9u87CwTWfwKH6OGT76y34aUrTDxFdkEn8CIBxsouDKJ8x4MtGCnl1tkXCKsUa/Gar2JZzu1Co/HWHf"
    private val fpB = "7qOkvRgyBwtLDIZJ40f8ZCCYvhkEuIpf5MXyK8RfoAM="

    // RSA 2048 の証明書(P-256 以外は固定できない → 拒否)。fpRsa は openssl で求めた本物の SPKI 指紋
    private val certRsa = "MIICvzCCAaegAwIBAgIIXAIBwHypLEMwDQYJKoZIhvcNAQEMBQAwDjEMMAoGA1UEAxMDcnNhMB4XDTI2MTEyODEzMDQwOFoXDTM2MTEyNTEzMDQwOFowDjEMMAoGA1UEAxMDcnNhMIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAxg6JZ7G1hTiJ1ed6/XcUMSKQlg0wH4iZ8Bt6MQN78hAKQ0UPvd4qnChEmo7HFr+j1KapisX1TLLsDfLpS5nBCU+1Ayu73xk6bC8vfyXw2tZ6HoLczwWv1U9E+2SxdxRhi4piSzxwLMWLOcwiRcClLaAhxZ0aqOE2Ao91NJvSWlcAx8nJmCF4033KogNolUB05DZxpIs8+FLAIW9ajL5f10D15HDsqgE+paV87S+KdeWEItT62Tr0XL2R5uph+/8DMWjK1kCmGanAmFC23RbI3Qr1gcPk8uEzBMEnGBk5MZessF3wBAcVAYreiA8iv/Lr29HZtUqMvHLO8qRIOpHnwwIDAQABoyEwHzAdBgNVHQ4EFgQUflPYwXtOoGF2t5nCKwYUGlkIMpMwDQYJKoZIhvcNAQEMBQADggEBACQufrkK00gQE8lcV/NzFI3hMOTxWd9JYiozqow9CERURNlVz2EV9wH/z2263/bMPAop8btG5KTbfzjY/sDUOvbS9DHdhWSoVZiB2s9nT54o4gl3cfCcBlVSkUod+ZS14orC5cjztUPodwQWsAgDq/qb2HZ58VP6eKMgg703kPNJGzhtWQfC5cCO29j6Oc0ElLaq8TfqnbczpTi+wlhBo8dCAwjG9EbAJCeTXB5JlbclS7cnMwilmL7FVfYYCOFOCXfYMaezMTaX+ofpjhG5zVYX2LpIneAxn9CpzmAfghUczua29aWeNw9KY75vXxBBUC1FAi+IjzYvNoEQfExVvn4="
    private val fpRsa = "ucCSp278d8aHKC3w1rL3fi9Dw6k2A0wEoFFmZP17+Jo="

    private val serverTrust = NSURLAuthenticationMethodServerTrust

    /** 証明書 DER から `SecTrust` を作って [block] に渡す(`handleChallenge` の `protectionSpace.serverTrust` と同じ型)。 */
    private fun <R> withTrust(certDerB64: String, block: (SecTrustRef) -> R): R {
        val der = Base64.decode(certDerB64)
        val data = der.usePinned { NSData.create(bytes = it.addressOf(0), length = der.size.toULong()) }
        val cfData = assertNotNull(CFBridgingRetain(data))
        val cert = assertNotNull(SecCertificateCreateWithData(null, cfData.reinterpret()), "証明書を読めること")
        val policy = assertNotNull(SecPolicyCreateBasicX509())
        try {
            return memScoped {
                val out = alloc<SecTrustRefVar>()
                assertEquals(0, SecTrustCreateWithCertificates(cert, policy, out.ptr), "SecTrust を作れること")
                val trust = assertNotNull(out.value)
                try {
                    block(trust)
                } finally {
                    CFRelease(trust)
                }
            }
        } finally {
            CFRelease(policy)
            CFRelease(cert)
            CFBridgingRelease(cfData)
        }
    }

    @Test
    fun spkiFingerprintMatchesOpenSslDefinition() {
        assertEquals(fpA, spkiFingerprintFromCertificateDer(Base64.decode(certA), TestSha256))
        assertEquals(fpB, spkiFingerprintFromCertificateDer(Base64.decode(certB), TestSha256))
    }

    @Test
    fun garbageCertificateHasNoFingerprint() {
        assertNull(spkiFingerprintFromCertificateDer(byteArrayOf(1, 2, 3), TestSha256))
    }

    @Test
    fun matchingServerKeyIsAccepted() {
        assertEquals(PinDecision.ACCEPT, withTrust(certA) { decidePin(serverTrust, it, fpA, TestSha256) })
        assertEquals(PinDecision.ACCEPT, withTrust(certB) { decidePin(serverTrust, it, fpB, TestSha256) })
    }

    @Test
    fun differentServerKeyIsRejected() {
        // 固定したのは A の鍵。サーバーが B の鍵の証明書を出したら拒否する(逆も同じ)
        assertEquals(PinDecision.REJECT, withTrust(certB) { decidePin(serverTrust, it, fpA, TestSha256) })
        assertEquals(PinDecision.REJECT, withTrust(certA) { decidePin(serverTrust, it, fpB, TestSha256) })
    }

    @Test
    fun malformedOrEmptyExpectedFingerprintIsRejected() {
        for (expected in listOf("", fpA.dropLast(1), fpA.lowercase(), fpA + " ", "A".repeat(43) + "=")) {
            assertEquals(PinDecision.REJECT, withTrust(certA) { decidePin(serverTrust, it, expected, TestSha256) }, "expected=$expected")
        }
    }

    @Test
    fun nonP256ServerKeyIsRejectedEvenIfTheFingerprintWouldMatch() {
        assertEquals(PinDecision.REJECT, withTrust(certRsa) { decidePin(serverTrust, it, fpRsa, TestSha256) })
    }

    @Test
    fun missingServerTrustIsRejectedNotDelegatedToSystemCa() {
        assertEquals(PinDecision.REJECT, decidePin(serverTrust, null, fpA, TestSha256))
    }

    @Test
    fun nonServerTrustChallengeNeverAcceptsACredential() {
        assertEquals(PinDecision.NOT_SERVER_TRUST, decidePin(NSURLAuthenticationMethodHTTPBasic, null, fpA, TestSha256))
        assertEquals(PinDecision.NOT_SERVER_TRUST, withTrust(certA) { decidePin(NSURLAuthenticationMethodHTTPBasic, it, fpA, TestSha256) })
        assertEquals(PinDecision.NOT_SERVER_TRUST, decidePin(null, null, fpA, TestSha256))
    }

    @Test
    fun connectionFailureWithoutAnyVerificationIsNotAPinFailure() = runBlocking {
        val pin = PinnedTls(fpA, TestSha256)
        val client = createHttpClient(HttpEngineOptions(tlsHook = pin.hook, connectTimeoutMillis = 3_000, requestTimeoutMillis = 5_000))
        try {
            val failure = runCatching { client.get("https://127.0.0.1:1/") }.exceptionOrNull()
            assertNotNull(failure)
            assertFalse(pin.isPinFailure(failure), "接続できないだけなら指紋不一致ではない")
        } finally {
            client.close()
        }
    }
}
