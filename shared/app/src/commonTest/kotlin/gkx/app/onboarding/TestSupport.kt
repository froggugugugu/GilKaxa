package gkx.app.onboarding

import gkx.crypto.KdfParams
import gkx.crypto.SignedMessages
import gkx.crypto.Signer
import gkx.sync.ApiResult
import gkx.sync.HttpRequestData
import gkx.sync.HttpResponseData
import gkx.sync.RequestSigner
import gkx.sync.Transport
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine

/** 模擬サーバーは中断しないので、コルーチンライブラリ無しで suspend を同期的に実行できる。 */
fun <T> runSync(block: suspend () -> T): T {
    var result: Result<T>? = null
    block.startCoroutine(Continuation(EmptyCoroutineContext) { result = it })
    return checkNotNull(result) { "中断した(模擬サーバーは中断しない想定)" }.getOrThrow()
}

/** 速いテスト用の KDF コスト(Argon2id の下限)。 */
val FastKdf = KdfParams(1UL, 8192L)

class RecordedRequest(val method: String, val path: String, val headers: Map<String, String>, val body: ByteArray) {
    /** ヘッダの値・パス・本文を連結した「ネットワークに出たバイト列」。 */
    fun wireBytes(): ByteArray =
        (method + " " + path + "\n" + headers.entries.joinToString("\n") { "${it.key}: ${it.value}" } + "\n").encodeToByteArray() + body
}

class FakeMember(
    val id: String,
    val role: String,
    var accountAuthPk: ByteArray,
    var kdfSalt: ByteArray,
    var kdfParams: KdfParams,
    var eWrap: ByteArray,
    var adminSignWrap: ByteArray?,
    val personalPkB64: String,
    val status: String,
)

class FakeDevice(val id: String, val memberId: String, val signPk: ByteArray)

/**
 * 契約(`protocol/openapi.yaml`)どおりに振る舞う模擬サーバー(redeem / challenge / enroll-device / me / hello)。
 * 署名は実際に検証する。受け取った全リクエストを [requests] に記録する(FR-009 の検査用)。
 */
