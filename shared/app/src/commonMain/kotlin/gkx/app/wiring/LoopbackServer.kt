package gkx.app.wiring

import gkx.app.common.Percent
import gkx.app.common.b64
import gkx.app.passkey.PasskeyAuthenticator
import gkx.crypto.KdfParams
import gkx.crypto.Wipe
import gkx.domain.PasskeyItem
import gkx.sync.HttpRequestData
import gkx.sync.HttpResponseData
import gkx.sync.Json
import gkx.sync.Transport
import gkx.sync.long
import gkx.sync.obj
import gkx.sync.str
import gkx.sync.strOrNull

/**
 * **DEBUG・テスト専用**の、プロセス内で完結する模擬サーバー(本番のアプリから使わない)。
 * Swift のテスト(`apps/ios/Tests`)と XCUITest(T55)が、本物の [AppFactory] / [UnlockedVault] を通信なしで動かすために使う。
 * [AppFactory] の `loopback` を取るコンストラクタに渡す。
 *
 * 契約(`protocol/openapi.yaml`)のうち、導入・解錠・同期・管理画面に要る最小限だけを返す:
 * `GET /v1/hello` / `POST /v1/invites/{token}/redeem` / `GET /v1/me` / `GET /v1/sync` / `PUT`・`DELETE /v1/vaults/{v}/items/{i}` /
 * `GET /v1/restore-declaration`(常に 404)/ `GET /v1/admin/status` / `POST /v1/admin/invites` / `POST /v1/admin/members/{id}/approve` /
 * `POST /v1/admin/devices/{id}/revoke`(以後その端末は 401 `device_revoked`。自分に残った最後の有効な端末は 403 `last_active_device`)。
 *
 * 本物のサーバーと違い、**端末署名を検証しない**(`X-GK-Device` だけで呼び出し元を決める)。暗文は保存して配るだけで、復号しない。
 * スレッド: 1 つの呼び出し元(メインスレッド)から使う。
 */
