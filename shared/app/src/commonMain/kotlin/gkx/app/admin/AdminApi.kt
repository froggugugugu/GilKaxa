package gkx.app.admin

import gkx.app.onboarding.JsonFormatException
import gkx.app.onboarding.OJson
import gkx.app.onboarding.asObj
import gkx.app.onboarding.long
import gkx.app.onboarding.string
import gkx.app.onboarding.stringOrNull
import gkx.app.onboarding.b64
import gkx.app.onboarding.unb64
import gkx.platform.Clock
import gkx.sync.ApiError
import gkx.sync.ApiResult
import gkx.sync.CLIENT_PROTO
import gkx.sync.HttpRequestData
import gkx.sync.HttpResponseData
import gkx.sync.NonceSource
import gkx.sync.RequestSigner
import gkx.sync.Transport

/**
 * 管理 API(`/v1/admin` 配下。契約は `protocol/openapi.yaml`)の署名付きクライアント。サーバーが管理者でなければ 403 を返す。
 * クライアント側の管理者判定は [MemberAdmin] / [DeviceAdmin] が先に行う(両方で守る)。
 */
class AdminApi(
    private val transport: Transport,
    private val signer: RequestSigner,
    private val nonces: NonceSource,
    private val clock: Clock,
    private val proto: Int = CLIENT_PROTO,
    private val isPinFailure: (Throwable) -> Boolean = { false },
) {
    suspend fun createInvite(expiresInSeconds: Long? = null): ApiResult<CreatedInvite> {
        val body = if (expiresInSeconds == null) ByteArray(0) else "{\"expires_in\":$expiresInSeconds}".encodeToByteArray()
        return call("POST", "/v1/admin/invites", body) { o -> CreatedInvite(o.string("token"), o.long("expires_at")) }
    }

    suspend fun approve(memberId: String, approvalSig: ByteArray): ApiResult<AdminMember> {
        val body = "{\"approval_sig\":${OJson.quote(b64(approvalSig))}}".encodeToByteArray()
        return call("POST", "/v1/admin/members/$memberId/approve", body, ::member)
    }

    suspend fun revokeDevice(deviceId: String): ApiResult<AdminDevice> =
        call("POST", "/v1/admin/devices/$deviceId/revoke", ByteArray(0), ::device)

    suspend fun status(): ApiResult<AdminStatusInfo> = call("GET", "/v1/admin/status", ByteArray(0)) { o ->
        AdminStatusInfo(
            serverId = o.string("server_id"),
            serverVersion = o.string("server_version"),
            members = list(o, "members").map { member(it.asObj("member")) },
            devices = list(o, "devices").map { device(it.asObj("device")) },
            lastBackup = (o["last_backup"] as? Map<*, *>)?.let { b ->
                BackupSummary(b["ts"] as? Long, b["ok"] as? Boolean)
            },
            lastRecovery = (o["last_recovery"] as? Map<*, *>)?.let { r ->
                RecoverySummary(r["ts"] as? Long, r["member_id"] as? String, r["device_id"] as? String)
            },
        )
    }

    // ---- 内部 ----

    private fun list(o: Map<String, Any?>, k: String): List<Any?> = o[k] as? List<*> ?: throw JsonFormatException("$k: 配列が必要")

    private fun member(m: Map<String, Any?>): AdminMember {
        val pk = unb64(m.string("personal_pk"))?.takeIf { it.size == 32 } ?: throw JsonFormatException("personal_pk は 32 バイトの Base64")
        val sig = m.stringOrNull("approval_sig")?.let { unb64(it)?.takeIf { s -> s.size == 64 } ?: throw JsonFormatException("approval_sig は 64 バイトの Base64") }
        val state = when (m.string("status")) {
            "pending" -> MemberState.PENDING
            "active" -> MemberState.ACTIVE
            "disabled" -> MemberState.DISABLED
            else -> throw JsonFormatException("status が未知")
        }
        return AdminMember(m.string("id"), m.string("display_name"), m.string("role"), pk, sig, state, m.long("created_at"))
    }

    private fun device(d: Map<String, Any?>): AdminDevice {
        val active = when (d.string("status")) {
            "active" -> true
            "revoked" -> false
            else -> throw JsonFormatException("端末の status が未知")
        }
        return AdminDevice(d.string("id"), d.string("member_id"), d.string("name"), active, d["last_seen"] as? Long)
    }

    private suspend fun <T> call(method: String, path: String, body: ByteArray, parse: (Map<String, Any?>) -> T): ApiResult<T> {
        val headers = LinkedHashMap<String, String>()
        if (body.isNotEmpty()) headers["Content-Type"] = "application/json"
        headers["Accept"] = "application/json"
        val ts = clock.nowEpochMillis() / 1000
        val nonce = nonces.newNonceB64()
        val sig = signer.sign(method, path, body, ts, nonce, proto)
        headers["X-GK-Proto"] = proto.toString()
        headers["X-GK-Device"] = signer.deviceId
        headers["X-GK-Ts"] = ts.toString()
        headers["X-GK-Nonce"] = nonce
        headers["X-GK-Sig"] = b64(sig)
        val res = try {
            transport.send(HttpRequestData(method, path, headers, body))
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            return ApiResult.Failure(if (isPinFailure(t)) ApiError.TlsPinMismatch else ApiError.Network(t.message ?: t::class.simpleName ?: "error"))
        }
        return try {
            interpret(res, parse)
        } catch (e: JsonFormatException) {
            ApiResult.Failure(ApiError.MalformedResponse(e.message ?: "JSON"))
        }
    }

    private fun <T> interpret(res: HttpResponseData, parse: (Map<String, Any?>) -> T): ApiResult<T> {
        val text = res.body.decodeToString()
        val json = if (text.isBlank()) null else try { OJson.parse(text) } catch (e: JsonFormatException) { null }
        val root = json as? Map<*, *>
        val code = (root?.get("error") as? Map<*, *>)?.get("code") as? String ?: "unknown"
        return when (res.status) {
            in 200..299 -> ApiResult.Ok(parse(json.asObj("応答")))
            401 -> ApiResult.Failure(ApiError.Unauthorized(code))
            403 -> ApiResult.Failure(ApiError.Forbidden(code))
            404 -> ApiResult.Failure(ApiError.NotFound)
            426 -> {
                val o = json.asObj("426 本文")
                ApiResult.Failure(ApiError.ProtoUnsupported(code, o.long("proto").toInt(), o.long("min_proto").toInt()))
            }
            429 -> ApiResult.Failure(ApiError.RateLimited(res.headers["retry-after"]?.toLongOrNull()))
            in 400..499 -> ApiResult.Failure(ApiError.BadRequest(res.status, code))
            else -> ApiResult.Failure(ApiError.Server(res.status, code))
        }
    }
}
