package gkx.sync

import gkx.domain.ItemVersion
import gkx.platform.Clock
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** 規約バージョン M1(`X-GK-Proto`)。 */
const val CLIENT_PROTO: Int = 1

sealed interface ApiResult<out T> {
    data class Ok<T>(val value: T) : ApiResult<T>
    data class Failure(val error: ApiError) : ApiResult<Nothing>
}

/** API 失敗の種別。UI・同期エンジンはこれで分岐する。 */
sealed interface ApiError {
    /** 409: 最新版(暗号文を含む)。 */
    data class Conflict(val latest: ItemVersion) : ApiError

    /** 426: 規約バージョンが範囲外([code] は `unsupported_proto` / `invalid_proto`)。 */
    data class ProtoUnsupported(val code: String, val serverProto: Int, val minProto: Int) : ApiError

    /** 403([code] は `viewer_cannot_write` / `not_member` / `not_admin` など)。 */
    data class Forbidden(val code: String) : ApiError
    data object NotFound : ApiError

    /** 401([code] は `bad_signature` / `ts_out_of_window` / `device_revoked` など)。 */
    data class Unauthorized(val code: String) : ApiError
    data class RateLimited(val retryAfterSeconds: Long?) : ApiError
    data class BadRequest(val status: Int, val code: String) : ApiError
    data class Server(val status: Int, val code: String) : ApiError

    /** 証明書の指紋が固定値と一致しない(FR-002)。 */
    data object TlsPinMismatch : ApiError

    /** 接続できない・タイムアウト・TLS 以外の通信失敗(オフライン扱い)。 */
    data class Network(val message: String) : ApiError

    /** 応答の形が契約と違う。 */
    data class MalformedResponse(val message: String) : ApiError
}

data class HelloInfo(val proto: Int, val minProto: Int, val serverId: String, val serverVersion: String)

class ItemRef(val vaultId: String, val itemId: String, val version: ItemVersion)

sealed interface SyncChange {
    val seq: Long
    class Vault(override val seq: Long, val info: VaultInfo) : SyncChange
    class Membership(override val seq: Long, val info: MembershipInfo) : SyncChange
    class KeyWrap(override val seq: Long, val info: KeyWrapInfo) : SyncChange
    class Item(override val seq: Long, val item: ItemRef) : SyncChange
}

class SyncPage(val changes: List<SyncChange>, val cursor: Long, val hasMore: Boolean, val headSeq: Long, val members: List<MemberInfo>)

data class PutResult(val version: Long, val seq: Long, val createdAt: Long)

/**
 * 署名付き HTTP クライアント(ARCH 付録 B.1 / B.2)。復号しない。
 * @param isPinFailure 通信例外が SPKI 不一致か(`PinnedTls::isPinFailure`)。true なら [ApiError.TlsPinMismatch]。
 */