class FakeServer(
    var serverId: String = "srv-1",
    var proto: Int = 1,
    var minProto: Int = 1,
) : Transport, ServerConnector {
    val requests = ArrayList<RecordedRequest>()
    val members = HashMap<String, FakeMember>()
    val devices = HashMap<String, FakeDevice>()
    val invites = HashMap<String, String>() // token -> role
    private val challenges = HashMap<String, String>() // challenge b64 -> member id
    var connectedTo: Pair<String, String>? = null
    var closed = 0
    var disabledMembers = HashSet<String>()

    override fun connect(serverUrl: String, fingerprint: String): ServerConnection {
        connectedTo = serverUrl to fingerprint
        val a = OnboardingApi(this, gkx.app.device.RandomNonceSource(), gkx.platform.ManualClock(1_800_000_000_000))
        return object : ServerConnection {
            override val api = a
            override fun close() { closed++ }
        }
    }

    private fun resp(status: Int, body: String) = HttpResponseData(status, emptyMap(), body.encodeToByteArray())
    private fun err(status: Int, code: String) = resp(status, "{\"error\":{\"code\":\"$code\"}}")

    private fun verifyRequestSig(r: RecordedRequest, signPk: ByteArray): Boolean {
        val sig = unb64(r.headers["X-GK-Sig"] ?: return false) ?: return false
        val msg = SignedMessages.requestCanonical(
            r.method, r.path, r.body, r.headers["X-GK-Ts"]!!.toLong(), r.headers["X-GK-Nonce"]!!, r.headers["X-GK-Proto"]!!.toInt(),
        )
        return Signer.verify(sig, msg, signPk)
    }

    private fun kdfJson(p: KdfParams) = "{\"alg\":\"${KdfParams.WIRE_ALG}\",\"opslimit\":${p.opsLimit},\"memlimit\":${p.memLimitBytes}}"

    private fun memberJson(m: FakeMember) =
        "{\"id\":\"${m.id}\",\"display_name\":\"x\",\"role\":\"${m.role}\",\"personal_pk\":\"${m.personalPkB64}\"," +
            "\"account_auth_pk\":\"${b64(m.accountAuthPk)}\",\"approval_sig\":null,\"status\":\"${m.status}\",\"created_at\":1}"

    override suspend fun send(request: HttpRequestData): HttpResponseData {
        val r = RecordedRequest(request.method, request.pathAndQuery, request.headers, request.body)
        requests += r
        val p = request.pathAndQuery
        if (p != "/v1/hello") {
            val v = request.headers["X-GK-Proto"]?.toIntOrNull()
            if (v == null || v !in minProto..proto) return resp(426, "{\"error\":{\"code\":\"unsupported_proto\"},\"proto\":$proto,\"min_proto\":$minProto}")
        }
        return when {
            p == "/v1/hello" -> resp(200, "{\"proto\":$proto,\"min_proto\":$minProto,\"server_id\":\"$serverId\",\"server_version\":\"0.1.0\"}")
            p.startsWith("/v1/invites/") -> redeem(r)
            p == "/v1/auth/challenge" -> challenge(r)
            p == "/v1/auth/enroll-device" -> enroll(r)
            p == "/v1/me" -> me(r)
            else -> err(404, "not_found")
        }
    }

    private fun redeem(r: RecordedRequest): HttpResponseData {
        val token = r.path.removePrefix("/v1/invites/").removeSuffix("/redeem")
        val role = invites[token] ?: return err(403, "invite_invalid")
        val o = OJson.parse(r.body.decodeToString()).asObj("body")
        val dev = o["device"].asObj("device")
        val signPk = unb64(dev.string("sign_pk"))!!
        if (r.headers["X-GK-Device"] != dev.string("id") || !verifyRequestSig(r, signPk)) return err(401, "bad_signature")
        val wrap = o.stringOrNull("admin_sign_wrap")
        if (role == "admin" && wrap == null) return err(400, "admin_sign_wrap_required")
        if (role == "member" && wrap != null) return err(400, "admin_sign_wrap_forbidden")
        if (role == "admin" && members.values.any { it.role == "admin" }) return err(409, "admin_exists")
        val id = o.string("member_id")
        if (id in members || dev.string("id") in devices) return err(409, "exists")
        val kp = o["kdf_params"].asObj("kdf_params")
        members[id] = FakeMember(
            id, role, unb64(o.string("account_auth_pk"))!!, unb64(o.string("kdf_salt"))!!,
            KdfParams(kp.long("opslimit").toULong(), kp.long("memlimit")),
            unb64(o.string("e_wrap_personal_sk"))!!, wrap?.let { unb64(it) }, o.string("personal_pk"),
            if (role == "admin") "active" else "pending",
        )
        devices[dev.string("id")] = FakeDevice(dev.string("id"), id, signPk)
        invites.remove(token)
        val vault = o["personal_vault"].asObj("vault")
        return resp(
            201,
            "{\"role\":\"$role\",\"member_id\":\"$id\",\"device_id\":\"${dev.string("id")}\",\"personal_vault_id\":\"${vault.string("id")}\",\"status\":\"${members[id]!!.status}\"}",
        )
    }

    private fun challenge(r: RecordedRequest): HttpResponseData {
        val id = OJson.parse(r.body.decodeToString()).asObj("body").string("member_id")
        val m = members[id]
        val salt = m?.kdfSalt ?: ByteArray(16) { (id.hashCode() + it).toByte() } // 偽ソルト(列挙対策)
        val params = m?.kdfParams ?: FastKdf
        val ch = b64(ByteArray(32) { (challenges.size * 7 + it).toByte() })
        challenges[ch] = id
        return resp(200, "{\"challenge\":\"$ch\",\"expires_at\":1800000120,\"kdf_salt\":\"${b64(salt)}\",\"kdf_params\":${kdfJson(params)}}")
    }

    private fun enroll(r: RecordedRequest): HttpResponseData {
        val o = OJson.parse(r.body.decodeToString()).asObj("body")
        val id = o.string("member_id")
        val ch = o.string("challenge")
        if (challenges.remove(ch) != id) return err(401, "bad_challenge")
        val m = members[id] ?: return err(401, "bad_signature")
        val dev = o["device"].asObj("device")
        val msg = SignedMessages.enrollDevice(id, ch, dev.string("id"), dev.string("sign_pk"))
        val sig = unb64(o.string("signature")) ?: return err(400, "bad_request")
        if (!Signer.verify(sig, msg, m.accountAuthPk)) return err(401, "bad_signature")
        if (id in disabledMembers) return err(403, "member_disabled")
        if (dev.string("id") in devices) return err(409, "exists")
        devices[dev.string("id")] = FakeDevice(dev.string("id"), id, unb64(dev.string("sign_pk"))!!)
        val wrap = m.adminSignWrap?.let { "\"${b64(it)}\"" } ?: "null"
        return resp(200, "{\"device_id\":\"${dev.string("id")}\",\"e_wrap_personal_sk\":\"${b64(m.eWrap)}\",\"admin_sign_wrap\":$wrap,\"member\":${memberJson(m)}}")
    }

    private fun me(r: RecordedRequest): HttpResponseData {
        val d = devices[r.headers["X-GK-Device"]] ?: return err(401, "unknown_device")
        if (!verifyRequestSig(r, d.signPk)) return err(401, "bad_signature")
        val m = members.getValue(d.memberId)
        val wrap = m.adminSignWrap?.let { "\"${b64(it)}\"" } ?: "null"
        return resp(
            200,
            "{\"member\":${memberJson(m)},\"device\":{\"id\":\"${d.id}\",\"member_id\":\"${m.id}\",\"name\":\"d\",\"status\":\"active\",\"last_seen\":null}," +
                "\"e_wrap_personal_sk\":\"${b64(m.eWrap)}\",\"admin_sign_wrap\":$wrap,\"kdf_salt\":\"${b64(m.kdfSalt)}\",\"kdf_params\":${kdfJson(m.kdfParams)}}",
        )
    }

    /** `PasswordResetUseCase` が呼ぶ資格情報更新の口(契約に無い API の代わり)。 */
    val credentialPort = CredentialUpdatePort { u, signer ->
        val d = devices[signer.deviceId]
        val m = members[u.memberId]
        if (d == null || m == null || d.memberId != m.id) {
            ApiResult.Failure(gkx.sync.ApiError.Unauthorized("unknown_device"))
        } else {
            m.accountAuthPk = u.accountAuthPk
            m.kdfSalt = u.kdfSalt
            m.kdfParams = u.kdfParams
            m.eWrap = u.eWrapPersonalSk
            m.adminSignWrap = u.adminSignWrap
            ApiResult.Ok(Unit)
        }
    }
}

