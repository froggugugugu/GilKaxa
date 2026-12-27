package gkx.sync

import gkx.platform.Clock
import kotlinx.coroutines.CancellationException

/**
 * API クライアント共通の「1 リクエストを送って応答を解釈する」部品(ARCH 付録 B.1 / B.2)。
 * 同期([ApiClient])・導入・管理の各クライアントが使う(ヘッダの規約・失敗の写し方・JSON の厳格さを 1 か所に置く)。
 *
 * - 通信の失敗は [ApiError.Network] に固定の文言で写す。例外のメッセージには URL(招待トークン入りのパス)が
 *   混ざりうるので、エラーにもログにも写さない。
 * - 2xx の本文は [Json] で解析して `parse` に渡す。形が違えば [ApiError.MalformedResponse]。
 *
 * @param isPinFailure 通信例外が SPKI 不一致か(`PinnedTls::isPinFailure`)。true なら [ApiError.TlsPinMismatch]。
 */
class SignedCaller(
    private val transport: Transport,
    private val nonces: NonceSource,
    private val clock: Clock,
    private val proto: Int = CLIENT_PROTO,
    private val isPinFailure: (Throwable) -> Boolean = { false },
) {
    /**
     * @param signer 端末署名を付けるなら渡す(`X-GK-Device` / `Ts` / `Nonce` / `Sig`)。null なら署名しない。
     * @param sendProto `X-GK-Proto` を付けるか([signer] があれば常に付く)。`/v1/hello` だけ false。
     * @param onConflict 409 の本文(ルートのオブジェクト)を失敗に写す。null なら [ApiError.BadRequest](409, code)。
     */
    suspend fun <T> call(
        method: String,
        path: String,
        body: ByteArray,
        signer: RequestSigner?,
        sendProto: Boolean = true,
        onConflict: ((Map<String, Any?>) -> ApiError)? = null,
        parse: (Map<String, Any?>) -> T,
    ): ApiResult<T> {
        val headers = LinkedHashMap<String, String>()
        if (body.isNotEmpty()) headers["Content-Type"] = "application/json"
        headers["Accept"] = "application/json"
        if (sendProto || signer != null) headers["X-GK-Proto"] = proto.toString()
        if (signer != null) {
            val ts = clock.nowEpochMillis() / 1000
            val nonce = nonces.newNonceB64()
            val sig = try {
                signer.sign(method, path, body, ts, nonce, proto)
            } catch (t: CancellationException) {
                throw t
            } catch (t: Exception) {
                // 端末鍵の保管先(Keychain)を読めない・鍵が無い。何も送らず、認証できない失敗として返す(例外を呼び出し元へ出さない)
                return ApiResult.Failure(ApiError.Unauthorized(DEVICE_KEY_UNAVAILABLE))
            }
            headers["X-GK-Device"] = signer.deviceId
            headers["X-GK-Ts"] = ts.toString()
            headers["X-GK-Nonce"] = nonce
            headers["X-GK-Sig"] = Wire.b64(sig)
        }
        val res = try {
            transport.send(HttpRequestData(method, path, headers, body))
        } catch (t: CancellationException) {
            throw t
        } catch (t: Throwable) {
            // t.message は使わない(URL = 招待トークンが入りうる)
            return ApiResult.Failure(if (isPinFailure(t)) ApiError.TlsPinMismatch else ApiError.Network(NETWORK_ERROR))
        }
        return try {
            interpret(res, onConflict, parse)
        } catch (e: JsonException) {
            ApiResult.Failure(ApiError.MalformedResponse(e.message ?: "JSON"))
        }
    }

    private fun <T> interpret(
        res: HttpResponseData,
        onConflict: ((Map<String, Any?>) -> ApiError)?,
        parse: (Map<String, Any?>) -> T,
    ): ApiResult<T> {
        val text = res.body.decodeToString()
        val json = if (text.isBlank()) null else try { Json.parse(text) } catch (e: JsonException) { null }
        @Suppress("UNCHECKED_CAST")
        val root = json as? Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val code = (root?.get("error") as? Map<String, Any?>)?.strOrNull("code") ?: "unknown"
        return when (res.status) {
            in 200..299 -> ApiResult.Ok(parse(json.obj("応答")))
            401 -> ApiResult.Failure(ApiError.Unauthorized(code))
            403 -> ApiResult.Failure(ApiError.Forbidden(code))
            404 -> ApiResult.Failure(ApiError.NotFound)
            409 -> ApiResult.Failure(if (onConflict != null) onConflict(json.obj("409 本文")) else ApiError.BadRequest(409, code))
            426 -> {
                val o = json.obj("426 本文")
                ApiResult.Failure(ApiError.ProtoUnsupported(code, o.long("proto").toInt(), o.long("min_proto").toInt()))
            }
            429 -> ApiResult.Failure(ApiError.RateLimited(res.headers["retry-after"]?.toLongOrNull()))
            in 400..499 -> ApiResult.Failure(ApiError.BadRequest(res.status, code))
            else -> ApiResult.Failure(ApiError.Server(res.status, code))
        }
    }

    companion object {
        /** 通信失敗の固定の文言([ApiError.Network.message])。 */
        const val NETWORK_ERROR: String = "network_error"

        /** 端末の署名を作れなかった(端末側の失敗。サーバーのコードではない)ときの [ApiError.Unauthorized] のコード。 */
        const val DEVICE_KEY_UNAVAILABLE: String = "device_key_unavailable"
    }
}
