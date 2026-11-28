package gkx.app.onboarding

import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import gkx.app.device.MemoryDeviceKeyVault
import gkx.crypto.Hashes
import gkx.platform.Sha256
import gkx.platform.spkiFingerprintBase64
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
import kotlin.test.assertIs

/** 実エンジン(OkHttp)+ `PinnedServerConnector` + `PinnedTls` を、ローカルの自己署名 HTTPS サーバーに通す(外部ネットワーク不使用)。 */
class PinnedEnrollTest {
    private lateinit var server: HttpsServer
    private lateinit var dir: File
    private lateinit var fingerprint: String
    private var helloCalls = 0

    @BeforeTest
    fun setUp() {
        dir = File.createTempFile("gkx-app-tls", "").also { it.delete(); it.mkdirs() }
        val ks = File(dir, "server.p12")
        val proc = ProcessBuilder(
            File(System.getProperty("java.home"), "bin/keytool").absolutePath,
            "-genkeypair", "-alias", "s", "-keyalg", "EC", "-groupname", "secp256r1",
            "-dname", "CN=localhost", "-validity", "2", "-storetype", "PKCS12", "-keystore", ks.absolutePath, "-storepass", "changeit",
        ).redirectErrorStream(true).start()
        val out = proc.inputStream.readBytes().decodeToString()
        check(proc.waitFor(60, TimeUnit.SECONDS) && proc.exitValue() == 0) { "keytool failed: $out" }
        val store = KeyStore.getInstance("PKCS12").apply { ks.inputStream().use { load(it, "changeit".toCharArray()) } }
        fingerprint = spkiFingerprintBase64(store.getCertificate("s") as X509Certificate, Sha256 { Hashes.sha256(it) })
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, "changeit".toCharArray()) }
        val ctx = SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }
        server = HttpsServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            httpsConfigurator = HttpsConfigurator(ctx)
            createContext("/v1/hello") { ex ->
                helloCalls++
                val body = """{"proto":1,"min_proto":1,"server_id":"srv-1","server_version":"0.1.0","restore_epoch":0,"restore_id":"02a042af0c45928a2d88232371451b7d","restore_declared":false}""".toByteArray()
                ex.responseHeaders.add("Content-Type", "application/json")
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

    private fun qr(fp: String) =
        "gkx://invite?fp=${urlEnc(fp)}&r=admin&sid=srv-1&t=$TOKEN&u=${urlEnc("https://127.0.0.1:${server.address.port}/")}&v=1"

    @Test
    fun matchingFingerprintConnects() = runBlocking {
        val uc = EnrollUseCase(PinnedServerConnector(), MemoryDeviceKeyVault(), kdfParams = FastKdf)
        val r = uc.connect(qr(fingerprint))
        val session = (r as OnboardingResult.Ok).value
        session.close()
        assertEquals(1, helloCalls)
    }

    @Test
    fun differentFingerprintIsAnErrorAndNoRequestReachesTheServer() = runBlocking {
        val flow = OnboardingFlow(EnrollUseCase(PinnedServerConnector(), MemoryDeviceKeyVault(), kdfParams = FastKdf))
        val r = flow.scanInvite(qr("A".repeat(43) + "="))
        assertEquals(OnboardingError.TlsPinMismatch, (r as OnboardingResult.Err).error)
        assertIs<OnboardingState.AwaitingInvite>(flow.state)
        assertEquals(0, helloCalls, "固定に失敗した接続ではリクエストが届かない")
    }
}
