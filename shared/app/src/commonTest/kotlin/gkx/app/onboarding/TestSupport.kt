package gkx.app.onboarding

import gkx.sync.long
import gkx.sync.strOrNull
import gkx.sync.str
import gkx.sync.obj
import gkx.sync.Json
import gkx.app.common.Percent
import gkx.app.common.unb64
import gkx.app.common.b64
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

/** 速いテスト用の KDF コスト(Argon2id の下限)。方針上の下限より弱いので、本番の検査(`KdfParams.isAcceptable`)は通らない。 */
val FastKdf = KdfParams(1UL, 8192L)

/** テスト用: [FastKdf] を通す(上限の検査は残す)。 */
val TestKdfPolicy: (KdfParams) -> Boolean = { !it.exceedsPolicyMaximum() }

fun testDeviceEnroll(connector: ServerConnector, vault: gkx.app.device.DeviceKeyVault) =
    DeviceEnrollUseCase(connector, vault, gkx.crypto.SystemRandom, TestKdfPolicy)

fun testCredentialChange(connector: ServerConnector, vault: gkx.app.device.DeviceKeyVault) =
    CredentialChangeUseCase(connector, vault, gkx.crypto.SystemRandom, FastKdf, TestKdfPolicy)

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
    var recoveryWrap: ByteArray = ByteArray(0),
    var recoveryAuthPk: ByteArray = ByteArray(0),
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
    private val recoveryChallenges = HashMap<String, String>()
    var recoveryChallengeCount = 0
    var connectedTo: Pair<String, String>? = null
    var closed = 0
    var disabledMembers = HashSet<String>()

    /** true を返した要求は、処理する前に通信失敗にする(サーバーに届かない)。 */
    var failBefore: ((RecordedRequest) -> Boolean)? = null

    /** true を返した要求は、処理したあと応答を返さずに通信失敗にする(応答の喪失)。 */
    var loseResponse: ((RecordedRequest) -> Boolean)? = null

    /** 応答を書き換える(契約に反する応答の再現)。 */
    var rewrite: ((RecordedRequest, HttpResponseData) -> HttpResponseData)? = null

    /** true なら recover で role と admin_sign_wrap の対応を検査しない(不正なサーバーの再現)。 */
    var lenientAdminWrap = false

    /** hello の系統の識別子(付録 B.3a)。復元されたサーバーの再現では [restoreEpoch] を上げ、[restoreDeclared] は false のまま。 */
    var restoreId = "02a042af0c45928a2d88232371451b7d"
    var restoreEpoch = 0L
    var restoreDeclared = false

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
        if (failBefore?.invoke(r) == true) throw RuntimeException("connect failed: https://gk.example${r.path}")
        val res = handle(request, r)
        if (loseResponse?.invoke(r) == true) throw RuntimeException("timeout: https://gk.example${r.path}")
        return rewrite?.invoke(r, res) ?: res
    }

    private fun handle(request: HttpRequestData, r: RecordedRequest): HttpResponseData {
        requests += r
        val p = request.pathAndQuery
        if (p != "/v1/hello") {
            val v = request.headers["X-GK-Proto"]?.toIntOrNull()
            if (v == null || v !in minProto..proto) return resp(426, "{\"error\":{\"code\":\"unsupported_proto\"},\"proto\":$proto,\"min_proto\":$minProto}")
        }
        return when {
            p == "/v1/hello" -> resp(200, "{\"proto\":$proto,\"min_proto\":$minProto,\"server_id\":\"$serverId\",\"server_version\":\"0.1.0\",\"restore_epoch\":$restoreEpoch,\"restore_id\":\"$restoreId\",\"restore_declared\":$restoreDeclared}")
            p.startsWith("/v1/invites/") -> redeem(r)
            p == "/v1/auth/challenge" -> challenge(r)
            p == "/v1/auth/enroll-device" -> enroll(r)
            p == "/v1/auth/recovery-challenge" -> recoveryChallenge(r)
            p == "/v1/auth/recover" -> recover(r)
            p == "/v1/me/credentials" -> updateCredentials(r)
            p == "/v1/me" -> me(r)
            else -> err(404, "not_found")
        }
    }

    private fun redeem(r: RecordedRequest): HttpResponseData {
        val token = r.path.removePrefix("/v1/invites/").removeSuffix("/redeem")
        val role = invites[token] ?: return err(403, "invite_invalid")
        val o = Json.parse(r.body.decodeToString()).obj("body")
        val dev = o["device"].obj("device")
        val signPk = unb64(dev.str("sign_pk"))!!
        if (r.headers["X-GK-Device"] != dev.str("id") || !verifyRequestSig(r, signPk)) return err(401, "bad_signature")
        val wrap = o.strOrNull("admin_sign_wrap")
        if (role == "admin" && wrap == null) return err(400, "admin_sign_wrap_required")
        if (role == "member" && wrap != null) return err(400, "admin_sign_wrap_forbidden")
        if (role == "admin" && members.values.any { it.role == "admin" }) return err(409, "admin_exists")
        val id = o.str("member_id")
        if (id in members || dev.str("id") in devices) return err(409, "exists")
        val rw = unb64(o.strOrNull("recovery_wrap") ?: return err(400, "recovery_wrap_required"))!!
        val rpk = unb64(o.strOrNull("recovery_auth_pk") ?: return err(400, "recovery_auth_pk_required"))!!
        if (rw.size != (if (role == "admin") 104 else 72) || rpk.size != 32) return err(400, "bad_recovery")
        val kp = o["kdf_params"].obj("kdf_params")
        members[id] = FakeMember(
            id, role, unb64(o.str("account_auth_pk"))!!, unb64(o.str("kdf_salt"))!!,
            KdfParams(kp.long("opslimit").toULong(), kp.long("memlimit")),
            unb64(o.str("e_wrap_personal_sk"))!!, wrap?.let { unb64(it) }, o.str("personal_pk"),
            if (role == "admin") "active" else "pending", rw, rpk,
        )
        devices[dev.str("id")] = FakeDevice(dev.str("id"), id, signPk)
        invites.remove(token)
        val vault = o["personal_vault"].obj("vault")
        return resp(
            201,
            "{\"role\":\"$role\",\"member_id\":\"$id\",\"device_id\":\"${dev.str("id")}\",\"personal_vault_id\":\"${vault.str("id")}\",\"status\":\"${members[id]!!.status}\"}",
        )
    }

    private fun challenge(r: RecordedRequest): HttpResponseData {
        val id = Json.parse(r.body.decodeToString()).obj("body").str("member_id")
        val m = members[id]
        val salt = m?.kdfSalt ?: ByteArray(16) { (id.hashCode() + it).toByte() } // 偽ソルト(列挙対策)
        val params = m?.kdfParams ?: FastKdf
        val ch = b64(ByteArray(32) { (challenges.size * 7 + it).toByte() })
        challenges[ch] = id
        return resp(200, "{\"challenge\":\"$ch\",\"expires_at\":1800000120,\"kdf_salt\":\"${b64(salt)}\",\"kdf_params\":${kdfJson(params)}}")
    }

    private fun enroll(r: RecordedRequest): HttpResponseData {
        val o = Json.parse(r.body.decodeToString()).obj("body")
        val id = o.str("member_id")
        val ch = o.str("challenge")
        if (challenges.remove(ch) != id) return err(401, "bad_challenge")
        val m = members[id] ?: return err(401, "bad_signature")
        val dev = o["device"].obj("device")
        val msg = SignedMessages.enrollDevice(id, ch, dev.str("id"), dev.str("sign_pk"))
        val sig = unb64(o.str("signature")) ?: return err(400, "bad_request")
        if (!Signer.verify(sig, msg, m.accountAuthPk)) return err(401, "bad_signature")
        if (id in disabledMembers) return err(403, "member_disabled")
        if (dev.str("id") in devices) return err(409, "exists")
        devices[dev.str("id")] = FakeDevice(dev.str("id"), id, unb64(dev.str("sign_pk"))!!)
        val wrap = m.adminSignWrap?.let { "\"${b64(it)}\"" } ?: "null"
        return resp(200, "{\"device_id\":\"${dev.str("id")}\",\"e_wrap_personal_sk\":\"${b64(m.eWrap)}\",\"admin_sign_wrap\":$wrap,\"member\":${memberJson(m)}}")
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

    private fun canonicalOf(c: Map<String, Any?>): String {
        val p = c["kdf_params"].obj("kdf_params")
        return listOf(
            c.str("kdf_salt"), "${p.str("alg")}:${p.long("opslimit")}:${p.long("memlimit")}", c.str("account_auth_pk"),
            c.str("e_wrap_personal_sk"), c.strOrNull("admin_sign_wrap") ?: "",
        ).joinToString("\n")
    }

    private fun applyCredentials(m: FakeMember, c: Map<String, Any?>) {
        val kp = c["kdf_params"].obj("kdf_params")
        m.accountAuthPk = unb64(c.str("account_auth_pk"))!!
        m.kdfSalt = unb64(c.str("kdf_salt"))!!
        m.kdfParams = KdfParams(kp.long("opslimit").toULong(), kp.long("memlimit"))
        m.eWrap = unb64(c.str("e_wrap_personal_sk"))!!
        m.adminSignWrap = c.strOrNull("admin_sign_wrap")?.let { unb64(it) }
    }

    /** 未知のメンバーにも同じ形で応答する(チャレンジは保存しない。`recovery_wrap` は member_id から決定論的に作った偽の乱数)。 */
    private fun recoveryChallenge(r: RecordedRequest): HttpResponseData {
        val id = Json.parse(r.body.decodeToString()).obj("body").str("member_id")
        val m = members[id]
        val n = recoveryChallengeCount++
        val ch = b64(ByteArray(32) { (n * 11 + 5 + it).toByte() })
        if (m != null) recoveryChallenges[ch] = id
        val wrap = m?.recoveryWrap ?: ByteArray(72) { (id.hashCode() * 31 + it * 7).toByte() }
        return resp(200, "{\"challenge\":\"$ch\",\"expires_at\":1800000120,\"recovery_wrap\":\"${b64(wrap)}\"}")
    }

    /** 失敗は理由によらず 401 `bad_signature`(存在と理由を区別させない)。 */
    private fun recover(r: RecordedRequest): HttpResponseData {
        val o = Json.parse(r.body.decodeToString()).obj("body")
        val id = o.str("member_id")
        val ch = o.str("challenge")
        val owner = recoveryChallenges.remove(ch)
        val m = members[id]
        val dev = o["device"].obj("device")
        val c = o["credentials"].obj("credentials")
        val sig = unb64(o.str("signature"))
        val msg = SignedMessages.recover(id, ch, dev.str("id"), dev.str("sign_pk"), canonicalOf(c))
        if (m == null || owner != id || sig == null || !Signer.verify(sig, msg, m.recoveryAuthPk)) return err(401, "bad_signature")
        if (id in disabledMembers) return err(403, "member_disabled")
        if (!lenientAdminWrap && (m.role == "admin") != (c.strOrNull("admin_sign_wrap") != null)) return err(400, "admin_sign_wrap")
        if (dev.str("id") in devices) return err(409, "exists")
        applyCredentials(m, c)
        devices[dev.str("id")] = FakeDevice(dev.str("id"), id, unb64(dev.str("sign_pk"))!!)
        return resp(200, "{\"device_id\":\"${dev.str("id")}\",\"member\":${memberJson(m)}}")
    }

    /** 端末署名 + 本文の `current_auth_sig`(旧 account_auth 鍵による `credentialsChange` の署名)の両方を検証する。旧パスワードの証明の不正は 403 `current_auth_invalid`。 */
    private fun updateCredentials(r: RecordedRequest): HttpResponseData {
        val d = devices[r.headers["X-GK-Device"]] ?: return err(401, "unknown_device")
        if (!verifyRequestSig(r, d.signPk)) return err(401, "bad_signature")
        val m = members.getValue(d.memberId)
        if (m.id in disabledMembers) return err(403, "member_disabled")
        val o = Json.parse(r.body.decodeToString()).obj("body")
        val c = o["credentials"]?.obj("credentials")
        val rec = o["recovery"]?.obj("recovery")
        if (c == null && rec == null) return err(400, "bad_request")
        val sig = unb64(o.strOrNull("current_auth_sig") ?: return err(400, "bad_request"))
        val msg = SignedMessages.credentialsChange(
            m.id, d.id, c?.let { canonicalOf(it) }, rec?.let { SignedMessages.recoveryCanonical(it.str("recovery_wrap"), it.str("recovery_auth_pk")) },
        )
        if (sig == null || !Signer.verify(sig, msg, m.accountAuthPk)) return err(403, "current_auth_invalid")
        if (c != null && (m.role == "admin") != (c.strOrNull("admin_sign_wrap") != null)) return err(400, "admin_sign_wrap")
        if (c != null) applyCredentials(m, c)
        if (rec != null) {
            m.recoveryWrap = unb64(rec.str("recovery_wrap"))!!
            m.recoveryAuthPk = unb64(rec.str("recovery_auth_pk"))!!
        }
        return resp(200, memberJson(m))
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

class Onboarded(val account: EnrolledAccount, val kit: RecoveryKit)

const val MEMBER_TOKEN = "bWVtYmVyLXRva2VuLTAwMDAwMDAx"

/** 導入を最後まで通す(キット保存確認つき)。 */
suspend fun FakeServer.onboard(
    vault: gkx.app.device.DeviceKeyVault,
    role: String,
    password: String,
    adminSignPk: ByteArray? = ByteArray(32) { 3 },
): Onboarded {
    val token = if (role == "admin") TOKEN else MEMBER_TOKEN
    invites[token] = role
    val flow = OnboardingFlow(EnrollUseCase(this, vault, kdfParams = FastKdf))
    check(flow.scanInvite(inviteQr(role, token = token, ak = if (role == "member") adminSignPk else null)) is OnboardingResult.Ok)
    check(flow.submitPassword("母", "iPhone", password) is OnboardingResult.Ok)
    val kit = (flow.state as OnboardingState.SavingKit).save.kit
    flow.markKitSaved(KitSaveMethod.PRINTED)
    flow.confirmKit(kit.secretKeyDisplay, kit.recoveryCodeDisplay)
    check(flow.next())
    return Onboarded(flow.account()!!, kit)
}

fun RecoveryKit.connectInfo(): KitConnectInfo = RecoveryKit.parseConnectQr(connectQrPayload())!!

/** 呼び出しを記録する端末鍵の保管先(RC などが永続化の口に渡らないことの検査用)。 */
class RecordingVault(private val inner: gkx.app.device.DeviceKeyVault = gkx.app.device.MemoryDeviceKeyVault()) : gkx.app.device.DeviceKeyVault {
    val arguments = ArrayList<ByteArray>()
    override fun createKey(deviceId: String): ByteArray { arguments += deviceId.encodeToByteArray(); return inner.createKey(deviceId) }
    override fun contains(deviceId: String) = inner.contains(deviceId)
    override fun sign(deviceId: String, message: ByteArray): ByteArray { arguments += deviceId.encodeToByteArray(); arguments += message; return inner.sign(deviceId, message) }
    override fun remove(deviceId: String) = inner.remove(deviceId)
}
