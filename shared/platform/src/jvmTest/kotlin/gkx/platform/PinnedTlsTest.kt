package gkx.platform

import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** ローカルの自己署名 HTTPS サーバーに対する SPKI 固定(FR-002)。外部ネットワーク不使用。 */
class PinnedTlsTest {
    private lateinit var server: HttpsServer
    private lateinit var dir: File
    private lateinit var fingerprint: String

    @BeforeTest
    fun setUp() {
        dir = File.createTempFile("gkx-pin", "").also { it.delete(); it.mkdirs() }
        val ks = File(dir, "server.p12")
        val proc = ProcessBuilder(
            File(System.getProperty("java.home"), "bin/keytool").absolutePath,
            "-genkeypair", "-alias", "s", "-keyalg", "EC", "-groupname", "secp256r1",
            "-dname", "CN=localhost", "-validity", "2", "-storetype", "PKCS12", "-keystore", ks.absolutePath, "-storepass", "changeit",
        ).redirectErrorStream(true).start()
        val out = proc.inputStream.readBytes().decodeToString()
        check(proc.waitFor(60, TimeUnit.SECONDS) && proc.exitValue() == 0) { "keytool failed: $out" }
        val store = KeyStore.getInstance("PKCS12").apply { ks.inputStream().use { load(it, "changeit".toCharArray()) } }
        fingerprint = spkiFingerprintBase64(store.getCertificate("s") as X509Certificate, TestSha256)
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, "changeit".toCharArray()) }
        val ctx = SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }
        server = HttpsServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            httpsConfigurator = HttpsConfigurator(ctx)
            createContext("/ping") { ex ->
                val body = "pong".toByteArray()
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            start()
        }
    }

    @AfterTest
    fun tearDown() {
        server.stop(0)
        dir.deleteRecursively()
    }

    private fun url() = "https://127.0.0.1:${server.address.port}/ping"

    @Test
    fun matchingFingerprintSucceedsWithoutSystemCa() = runBlocking {
        val pin = PinnedTls(fingerprint, TestSha256)
        val client = createHttpClient(HttpEngineOptions(tlsHook = pin.hook))
        try {
            val res = client.get(url())
            assertEquals(HttpStatusCode.OK, res.status)
            assertEquals("pong", res.bodyAsText())
        } finally {
            client.close()
        }
    }

    @Test
    fun differentFingerprintFailsWithPinMismatchKind() = runBlocking {
        val other = fingerprint.replaceFirst(fingerprint[0], if (fingerprint[0] == 'A') 'B' else 'A')
        val pin = PinnedTls(other, TestSha256)
        val client = createHttpClient(HttpEngineOptions(tlsHook = pin.hook))
        try {
            val failure = runCatching { client.get(url()) }.exceptionOrNull()
            assertTrue(failure != null, "指紋が違えば接続は失敗する")
            assertTrue(pin.isPinFailure(failure), "エラー種別が指紋不一致として判別できる: $failure")
            assertFalse(pin.isPinFailure(RuntimeException("別の失敗")), "無関係な例外は指紋不一致ではない")
        } finally {
            client.close()
        }
    }

    /** 指紋の定義(SPKI DER の SHA-256 の標準 Base64、44 文字)を、openssl で独立に求めた値と照合する(固定の証明書で)。 */
    @Test
    fun fingerprintMatchesOpenSslForKnownCertificate() {
        val der = java.util.Base64.getDecoder().decode(KNOWN_CERT_DER_B64)
        val cert = java.security.cert.CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream()) as X509Certificate
        assertEquals("E7wYD0RyXZ1I2Jc22t/RmCWJtJzJr08D6ijsAT2WNKw=", spkiFingerprintBase64(cert, TestSha256))
    }

    private companion object {
        // keytool で作った P-256 自己署名証明書。期待値は `openssl x509 -pubkey | openssl pkey -pubin -outform der | openssl dgst -sha256 -binary | base64` で算出
        const val KNOWN_CERT_DER_B64 = "MIIBPjCB5aADAgECAghJEZFYLYu+YDAKBggqhkjOPQQDAzAUMRIwEAYDVQQDEwlsb2NhbGhvc3QwHhcNMjYxMTI4MDgzODQ4WhcNMjYxMTMwMDgzODQ4WjAUMRIwEAYDVQQDEwlsb2NhbGhvc3QwWTATBgcqhkjOPQIBBggqhkjOPQMBBwNCAAR1mkI4RxDL0N3zMhn3j2QihC5fA0b17zVvuYbjJDWQGTbxdgbOHDStc9HHDZp/VXJODuJC9uZiLx/3OVN1X3SZoyEwHzAdBgNVHQ4EFgQUsvQrWcWU6abiOqKSXqE1cZmRXZcwCgYIKoZIzj0EAwMDSAAwRQIhANm488HxGa0XP5AR0DEUg6ueLVmxeEhVtpHyV1RKDULFAiBENaWtX22hwk8VAw4FuuFYkPdSf8O0PityCoXakXdGAA=="
    }
}
