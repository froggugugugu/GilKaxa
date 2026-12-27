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
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** ローカルの自己署名 HTTPS サーバーに対し、実エンジン(OkHttp)で HTTPS リクエストを出す。外部ネットワーク不使用。 */
class HttpsLocalServerTest {
    private lateinit var server: HttpsServer
    private lateinit var dir: File

    @BeforeTest
    fun setUp() {
        dir = File.createTempFile("gkx-tls", "").also { it.delete(); it.mkdirs() }
        val ks = File(dir, "server.p12")
        val proc = ProcessBuilder(
            File(System.getProperty("java.home"), "bin/keytool").absolutePath,
            "-genkeypair", "-alias", "s", "-keyalg", "EC", "-groupname", "secp256r1",
            "-dname", "CN=localhost", "-ext", "SAN=dns:localhost,ip:127.0.0.1",
            "-validity", "2", "-storetype", "PKCS12", "-keystore", ks.absolutePath, "-storepass", "changeit",
        ).redirectErrorStream(true).start()
        val out = proc.inputStream.readBytes().decodeToString()
        check(proc.waitFor(60, TimeUnit.SECONDS) && proc.exitValue() == 0) { "keytool failed: $out" }

        val store = KeyStore.getInstance("PKCS12").apply { ks.inputStream().use { load(it, "changeit".toCharArray()) } }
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

    private val trustAll = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    @Test
    fun httpsRequestSucceedsThroughTlsHook() = runBlocking {
        var hookCalled = false
        val hook = OkHttpEngineHook { builder ->
            hookCalled = true
            val ctx = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trustAll), null) }
            builder.sslSocketFactory(ctx.socketFactory, trustAll)
            builder.hostnameVerifier { _, _ -> true }
        }
        val client = createHttpClient(HttpEngineOptions(tlsHook = hook))
        try {
            val res = client.get(url())
            assertEquals(HttpStatusCode.OK, res.status)
            assertEquals("pong", res.bodyAsText())
            assertTrue(hookCalled, "TLS フックがエンジン設定で呼ばれること")
        } finally {
            client.close()
        }
    }

    @Test
    fun selfSignedCertificateIsRejectedWithoutHook() = runBlocking {
        val client = createHttpClient()
        try {
            val failure = runCatching { client.get(url()) }.exceptionOrNull()
            assertTrue(failure != null, "システム CA に無い証明書は拒否されること")
        } finally {
            client.close()
        }
    }
}
