package gkx.sync

import gkx.platform.ManualClock
import kotlinx.coroutines.test.runTest
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalEncodingApi::class)
class ApiClientTest {
    private fun vectors(): List<Map<String, Any?>> =
        Json.parse(VectorFiles.requestSignature).obj("v")["vectors"].list("vectors").map { it.obj("vec") }

    private fun vec(id: String) = vectors().first { it["id"] == id }.obj("v")["input"].obj("input")

    /** 固定の ts / nonce でクライアントを組み、ベクタの入力どおりの署名引数・ヘッダになることを確かめる。 */
    private fun clientFor(input: Map<String, Any?>, server: Transport): Pair<ApiClient, RecordingSigner> {
        val signer = RecordingSigner(input.str("device_id"))
        val clock = ManualClock(input.long("ts") * 1000 + 250)
        val nonce = input.str("nonce_b64")
        return ApiClient(server, signer, { nonce }, clock, proto = input.long("proto").toInt()) to signer
    }

    private class Capture : Transport {
        lateinit var last: HttpRequestData
        override suspend fun send(request: HttpRequestData): HttpResponseData {
            last = request
            return HttpResponseData(200, emptyMap(), """{"changes":[],"cursor":42,"has_more":false,"head_seq":42,"members":[],"version":3,"seq":9,"created_at":5}""".encodeToByteArray())
        }
    }

    private fun assertSigned(input: Map<String, Any?>, signer: RecordingSigner, sent: HttpRequestData) {
        val c = signer.calls.single()
        assertEquals(input.str("method"), c.method)
        assertEquals(input.str("path_and_query"), c.path, "署名するパスは送信するパスそのまま")
        assertContentEquals(hex(input.str("body_hex")), c.body, "署名する本文は送信する本文そのまま")
        assertEquals(input.long("ts"), c.ts)
        assertEquals(input.str("nonce_b64"), c.nonce)
        assertEquals(input.long("proto").toInt(), c.proto)
        assertEquals(input.str("method"), sent.method)
        assertEquals(input.str("path_and_query"), sent.pathAndQuery)
        assertContentEquals(hex(input.str("body_hex")), sent.body)
        assertEquals(input.long("proto").toString(), sent.headers["X-GK-Proto"])
        assertEquals(input.str("device_id"), sent.headers["X-GK-Device"])
        assertEquals(input.long("ts").toString(), sent.headers["X-GK-Ts"])
        assertEquals(input.str("nonce_b64"), sent.headers["X-GK-Nonce"])
        assertEquals(Base64.encode(ByteArray(64) { 1 }), sent.headers["X-GK-Sig"], "署名は Base64(64 バイト)でヘッダに入る")
        assertEquals(88, sent.headers["X-GK-Sig"]!!.length)
    }

    @Test
    fun syncRequestMatchesSignatureVector() = runTest {
        val input = vec("req-get-sync-query")
        val t = Capture()
        val (api, signer) = clientFor(input, t)
        assertIs<ApiResult.Ok<SyncPage>>(api.sync(since = 42, limit = 200))
        assertSigned(input, signer, t.last)
    }

    @Test
    fun putItemRequestMatchesSignatureVector() = runTest {
        val input = vec("req-put-item-json")
        val body = Json.parse(hex(input.str("body_hex")).decodeToString()).obj("body")
        val t = Capture()
        val (api, signer) = clientFor(input, t)
        val path = input.str("path_and_query").removePrefix("/v1/vaults/").split("/items/")
        val r = api.putItem(path[0], path[1], body.long("base_version"), Base64.decode(body.str("blob")))
        assertEquals(PutResult(3, 9, 5), (r as ApiResult.Ok).value)
        assertSigned(input, signer, t.last) // 本文のバイト列(キー順・空白)もベクタと一致する
        assertEquals("application/json", t.last.headers["Content-Type"])
    }

    @Test
    fun deleteItemCarriesBaseVersionInSignedQuery() = runTest {
        val input = vec("req-delete-item-query")
        val t = Capture()
        val (api, signer) = clientFor(input, t)
        val path = input.str("path_and_query").substringBefore('?').removePrefix("/v1/vaults/").split("/items/")
        val base = input.str("path_and_query").substringAfter("base_version=").toLong()
        assertIs<ApiResult.Ok<PutResult>>(api.deleteItem(path[0], path[1], base))
        assertSigned(input, signer, t.last)
    }