const val FP = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
const val TOKEN = "dGVzdC1pbnZpdGUtdG9rZW4tMDAwMQ"

fun urlEnc(s: String) = Percent.encode(s)

/** サーバー(Go の `ConnectInfo.Payload`)と同じ形(キーの順は Go が昇順にする)の招待 QR。 */
fun inviteQr(role: String = "admin", token: String = TOKEN, sid: String = "srv-1", ak: ByteArray? = null, fp: String = FP): String =
    "gkx://invite?" + listOfNotNull(
        ak?.let { "ak=${urlEnc(b64(it))}" }, "fp=${urlEnc(fp)}", "r=$role", "sid=$sid", "t=$token", "u=${urlEnc("https://gk.example.ts.net/")}", "v=1",
    ).joinToString("&")

fun contains(haystack: ByteArray, needle: ByteArray): Boolean {
    if (needle.isEmpty() || needle.size > haystack.size) return false
    outer@ for (i in 0..haystack.size - needle.size) {
        for (j in needle.indices) if (haystack[i + j] != needle[j]) continue@outer
        return true
    }
    return false
}

fun hexOf(b: ByteArray) = b.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

/** 署名器の呼び出しを素通しにする補助(未使用の型引数回避)。 */
val NoSigner = object : RequestSigner {
    override val deviceId = "unused"
    override fun sign(method: String, pathAndQuery: String, body: ByteArray, tsSeconds: Long, nonceB64: String, proto: Int) = ByteArray(64)
}
