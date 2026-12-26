package gkx.sync

import io.ktor.client.HttpClient
import io.ktor.client.request.headers
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.HttpMethod

/** [ApiClient] が組み立てた 1 リクエスト。[pathAndQuery] は署名した文字列そのまま(再エンコードしない)。 */
class HttpRequestData(
    val method: String,
    val pathAndQuery: String,
    val headers: Map<String, String>,
    val body: ByteArray,
)

/** [headers] のキーは小文字。 */
class HttpResponseData(val status: Int, val headers: Map<String, String>, val body: ByteArray)

/**
 * HTTP の手前の差し込み口。実機は [KtorTransport]、テストは模擬サーバーを包んだ実装を使う。
 * 通信の失敗(接続不可・TLS 失敗・タイムアウト)は例外で表し、HTTP のエラー状態は [HttpResponseData] で返す。
 */
fun interface Transport {
    suspend fun send(request: HttpRequestData): HttpResponseData
}

/** Ktor の [HttpClient](`createHttpClient` で作る。SPKI 固定は `PinnedTls.hook`)で [baseUrl](`https://host:port`)へ送る。 */
class KtorTransport(private val client: HttpClient, baseUrl: String) : Transport {
    private val base = baseUrl.trimEnd('/')

    override suspend fun send(request: HttpRequestData): HttpResponseData {
        val res = client.request(base + request.pathAndQuery) {
            method = HttpMethod.parse(request.method)
            headers { request.headers.forEach { (k, v) -> append(k, v) } }
            if (request.body.isNotEmpty()) setBody(request.body)
        }
        val h = HashMap<String, String>()
        res.headers.forEach { name, values -> h[name.lowercase()] = values.joinToString(",") }
        return HttpResponseData(res.status.value, h, res.bodyAsBytes())
    }
}
