package gkx.sync

import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import gkx.platform.HttpEngineOptions
import gkx.platform.ManualClock
import gkx.platform.PinnedTls
import gkx.platform.createHttpClient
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

/** 実エンジン(OkHttp)+ `PinnedTls` + `KtorTransport` + `ApiClient` を、ローカルの自己署名 HTTPS サーバーへ通す。外部ネットワーク不使用。 */
class PinnedApiClientTest {
    private lateinit var server: HttpsServer
    private lateinit var dir: File
    private lateinit var fingerprint: String
    private val seen = ArrayList<Map<String, String>>()

    @BeforeTest
    fun setUp() {
        dir = File.createTempFile("gkx-sync-tls", "").also { it.delete(); it.mkdirs() }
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
            createContext("/v1/hello") { ex ->
                val body = """{"proto":1,"min_proto":1,"server_id":"$SERVER_ID","server_version":"0.1.0","restore_epoch":0,"restore_id":"$RID0","restore_declared":false}""".toByteArray()
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            createContext("/v1/sync") { ex ->
                seen += ex.requestHeaders.entries.associate { it.key.lowercase() to it.value.joinToString(",") } + ("uri" to ex.requestURI.toString())
                val body = """{"changes":[],"cursor":0,"has_more":false,"head_seq":0,"restore_epoch":0,"restore_id":"$RID0","restore_declared":false,"members":[]}""".toByteArray()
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

    private fun apiFor(pin: PinnedTls, httpClientOut: MutableList<io.ktor.client.HttpClient>): ApiClient {
        val client = createHttpClient(HttpEngineOptions(tlsHook = pin.hook))
        httpClientOut += client
        return ApiClient(
            KtorTransport(client, "https://127.0.0.1:${server.address.port}"),
            RecordingSigner("dev-1"), CountingNonces(), ManualClock(1_800_000_000_000),
            isPinFailure = pin::isPinFailure,
        )
    }

    @Test
    fun matchingFingerprintWorksEndToEndAndSendsSignedHeaders() = runBlocking {
        val clients = ArrayList<io.ktor.client.HttpClient>()
        try {
            val api = apiFor(PinnedTls(fingerprint, TestSha256), clients)
            assertEquals(HelloInfo(1, 1, SERVER_ID, "0.1.0", 0, RID0, false), (api.hello() as ApiResult.Ok).value)
            assertIs<ApiResult.Ok<SyncPage>>(api.sync(0, 10))
            val h = seen.single()
            assertEquals("/v1/sync?since=0&limit=10", h["uri"], "署名したパス+クエリがそのまま送られる")
            assertEquals("1", h["x-gk-proto"])
            assertEquals("dev-1", h["x-gk-device"])
            assertEquals("1800000000", h["x-gk-ts"])
        } finally {
            clients.forEach { it.close() }
        }
    }

    @Test
    fun differentFingerprintGivesTlsPinMismatchErrorKind() = runBlocking {
        val clients = ArrayList<io.ktor.client.HttpClient>()
        try {
            val wrong = "A".repeat(43) + "="
            val api = apiFor(PinnedTls(wrong, TestSha256), clients)
            assertEquals(ApiError.TlsPinMismatch, (api.hello() as ApiResult.Failure).error)
            // 同期エンジン経由でも同じ種別が状態になる
            val engine = SyncEngine(api, MemoryStore(), ManualClock(0), FakeRebaser, TestGuard)
            assertEquals(SyncStatus.TlsPinMismatch, engine.syncOnce().status)
            assertEquals(0, seen.size, "固定に失敗した接続ではリクエストが届かない")
        } finally {
            clients.forEach { it.close() }
        }
    }
}
