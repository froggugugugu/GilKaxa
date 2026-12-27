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

/** hello / sync の `restore_*` と `GET /v1/restore-declaration` の解釈(付録 B.3a、T73)。 */
@OptIn(ExperimentalEncodingApi::class)
class RestoreApiClientTest {
    private fun api(status: Int, body: String, seen: MutableList<HttpRequestData>? = null) =
        ApiClient(Transport { req -> seen?.add(req); HttpResponseData(status, emptyMap(), body.encodeToByteArray()) }, RecordingSigner("d"), CountingNonces(), ManualClock(0))

    private val sig = Base64.encode(ByteArray(64) { it.toByte() })
    private fun decl(
        serverId: String = SERVER_ID, restoreId: String = RID1, base: String = RID0, head: String = "100", at: String = "1795000000", s: String = sig,
    ) = """{"server_id":"$serverId","restore_id":"$restoreId","base_restore_id":"$base","head_seq":$head,"declared_at":$at,"sig":"$s"}"""

    @Test
    fun helloCarriesRestoreFields() = runTest {
        val h = api(200, """{"proto":1,"min_proto":1,"server_id":"$SERVER_ID","server_version":"0.1.0","restore_epoch":2,"restore_id":"$RID1","restore_declared":true}""").hello()
        assertEquals(HelloInfo(1, 1, SERVER_ID, "0.1.0", 2, RID1, true), (h as ApiResult.Ok).value)
    }

    @Test
    fun helloWithMissingOrNonCanonicalRestoreFieldsIsMalformed() = runTest {
        fun hello(sid: String = "\"$SERVER_ID\"", rid: String = "\"$RID1\"", epoch: String = "0", declared: String = "false") =
            """{"proto":1,"min_proto":1,"server_id":$sid,"server_version":"0.1.0","restore_epoch":$epoch,"restore_id":$rid,"restore_declared":$declared}"""
        val bad = listOf(
            """{"proto":1,"min_proto":1,"server_id":"$SERVER_ID","server_version":"0.1.0"}""", // この機能より前のサーバー
            hello(rid = "\"${RID1.uppercase()}\""),
            hello(rid = "\"${RID1.dropLast(1)}\""),
            hello(rid = "\"${RID1.dropLast(1)}０\""), // 全角の数字
            hello(sid = "\"srv-1\""),
            hello(epoch = "-1"),
            hello(declared = "\"no\""),
        )
        for (b in bad) assertIs<ApiError.MalformedResponse>((api(200, b).hello() as ApiResult.Failure).error, b)
    }

    @Test
    fun syncPageCarriesRestoreFieldsAndRejectsBadOnes() = runTest {
        fun page(rest: String) = """{"changes":[],"cursor":0,"has_more":false,"head_seq":0,"members":[]$rest}"""
        val ok = api(200, page(""","restore_epoch":1,"restore_id":"$RID1","restore_declared":false""")).sync(0)
        val p = (ok as ApiResult.Ok).value
        assertEquals(RID1, p.restoreId)
        assertEquals(1, p.restoreEpoch)
        assertEquals(false, p.restoreDeclared)
        for (b in listOf("", ""","restore_epoch":1,"restore_id":"$SERVER_ID-","restore_declared":false""")) {
            assertIs<ApiError.MalformedResponse>((api(200, page(b)).sync(0) as ApiResult.Failure).error, b)
        }
    }

    @Test
    fun declarationIsSignedRequestAndParsed() = runTest {
        val seen = ArrayList<HttpRequestData>()
        val d = (api(200, decl(), seen).getRestoreDeclaration() as ApiResult.Ok).value!!
        assertEquals(listOf(SERVER_ID, RID1, RID0), listOf(d.serverId, d.restoreId, d.baseRestoreId))
        assertEquals(100, d.headSeq)
        assertEquals(1_795_000_000, d.declaredAt)
        assertContentEquals(ByteArray(64) { it.toByte() }, d.sig)
        val req = seen.single()
        assertEquals("GET", req.method)
        assertEquals("/v1/restore-declaration", req.pathAndQuery)
        assertTrue(req.headers["X-GK-Sig"]!!.isNotEmpty(), "端末署名を付ける")
        assertTrue(sig !in d.toString(), "署名は文字列表現に出さない")
    }

    @Test
    fun missingDeclarationIs404AndBecomesNull() = runTest {
        val r = api(404, """{"error":{"code":"not_found","message":"x"}}""").getRestoreDeclaration()
        assertNull((r as ApiResult.Ok).value)
        assertEquals(ApiError.Unauthorized("device_revoked"), (api(401, """{"error":{"code":"device_revoked","message":"x"}}""").getRestoreDeclaration() as ApiResult.Failure).error)
    }

    @Test
    fun malformedDeclarationsAreRejected() = runTest {
        val bad = listOf(
            decl(serverId = SERVER_ID.uppercase()),
            decl(restoreId = "short"),
            decl(base = "$RID0 "),
            decl(head = "-1"),
            decl(at = "-5"),
            decl(head = "1.5"),
            decl(s = Base64.encode(ByteArray(63))),
            decl(s = "not base64!"),
            """{"server_id":"$SERVER_ID","restore_id":"$RID1","base_restore_id":"$RID0","head_seq":1,"sig":"$sig"}""",
        )
        for (b in bad) assertIs<ApiError.MalformedResponse>((api(200, b).getRestoreDeclaration() as ApiResult.Failure).error, b)
    }
}
