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
            return HttpResponseData(200, emptyMap(), """{"changes":[],"cursor":42,"has_more":false,"head_seq":42,"restore_epoch":0,"restore_id":"$RID0","restore_declared":false,"members":[],"version":3,"seq":9,"created_at":5}""".encodeToByteArray())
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
                return HttpResponseData(200, emptyMap(), """{"proto":2,"min_proto":1,"server_id":"$SERVER_ID","server_version":"0.1.0","restore_epoch":0,"restore_id":"$RID0","restore_declared":false}""".encodeToByteArray())
            }
        }
        val signer = RecordingSigner("d")
        val api = ApiClient(t, signer, CountingNonces(), ManualClock(0))
        assertEquals(HelloInfo(2, 1, SERVER_ID, "0.1.0", 0, RID0, false), (api.hello() as ApiResult.Ok).value)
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
        assertIs<ApiError.MalformedResponse>(failWith(200, """{"changes":[{"seq":"x","kind":"item","vault_id":"v"}],"cursor":1,"has_more":false,"head_seq":1,"restore_epoch":0,"restore_id":"$RID0","restore_declared":false,"members":[]}"""))
    }

    @Test
    fun conflictBodyCarriesLatestVersionWithCiphertext() = runTest {
        // latest は vault_id / item_id を省略してもよい(要求した側が知っている)
        val body = """{"error":{"code":"version_conflict","message":"m"},"latest":{"version":2,"seq":2,"blob":"3q2+7w==","deleted":false}}"""
        val api = ApiClient(Transport { HttpResponseData(409, emptyMap(), body.encodeToByteArray()) }, RecordingSigner("d"), CountingNonces(), ManualClock(0))
        val latest = ((api.putItem(VAULT, I1, 1, byteArrayOf(1)) as ApiResult.Failure).error as ApiError.Conflict).latest
        assertEquals(2, latest.version)
        assertContentEquals(byteArrayOf(0xde.toByte(), 0xad.toByte(), 0xbe.toByte(), 0xef.toByte()), latest.blob)
        // 409 を返すはずのない呼び出し(同期)の 409 は競合として解釈しない
        assertEquals(ApiError.BadRequest(409, "version_conflict"), (api.sync(0) as ApiResult.Failure).error)
    }

    @Test
    fun transportFailureIsNetworkAndPinFailureIsDistinguished() = runTest {
        val boom = Transport { throw RuntimeException("connection refused") }
        val api = ApiClient(boom, RecordingSigner("d"), CountingNonces(), ManualClock(0))
        assertEquals(ApiError.Network(SignedCaller.NETWORK_ERROR), (api.sync(0) as ApiResult.Failure).error)

        class PinEx : Exception("pin")
        val pinned = ApiClient(Transport { throw PinEx() }, RecordingSigner("d"), CountingNonces(), ManualClock(0), isPinFailure = { it is PinEx })
        assertEquals(ApiError.TlsPinMismatch, (pinned.hello() as ApiResult.Failure).error)
    }

    @Test
    fun transportFailureMessageNeverLeaksUrlOrToken() = runTest {
        // Ktor などの例外の文面には URL(招待トークン入りのパス)が入りうる。エラーには写さない
        val secret = "tok_SECRETSECRETSECRET"
        val boom = Transport { throw RuntimeException("Failed to connect to https://gk.example/v1/invites/$secret/redeem") }
        val api = ApiClient(boom, RecordingSigner("d"), CountingNonces(), ManualClock(0))
        val r = api.sync(0)
        assertTrue(secret !in r.toString() && "gk.example" !in r.toString(), "トークン・URL がエラーに出ない: $r")
        val clock = ManualClock(0)
        val rep = SyncEngine(api, MemoryStore(), clock, FakeRebaser, TestGuard).syncOnce()
        assertTrue(secret !in rep.status.toString(), "同期の状態にも出ない")
        assertEquals(SyncStatus.Offline(SignedCaller.NETWORK_ERROR), rep.status)
    }

    private val member = memberOf("m")
    private fun itemChange(vault: String = VAULT, item: String = I1, author: String = member) =
        """{"changes":[{"seq":1,"kind":"item","vault_id":"$VAULT","item":{"vault_id":"$vault","item_id":"$item","version":1,"seq":1,"blob":"3q2+7w==","deleted":false,"author_member":"$author","created_at":1}}],"cursor":1,"has_more":false,"head_seq":1,"restore_epoch":0,"restore_id":"$RID0","restore_declared":false,"members":[]}"""

    private fun okWith(body: String): ApiResult<SyncPage> {
        val api = ApiClient(Transport { HttpResponseData(200, emptyMap(), body.encodeToByteArray()) }, RecordingSigner("d"), CountingNonces(), ManualClock(0))
        return runTestResult { api.sync(0) }
    }

    @Test
    fun receivedIdsMustBeCanonicalUuids() {
        assertIs<ApiResult.Ok<SyncPage>>(okWith(itemChange()), "正規形は通る")
        val upper = I1.replace("00000000", "0000000A")
        val bad = listOf(
            itemChange(item = upper), // 大文字
            itemChange(item = "i1"),
            itemChange(vault = VAULT.uppercase()),
            itemChange(author = member.replace('-', '_')),
            itemChange(item = I1.replace('0', '\uFF10')), // 全角の数字
        )
        for (b in bad) assertIs<ApiError.MalformedResponse>((okWith(b) as ApiResult.Failure).error, b)
        fun page(change: String, members: String = "") =
            """{"changes":[$change],"cursor":1,"has_more":false,"head_seq":1,"restore_epoch":0,"restore_id":"$RID0","restore_declared":false,"members":[$members]}"""
        val badOthers = listOf(
            page("""{"seq":1,"kind":"vault","vault_id":"$VAULT","vault":{"id":"V1","kind":"shared","meta_blob":"","created_at":1}}"""),
            page("""{"seq":1,"kind":"membership","vault_id":"$VAULT","membership":{"vault_id":"$VAULT","member_id":"me","role":"editor","key_generation":1}}"""),
            page("""{"seq":1,"kind":"key_wrap","vault_id":"$VAULT","key_wrap":{"vault_id":"$VAULT","member_id":"${member.uppercase()}","key_generation":1,"wrapped_vk":""}}"""),
            page("", """{"id":"m1","display_name":"a","role":"member","personal_pk":"","account_auth_pk":"","status":"active","created_at":1}"""),
        )
        for (b in badOthers) assertIs<ApiError.MalformedResponse>((okWith(b) as ApiResult.Failure).error, b)
    }

    @Test
    fun unknownKindsAndEnumValuesFromServerAreSkippedAndDoNotStopTheSync() {
        fun page(change: String, members: String = "") =
            """{"changes":[$change],"cursor":1,"has_more":false,"head_seq":1,"restore_epoch":0,"restore_id":"$RID0","restore_declared":false,"members":[$members]}"""
        val bad = listOf(
            page("""{"seq":1,"kind":"vault","vault_id":"$VAULT","vault":{"id":"$VAULT","kind":"team","meta_blob":"","created_at":1}}"""),
            page("""{"seq":1,"kind":"membership","vault_id":"$VAULT","membership":{"vault_id":"$VAULT","member_id":"$member","role":"owner","key_generation":1}}"""),
            page("", """{"id":"$member","display_name":"a","role":"root","personal_pk":"","account_auth_pk":"","status":"active","created_at":1}"""),
            page("", """{"id":"$member","display_name":"a","role":"member","personal_pk":"","account_auth_pk":"","status":"zombie","created_at":1}"""),
        )
        // 新しいサーバーが足した種類・値で同期全体を止めない(読み飛ばす。seq は残してカーソルを進める)
        for (b in bad.take(2)) {
            val c = assertIs<ApiResult.Ok<SyncPage>>(okWith(b), b).value.changes.single()
            assertEquals(1, assertIs<SyncChange.Unknown>(c, b).seq)
        }
        for (b in bad.drop(2)) assertTrue(assertIs<ApiResult.Ok<SyncPage>>(okWith(b), b).value.members.isEmpty(), b)
        val unknownKind = assertIs<ApiResult.Ok<SyncPage>>(okWith(page("""{"seq":1,"kind":"zzz","vault_id":"$VAULT"}"""))).value.changes.single()
        assertEquals("zzz", assertIs<SyncChange.Unknown>(unknownKind).kind)
        val good = page(
            """{"seq":1,"kind":"vault","vault_id":"$VAULT","vault":{"id":"$VAULT","kind":"shared","meta_blob":"","created_at":1}}""",
            """{"id":"$member","display_name":"a","role":"member","personal_pk":"","account_auth_pk":"","status":"pending","created_at":1}""",
        )
        assertIs<ApiResult.Ok<SyncPage>>(okWith(good))
    }

    @Test
    fun conflictLatestForAnotherItemIsRejected() = runTest {
        val body = """{"error":{"code":"version_conflict","message":"m"},"latest":{"vault_id":"$VAULT","item_id":"$I2","version":2,"seq":2,"blob":"3q2+7w==","deleted":false}}"""
        val api = ApiClient(Transport { HttpResponseData(409, emptyMap(), body.encodeToByteArray()) }, RecordingSigner("d"), CountingNonces(), ManualClock(0))
        assertIs<ApiError.MalformedResponse>((api.putItem(VAULT, I1, 1, byteArrayOf(1)) as ApiResult.Failure).error, "要求と違うアイテムの latest は受けない")
        val same = body.replace(I2, I1)
        val api2 = ApiClient(Transport { HttpResponseData(409, emptyMap(), same.encodeToByteArray()) }, RecordingSigner("d"), CountingNonces(), ManualClock(0))
        assertIs<ApiError.Conflict>((api2.putItem(VAULT, I1, 1, byteArrayOf(1)) as ApiResult.Failure).error)
    }

    @Test
    fun jsonParserIsStrict() {
        fun rejects(text: String) = assertTrue(runCatching { Json.parse(text) }.exceptionOrNull() is JsonException, text)
        rejects("""{"a":1,"a":2}""") // 重複キー
        rejects("""{"a":01}""") // 先頭ゼロ
        rejects("""{"a":-012}""")
        rejects("""{"a":"\u+1ab"}""") // 符号付きの \u
        rejects("""{"a":"\u12g4"}""")
        rejects("""{"a":"\u12"}""")
        rejects("""{"a":1} x""") // 末尾の余分
        rejects("""{"a":1.}""")
        assertEquals(mapOf<String, Any?>("a" to 0L, "b" to -10L, "c" to "\u00e9A", "d" to 0.5), Json.parse("""{"a":0,"b":-10,"c":"\u00e9\u0041","d":0.5}"""))
    }
}