class LoopbackServer(
    /** `server_id`(小文字 16 進 32 文字)。招待 QR の `sid` にも使う。 */
    val serverId: String = DEFAULT_SERVER_ID,
) {
    /** false にすると、すべての要求を通信失敗にする(オフラインの再現)。 */
    var online: Boolean = true

    /** `GET /v1/admin/status` の `self_check` に入れる JSON(FR-028 の画面の確認用)。null なら項目を返さない(古いサーバーと同じ)。 */
    var selfCheckJson: String? = null

    /** 受け取った要求の数(テストの確認用)。 */
    var requestCount: Int = 0
        private set

    private class Member(
        val id: String,
        val displayName: String,
        val role: String,
        val personalPk: String,
        val accountAuthPk: String,
        val eWrap: String,
        val adminSignWrap: String?,
        val kdfSalt: String,
        val kdfOps: Long,
        val kdfMem: Long,
        var status: String,
        var approvalSig: String?,
    )

    private class Device(val id: String, val memberId: String, val name: String) {
        var status: String = "active"
    }
    private class Change(val seq: Long, val memberId: String, val json: String)
    private class Latest(val version: Long, val seq: Long, val blob: String, val deleted: Boolean, val author: String)

    private val members = LinkedHashMap<String, Member>()
    private val devices = LinkedHashMap<String, Device>()
    private val invites = HashMap<String, String>() // token -> role
    private val log = ArrayList<Change>()
    private val latest = HashMap<Pair<String, String>, Latest>()
    private var seq = 0L
    private var issued = 0

    /** アイテムの版を受け付けた数(PUT と DELETE)。 */
    val itemWriteCount: Int get() = log.count { it.json.contains("\"kind\":\"item\"") }

    /**
     * 招待を発行し、招待 QR の文字列(`gkx://invite?...`)を返す。[role] は `admin` か `member`。
     * member 招待の `ak`(管理者の署名公開鍵)は固定の 32 バイト(この模擬サーバーでは検証に使わない)。
     */
    fun issueInvite(role: String): String {
        require(role == "admin" || role == "member") { "role は admin か member" }
        issued++
        val token = "loopback-invite-token-${issued.toString().padStart(4, '0')}"
        invites[token] = role
        val ak = if (role == "member") "ak=${Percent.encode(b64(ByteArray(32) { 3 }))}&" else ""
        return "gkx://invite?${ak}fp=${Percent.encode(FINGERPRINT)}&r=$role&sid=$serverId&t=$token&u=${Percent.encode(SERVER_URL)}&v=1"
    }

    /** 承認待ちのメンバーを承認済みにする(管理者の承認操作の代わり)。 */
    fun approveMember(memberId: String) {
        members[memberId]?.let { it.status = "active"; it.approvalSig = b64(ByteArray(64) { 7 }) }
    }

    /**
     * 自動入力拡張がパスキーを登録したのと同じ状態を作る(XCUITest 用。拡張は XCUITest から動かせないため)。
     * 端末の中で作った合成のパスキー(どのサイトにも登録していない)を、[vault] と同じ置き場の受け渡し領域に置く。
     * 保管庫には書かない(取り込むのは本体の解錠の直後・前面への復帰)。戻り値は `保管庫 ID/アイテム ID`。
     */
    fun stageSamplePasskey(vault: UnlockedVault, rpId: String, userName: String): String {
        val created = PasskeyAuthenticator.create(rpId)
        val item = PasskeyItem(rpId, rpId, userName, null, userName.encodeToByteArray(), created.credentialId, created.privateKey, null)
        try {
            val (vaultId, itemId) = vault.stagePasskeyLikeTheExtension(item)
            return AutoFillIdentity.recordId(vaultId, itemId)
        } finally {
            created.wipe()
            Wipe.wipe(item.privateKey) // PasskeyItem は鍵の写しを持つ
        }
    }

    /** 登録済みのメンバーの ID(登録順)。 */
    val memberIds: List<String> get() = members.keys.toList()

    internal val transport: Transport = Transport { r -> handle(r) }

    internal fun links(): ServerLinks = ServerLinks { _, _ -> ServerLink(transport, { false }) {} }

    // ---- 内部 ----

    private fun resp(status: Int, body: String) = HttpResponseData(status, emptyMap(), body.encodeToByteArray())
    private fun err(status: Int, code: String, extra: String = "") =
        resp(status, "{\"error\":{\"code\":\"$code\",\"message\":\"$code\"}$extra}")

    private fun body(r: HttpRequestData): Map<String, Any?> = Json.parse(r.body.decodeToString()).obj("body")

    private fun handle(r: HttpRequestData): HttpResponseData {
        if (!online) throw RuntimeException("loopback offline")
        requestCount++
        val path = r.pathAndQuery.substringBefore('?')
        if (path == "/v1/hello") {
            return resp(
                200,
                "{\"proto\":1,\"min_proto\":1,\"server_id\":\"$serverId\",\"server_version\":\"loopback\"," +
                    "\"restore_epoch\":0,\"restore_id\":\"$RESTORE_ID\",\"restore_declared\":false}",
            )
        }
        if (path.startsWith("/v1/invites/") && path.endsWith("/redeem") && r.method == "POST") return redeem(r, path)
        val device = devices[r.headers["X-GK-Device"]] ?: return err(401, "bad_signature")
        if (device.status != "active") return err(401, "device_revoked")
        val member = members.getValue(device.memberId)
        val item = ITEM_PATH.find(path)
        return when {
            path == "/v1/me" && r.method == "GET" -> me(member, device)
            path == "/v1/restore-declaration" -> err(404, "not_found")
            path == "/v1/sync" && r.method == "GET" -> {
                if (member.status == "pending") return err(403, "member_not_approved")
                if (member.status == "disabled") return err(403, "member_disabled")
                sync(member, r.pathAndQuery)
            }
            item != null && (r.method == "PUT" || r.method == "DELETE") -> {
                if (member.status != "active") return err(403, if (member.status == "pending") "member_not_approved" else "member_disabled")
                val (vaultId, itemId) = item.destructured
                writeItem(member, vaultId, itemId, r)
            }
            path.startsWith("/v1/admin/") -> {
                if (member.role != "admin") return err(403, "not_admin")
                admin(r, path, member)
            }
            else -> err(404, "not_found")
        }
    }

    private fun redeem(r: HttpRequestData, path: String): HttpResponseData {
        val token = path.removePrefix("/v1/invites/").removeSuffix("/redeem")
        val role = invites[token] ?: return err(403, "invite_invalid")
        val o = body(r)
        val dev = o["device"].obj("device")
        val id = o.str("member_id")
        if (role == "admin" && members.values.any { it.role == "admin" }) return err(409, "admin_exists")
        if (id in members || dev.str("id") in devices) return err(409, "exists")
        val kp = o["kdf_params"].obj("kdf_params")
        val status = if (role == "admin") "active" else "pending"
        members[id] = Member(
            id, o.str("display_name"), role, o.str("personal_pk"), o.str("account_auth_pk"), o.str("e_wrap_personal_sk"),
            o.strOrNull("admin_sign_wrap"), o.str("kdf_salt"), kp.long("opslimit"), kp.long("memlimit"), status,
            if (role == "admin") b64(ByteArray(64) { 9 }) else null,
        )
        devices[dev.str("id")] = Device(dev.str("id"), id, dev.str("name"))
        invites.remove(token)
        val v = o["personal_vault"].obj("personal_vault")
        val vaultId = v.str("id")
        append(id) { s -> "{\"seq\":$s,\"kind\":\"vault\",\"vault\":{\"id\":\"$vaultId\",\"kind\":\"personal\",\"meta_blob\":\"${v.str("meta_blob")}\",\"created_at\":1}}" }
        append(id) { s ->
            "{\"seq\":$s,\"kind\":\"membership\",\"membership\":{\"vault_id\":\"$vaultId\",\"member_id\":\"$id\",\"role\":\"editor\",\"key_generation\":1}}"
        }
        append(id) { s ->
            "{\"seq\":$s,\"kind\":\"key_wrap\",\"key_wrap\":{\"vault_id\":\"$vaultId\",\"member_id\":\"$id\",\"key_generation\":1,\"wrapped_vk\":\"${v.str("wrapped_vk")}\"}}"
        }
        return resp(
            201,
            "{\"role\":\"$role\",\"member_id\":\"$id\",\"device_id\":\"${dev.str("id")}\",\"personal_vault_id\":\"$vaultId\",\"status\":\"$status\"}",
        )
    }

    private fun memberJson(m: Member) =
        "{\"id\":\"${m.id}\",\"display_name\":${Json.quote(m.displayName)},\"role\":\"${m.role}\",\"personal_pk\":\"${m.personalPk}\"," +
            "\"account_auth_pk\":\"${m.accountAuthPk}\",\"approval_sig\":${m.approvalSig?.let { "\"$it\"" } ?: "null"}," +
            "\"status\":\"${m.status}\",\"created_at\":1800000000}"

    private fun deviceJson(d: Device) =
        "{\"id\":\"${d.id}\",\"member_id\":\"${d.memberId}\",\"name\":${Json.quote(d.name)},\"status\":\"${d.status}\",\"last_seen\":null}"

    private fun me(m: Member, d: Device): HttpResponseData = resp(
        200,
        "{\"member\":${memberJson(m)},\"device\":${deviceJson(d)},\"e_wrap_personal_sk\":\"${m.eWrap}\"," +
            "\"admin_sign_wrap\":${m.adminSignWrap?.let { "\"$it\"" } ?: "null"},\"kdf_salt\":\"${m.kdfSalt}\"," +
            "\"kdf_params\":{\"alg\":\"${KdfParams.WIRE_ALG}\",\"opslimit\":${m.kdfOps},\"memlimit\":${m.kdfMem}}}",
    )

    private fun sync(m: Member, pathAndQuery: String): HttpResponseData {
        val since = pathAndQuery.substringAfter("since=", "0").substringBefore('&').toLongOrNull() ?: 0L
        val limit = pathAndQuery.substringAfter("limit=", "200").substringBefore('&').toIntOrNull() ?: 200
        val mine = log.filter { it.seq > since && it.memberId == m.id }
        val page = mine.take(limit)
        val cursor = page.lastOrNull()?.seq ?: since
        return resp(
            200,
            "{\"changes\":[${page.joinToString(",") { it.json }}],\"cursor\":$cursor,\"has_more\":${mine.size > page.size},\"head_seq\":$seq," +
                "\"restore_epoch\":0,\"restore_id\":\"$RESTORE_ID\",\"restore_declared\":false,\"members\":[]}",
        )
    }

    private fun itemJson(vaultId: String, itemId: String, l: Latest) =
        "{\"vault_id\":\"$vaultId\",\"item_id\":\"$itemId\",\"version\":${l.version},\"seq\":${l.seq},\"blob\":\"${l.blob}\"," +
            "\"deleted\":${l.deleted},\"author_member\":\"${l.author}\",\"created_at\":1800000000}"

    private fun writeItem(m: Member, vaultId: String, itemId: String, r: HttpRequestData): HttpResponseData {
        val deleting = r.method == "DELETE"
        val base = if (deleting) {
            r.pathAndQuery.substringAfter("base_version=", "").substringBefore('&').toLongOrNull() ?: return err(400, "bad_request")
        } else {
            body(r).long("base_version")
        }
        val current = latest[vaultId to itemId]
        if (base != (current?.version ?: 0L)) {
            return current?.let { err(409, "version_conflict", ",\"latest\":${itemJson(vaultId, itemId, it)}") } ?: err(404, "not_found")
        }
        val blob = if (deleting) "" else body(r).str("blob")
        seq++
        val l = Latest(base + 1, seq, blob, deleting, m.id)
        latest[vaultId to itemId] = l
        log += Change(seq, m.id, "{\"seq\":$seq,\"kind\":\"item\",\"vault_id\":\"$vaultId\",\"item\":${itemJson(vaultId, itemId, l)}}")
        return resp(200, "{\"version\":${l.version},\"seq\":${l.seq},\"created_at\":1800000000}")
    }

    private fun admin(r: HttpRequestData, path: String, caller: Member): HttpResponseData = when {
        path == "/v1/admin/status" && r.method == "GET" -> resp(
            200,
            "{\"server_id\":\"$serverId\",\"server_version\":\"loopback\",\"schema_version\":1,\"proto\":1,\"checks\":[]," +
                "\"last_backup\":null,\"last_recovery\":null," +
                (selfCheckJson?.let { "\"self_check\":$it," } ?: "") +
                "\"restore\":{\"restore_epoch\":0,\"restore_id\":\"$RESTORE_ID\",\"base_restore_id\":null,\"head_seq\":null,\"restored_at\":null,\"declared\":false}," +
                "\"members\":[${members.values.joinToString(",") { memberJson(it) }}],\"devices\":[${devices.values.joinToString(",") { deviceJson(it) }}]}",
        )
        path == "/v1/admin/invites" && r.method == "POST" -> {
            issued++
            val token = "loopback-admin-invite-${issued.toString().padStart(4, '0')}"
            invites[token] = "member"
            resp(201, "{\"token\":\"$token\",\"expires_at\":1800086400}")
        }
        path.startsWith("/v1/admin/members/") && path.endsWith("/approve") && r.method == "POST" -> {
            val m = members[path.removePrefix("/v1/admin/members/").removeSuffix("/approve")]
            if (m == null) {
                err(404, "not_found")
            } else {
                m.status = "active"
                m.approvalSig = body(r).strOrNull("approval_sig") ?: m.approvalSig
                resp(200, memberJson(m))
            }
        }
        path.startsWith("/v1/admin/devices/") && path.endsWith("/revoke") && r.method == "POST" -> {
            val d = devices[path.removePrefix("/v1/admin/devices/").removeSuffix("/revoke")]
            when {
                d == null -> err(404, "not_found")
                d.status == "active" && d.memberId == caller.id &&
                    devices.values.count { it.memberId == caller.id && it.status == "active" } == 1 -> err(403, "last_active_device")
                else -> {
                    d.status = "revoked"
                    resp(200, deviceJson(d))
                }
            }
        }
        else -> err(404, "not_found")
    }

    private fun append(memberId: String, json: (Long) -> String) {
        seq++
        log += Change(seq, memberId, json(seq))
    }

    companion object {
        const val DEFAULT_SERVER_ID: String = "0f1e2d3c4b5a69788796a5b4c3d2e1f0"
        private const val RESTORE_ID = "5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a"
        private const val FINGERPRINT = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
        private const val SERVER_URL = "https://loopback.invalid/"
        private val ITEM_PATH = Regex("^/v1/vaults/([^/]+)/items/([^/]+)$")
    }
}
