package gkx.app.admin

import gkx.app.device.RandomNonceSource
import gkx.app.vault.FakeSigner
import gkx.platform.ManualClock
import gkx.sync.HttpRequestData
import gkx.sync.HttpResponseData
import gkx.sync.Transport
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

const val ADMIN_ID = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
const val BOB_ID = "11111111-1111-4111-8111-111111111111"
const val CAROL_ID = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
const val ADMIN_DEV = "dddddddd-0000-4000-8000-00000000000a"
const val BOB_DEV = "dddddddd-0000-4000-8000-00000000000b"
const val CAROL_DEV = "dddddddd-0000-4000-8000-00000000000c"

/** 外部の参照実装(OpenSSL の Ed25519 / Python の SHA-256)で作った固定値。種 = 0x00..0x1f、Bob の personal_pk = 0x64..0x83。 */
val ADMIN_SEED = ByteArray(32) { it.toByte() }
val BOB_PK = ByteArray(32) { (100 + it).toByte() }
const val ADMIN_SIGN_PK_B64 = "A6EHv/POEL4dcN0Y50vAmWfk1jCbpQ1fHdyGZBJVMbg="
const val REFERENCE_APPROVAL_SIG_B64 = "fQtfBXE9MkvURWxicnUcf/RcvdvhqLVSpTEBTtDvuunEhYerOXScWL8R01TOXiclce13BednOLt1K0VitzBCCA=="
const val REFERENCE_BOB_FINGERPRINT = "gob tel fep pak wep hin fus fek win bot"

@OptIn(ExperimentalEncodingApi::class)
fun b64s(b: ByteArray): String = Base64.encode(b)

class SrvMember(val id: String, val name: String, val role: String, val pk: ByteArray, var status: String, var sig: ByteArray? = null)
class SrvDevice(val id: String, val memberId: String, val name: String, var status: String = "active")

/** `/v1/admin` 配下の契約どおりに振る舞う模擬サーバー。呼んだ端末のメンバーが管理者でなければ 403 `not_admin`。 */
class FakeAdminServer : Transport {
    val requests = ArrayList<HttpRequestData>()
    val members = LinkedHashMap<String, SrvMember>()
    val devices = LinkedHashMap<String, SrvDevice>()
    var lastRecoveryJson: String? = null

    /** admin status の `self_check` の値(JSON。`null` の文字列も可)。null なら項目を出さない(古いサーバー)。 */
    var selfCheckJson: String? = null
    var invitesIssued = 0
    var serverId = "srv-1"

    /** admin status の `restore`(契約の `RestoreStatus`)。null なら項目を出さない(古い応答)。 */
    var restoreJson: String? = null

    /** `POST /v1/admin/restore-declaration` で受け取った本文。 */
    val declarations = ArrayList<String>()

    init {
        members[ADMIN_ID] = SrvMember(ADMIN_ID, "管理者", "admin", ByteArray(32) { 1 }, "active", ByteArray(64) { 9 })
        members[BOB_ID] = SrvMember(BOB_ID, "ボブ", "member", BOB_PK, "pending")
        members[CAROL_ID] = SrvMember(CAROL_ID, "キャロル", "member", ByteArray(32) { 3 }, "active", ByteArray(64) { 8 })
        devices[ADMIN_DEV] = SrvDevice(ADMIN_DEV, ADMIN_ID, "管理者の iPhone")
        devices[BOB_DEV] = SrvDevice(BOB_DEV, BOB_ID, "ボブの iPhone")
        devices[CAROL_DEV] = SrvDevice(CAROL_DEV, CAROL_ID, "キャロルの iPhone")
    }

    private fun resp(status: Int, body: String) = HttpResponseData(status, emptyMap(), body.encodeToByteArray())
    private fun err(status: Int, code: String) = resp(status, "{\"error\":{\"code\":\"$code\",\"message\":\"x\"}}")