    @Test
    fun helloIsUnsignedAndHasNoProtoHeader() = runTest {
        val t = object : Transport {
            lateinit var last: HttpRequestData
            override suspend fun send(request: HttpRequestData): HttpResponseData {
                last = request
                return HttpResponseData(200, emptyMap(), """{"proto":1,"min_proto":1,"server_id":"s","server_version":"0.1.0"}""".encodeToByteArray())
            }
        }
        val signer = RecordingSigner("d")
        val api = ApiClient(t, signer, CountingNonces(), ManualClock(0))
        assertEquals(HelloInfo(1, 1, "s", "0.1.0"), (api.hello() as ApiResult.Ok).value)
        assertTrue(signer.calls.isEmpty())
        assertNull(t.last.headers["X-GK-Proto"])
        assertNull(t.last.headers["X-GK-Sig"])
    }

    private fun failWith(status: Int, body: String, headers: Map<String, String> = emptyMap()): ApiError {
        val t = Transport { HttpResponseData(status, headers, body.encodeToByteArray()) }
        val api = ApiClient(t, RecordingSigner("d"), CountingNonces(), ManualClock(0))
        return runTestResult { (api.sync(0) as ApiResult.Failure).error }
    }

    private fun <T> runTestResult(block: suspend () -> T): T {
        var out: Result<T>? = null
        kotlinx.coroutines.test.runTest { out = runCatching { block() } }
        return out!!.getOrThrow()
    }

    @Test
    fun errorBodiesAreMappedToErrorKinds() {
        assertEquals(ApiError.Forbidden("viewer_cannot_write"), failWith(403, """{"error":{"code":"viewer_cannot_write","message":"m"}}"""))
        assertEquals(ApiError.Unauthorized("ts_out_of_window"), failWith(401, """{"error":{"code":"ts_out_of_window","message":"m"}}"""))
        assertEquals(ApiError.NotFound, failWith(404, """{"error":{"code":"not_found","message":"m"}}"""))
        assertEquals(ApiError.RateLimited(7), failWith(429, """{"error":{"code":"rate_limited","message":"m"}}""", mapOf("retry-after" to "7")))
        assertEquals(ApiError.ProtoUnsupported("unsupported_proto", 2, 1), failWith(426, """{"error":{"code":"unsupported_proto","message":"m"},"proto":2,"min_proto":1}"""))
        assertIs<ApiError.Server>(failWith(500, "<html>boom</html>"))
        assertIs<ApiError.MalformedResponse>(failWith(200, "not json"))
        assertIs<ApiError.MalformedResponse>(failWith(200, """{"changes":[{"seq":1,"kind":"zzz","vault_id":"v"}],"cursor":1,"has_more":false,"head_seq":1,"members":[]}"""))
    }

    @Test
    fun conflictBodyCarriesLatestVersionWithCiphertext() {
        val e = failWith(409, """{"error":{"code":"version_conflict","message":"m"},"latest":{"version":2,"seq":2,"blob":"3q2+7w==","deleted":false}}""")
        val latest = (e as ApiError.Conflict).latest
        assertEquals(2, latest.version)
        assertContentEquals(byteArrayOf(0xde.toByte(), 0xad.toByte(), 0xbe.toByte(), 0xef.toByte()), latest.blob)
    }

    @Test
    fun transportFailureIsNetworkAndPinFailureIsDistinguished() = runTest {
        val boom = Transport { throw RuntimeException("connection refused") }
        val api = ApiClient(boom, RecordingSigner("d"), CountingNonces(), ManualClock(0))
        assertEquals(ApiError.Network("connection refused"), (api.sync(0) as ApiResult.Failure).error)

        class PinEx : Exception("pin")
        val pinned = ApiClient(Transport { throw PinEx() }, RecordingSigner("d"), CountingNonces(), ManualClock(0), isPinFailure = { it is PinEx })
        assertEquals(ApiError.TlsPinMismatch, (pinned.hello() as ApiResult.Failure).error)
    }
}