@OptIn(ExperimentalEncodingApi::class)
class ApiClient(
    private val transport: Transport,
    private val signer: RequestSigner,
    private val nonces: NonceSource,
    private val clock: Clock,
    private val proto: Int = CLIENT_PROTO,
    private val isPinFailure: (Throwable) -> Boolean = { false },
) {
    /** `GET /v1/hello`。認証・`X-GK-Proto` なし。 */
    suspend fun hello(): ApiResult<HelloInfo> =
        call(signed = false, method = "GET", path = "/v1/hello", body = ByteArray(0)) { o ->
            HelloInfo(o.long("proto").toInt(), o.long("min_proto").toInt(), o.str("server_id"), o.str("server_version"))
        }

    suspend fun sync(since: Long, limit: Int = 200): ApiResult<SyncPage> =
        call(signed = true, method = "GET", path = "/v1/sync?since=$since&limit=$limit", body = ByteArray(0), parse = ::parseSyncPage)

    suspend fun putItem(vaultId: String, itemId: String, baseVersion: Long, blob: ByteArray): ApiResult<PutResult> {
        val body = """{"base_version":$baseVersion,"blob":${Json.quote(Base64.encode(blob))}}""".encodeToByteArray()
        return call(true, "PUT", "/v1/vaults/$vaultId/items/$itemId", body, ::parsePutResult)
    }

    /** `base_version` はクエリで渡す(署名の canonical に含まれる)。 */
    suspend fun deleteItem(vaultId: String, itemId: String, baseVersion: Long): ApiResult<PutResult> =
        call(true, "DELETE", "/v1/vaults/$vaultId/items/$itemId?base_version=$baseVersion", ByteArray(0), ::parsePutResult)

    /** 版の降順。 */
    suspend fun itemVersions(vaultId: String, itemId: String): ApiResult<List<ItemRef>> =
        call(true, "GET", "/v1/vaults/$vaultId/items/$itemId/versions", ByteArray(0)) { o ->
            o["versions"].list("versions").map { parseItem(it.obj("version")) }
        }

    private suspend fun <T> call(
        signed: Boolean,
        method: String,
        path: String,
        body: ByteArray,
        parse: (Map<String, Any?>) -> T,
    ): ApiResult<T> {
        val headers = LinkedHashMap<String, String>()
        if (body.isNotEmpty()) headers["Content-Type"] = "application/json"
        headers["Accept"] = "application/json"
        if (signed) {
            val ts = clock.nowEpochMillis() / 1000
            val nonce = nonces.newNonceB64()
            val sig = signer.sign(method, path, body, ts, nonce, proto)
            headers["X-GK-Proto"] = proto.toString()
            headers["X-GK-Device"] = signer.deviceId
            headers["X-GK-Ts"] = ts.toString()
            headers["X-GK-Nonce"] = nonce
            headers["X-GK-Sig"] = Base64.encode(sig)
        }
        val res = try {
            transport.send(HttpRequestData(method, path, headers, body))
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            return ApiResult.Failure(if (isPinFailure(t)) ApiError.TlsPinMismatch else ApiError.Network(t.message ?: t::class.simpleName ?: "error"))
        }
        return try {
            interpret(res, parse)
        } catch (e: JsonException) {
            ApiResult.Failure(ApiError.MalformedResponse(e.message ?: "JSON"))
        }
    }

    private fun <T> interpret(res: HttpResponseData, parse: (Map<String, Any?>) -> T): ApiResult<T> {
        val text = res.body.decodeToString()
        val json = if (text.isBlank()) null else try { Json.parse(text) } catch (e: JsonException) { null }
        val root = json as? Map<*, *>
        @Suppress("UNCHECKED_CAST")
        val err = root?.get("error") as? Map<String, Any?>
        val code = err?.strOrNull("code") ?: "unknown"
        return when (res.status) {
            in 200..299 -> ApiResult.Ok(parse(json.obj("応答")))
            401 -> ApiResult.Failure(ApiError.Unauthorized(code))
            403 -> ApiResult.Failure(ApiError.Forbidden(code))
            404 -> ApiResult.Failure(ApiError.NotFound)
            409 -> {
                val latest = root?.get("latest").obj("409 の latest")
                ApiResult.Failure(ApiError.Conflict(parseItem(latest).version))
            }
            426 -> {
                val o = json.obj("426 本文")
                ApiResult.Failure(ApiError.ProtoUnsupported(code, o.long("proto").toInt(), o.long("min_proto").toInt()))
            }
            429 -> ApiResult.Failure(ApiError.RateLimited(res.headers["retry-after"]?.toLongOrNull()))
            in 400..499 -> ApiResult.Failure(ApiError.BadRequest(res.status, code))
            else -> ApiResult.Failure(ApiError.Server(res.status, code))
        }
    }

    private fun parsePutResult(o: Map<String, Any?>) = PutResult(o.long("version"), o.long("seq"), o.long("created_at"))

    private fun parseItem(o: Map<String, Any?>): ItemRef {
        val blob = decode(o.str("blob"))
        val deleted = o.bool("deleted")
        if (deleted && blob.isNotEmpty()) throw JsonException("tombstone の blob は空であること")
        val v = try {
            ItemVersion(o.long("version"), o.long("seq"), blob, deleted, o.strOrNull("author_member"), o["created_at"] as? Long)
        } catch (e: IllegalArgumentException) {
            throw JsonException(e.message ?: "版が不正")
        }
        // 409 の latest は vault_id / item_id を省略してもよい(呼び出し側が知っている)
        return ItemRef(o.strOrNull("vault_id") ?: "", o.strOrNull("item_id") ?: "", v)
    }

    private fun decode(b64: String): ByteArray = try {
        Base64.decode(b64)
    } catch (e: IllegalArgumentException) {
        throw JsonException("Base64 が不正")
    }

    private fun parseSyncPage(o: Map<String, Any?>): SyncPage {
        val changes = o["changes"].list("changes").map { c ->
            val m = c.obj("change")
            val seq = m.long("seq")
            when (val kind = m.str("kind")) {
                "vault" -> m["vault"].obj("vault").let {
                    SyncChange.Vault(seq, VaultInfo(it.str("id"), it.str("kind"), decode(it.str("meta_blob")), it.long("created_at")))
                }
                "membership" -> m["membership"].obj("membership").let {
                    SyncChange.Membership(seq, MembershipInfo(it.str("vault_id"), it.str("member_id"), it.str("role"), it.long("key_generation")))
                }
                "key_wrap" -> m["key_wrap"].obj("key_wrap").let {
                    SyncChange.KeyWrap(seq, KeyWrapInfo(it.str("vault_id"), it.str("member_id"), it.long("key_generation"), decode(it.str("wrapped_vk"))))
                }
                "item" -> SyncChange.Item(seq, parseItem(m["item"].obj("item")))
                else -> throw JsonException("未知の kind: $kind")
            }
        }
        val members = o["members"].list("members").map { x ->
            val m = x.obj("member")
            MemberInfo(
                m.str("id"), m.str("display_name"), m.str("role"), m.str("personal_pk"), m.str("account_auth_pk"),
                m.strOrNull("approval_sig"), m.str("status"), m.long("created_at"),
            )
        }
        return SyncPage(changes, o.long("cursor"), o.bool("has_more"), o.long("head_seq"), members)
    }
}