    private fun memberJson(m: SrvMember) =
        "{\"id\":\"${m.id}\",\"display_name\":\"${m.name}\",\"role\":\"${m.role}\",\"personal_pk\":\"${b64s(m.pk)}\"," +
            "\"account_auth_pk\":\"${b64s(ByteArray(32) { 5 })}\",\"approval_sig\":${m.sig?.let { "\"${b64s(it)}\"" } ?: "null"}," +
            "\"status\":\"${m.status}\",\"created_at\":1700000000}"

    private fun deviceJson(d: SrvDevice) =
        "{\"id\":\"${d.id}\",\"member_id\":\"${d.memberId}\",\"name\":\"${d.name}\",\"status\":\"${d.status}\",\"last_seen\":null}"

    override suspend fun send(request: HttpRequestData): HttpResponseData {
        requests += request
        val caller = devices[request.headers["X-GK-Device"]] ?: return err(401, "bad_signature")
        if (caller.status != "active") return err(401, "device_revoked")
        if (members[caller.memberId]?.role != "admin") return err(403, "not_admin")
        val path = request.pathAndQuery
        return when {
            request.method == "POST" && path == "/v1/admin/invites" -> {
                invitesIssued++
                resp(201, "{\"token\":\"tok_abcdefghijklmnopqrstuvwxyz0123456789ABC-$invitesIssued\",\"expires_at\":1800086400}")
            }
            request.method == "POST" && path.endsWith("/approve") -> {
                val m = members[path.removePrefix("/v1/admin/members/").removeSuffix("/approve")] ?: return err(404, "not_found")
                val sigB64 = Regex("\"approval_sig\":\"([^\"]+)\"").find(request.body.decodeToString())!!.groupValues[1]
                m.sig = Base64.decode(sigB64)
                m.status = "active"
                resp(200, memberJson(m))
            }
            request.method == "POST" && path.endsWith("/revoke") -> {
                val d = devices[path.removePrefix("/v1/admin/devices/").removeSuffix("/revoke")] ?: return err(404, "not_found")
                val others = devices.values.count { it.memberId == caller.memberId && it.status == "active" && it.id != d.id }
                if (d.memberId == caller.memberId && d.status == "active" && others == 0) return err(403, "last_active_device")
                d.status = "revoked"
                resp(200, deviceJson(d))
            }
            request.method == "POST" && path == "/v1/admin/restore-declaration" -> {
                val body = request.body.decodeToString()
                declarations += body
                resp(200, body)
            }
            request.method == "GET" && path == "/v1/admin/status" -> resp(
                200,
                "{\"server_id\":\"$serverId\"," + (restoreJson?.let { "\"restore\":$it," } ?: "") + "\"server_version\":\"0.1.0\",\"schema_version\":1,\"proto\":1,\"checks\":[]," +
                    "\"last_backup\":{\"ts\":1700000100,\"ok\":true}," +
                    (lastRecoveryJson?.let { "\"last_recovery\":$it," } ?: "") +
                    (selfCheckJson?.let { "\"self_check\":$it," } ?: "") +
                    "\"members\":[${members.values.joinToString(",") { memberJson(it) }}]," +
                    "\"devices\":[${devices.values.joinToString(",") { deviceJson(it) }}]}",
            )
            else -> err(404, "not_found")
        }
    }

    fun api(asDevice: String) = AdminApi(this, FakeSigner(asDevice), RandomNonceSource(), ManualClock(1_800_000_000_000))
}

val TEST_SERVER = ServerIdentity("https://gilkaxa.example:8443", "+/+++/+++/+++/+++/+++/+++/+++/+++/+++/++8AA=", "srv-1")

fun <T> AdminResult<T>.ok(): T = (this as? AdminResult.Ok<T> ?: error("Ok のはずが $this")).value
fun AdminResult<*>.err(): AdminError = (this as? AdminResult.Err ?: error("Err のはずが $this")).error
