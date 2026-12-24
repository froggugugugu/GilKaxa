package gkx.app.wiring

import gkx.app.common.Percent
import gkx.app.common.b64
import gkx.app.passkey.PasskeyAuthenticator
import gkx.crypto.KdfParams
import gkx.crypto.Wipe
import gkx.domain.PasskeyItem
import gkx.domain.ServerWriteOutcome
import gkx.domain.ServerWriteRule
import gkx.sync.HttpRequestData
import gkx.sync.HttpResponseData
import gkx.sync.Json
import gkx.sync.Transport
import gkx.sync.list
import gkx.sync.long
import gkx.sync.obj
import gkx.sync.str
import gkx.sync.strOrNull

/**
 * **DEBUG・テスト専用**の、プロセス内で完結する模擬サーバー(本番のアプリから使わない)。
 * Swift のテスト(`apps/ios/Tests`)と XCUITest(T55)が、本物の [AppFactory] / [UnlockedVault] を通信なしで動かすために使う。
 * [AppFactory] の `loopback` を取るコンストラクタに渡す。
 *
 * 契約(`protocol/openapi.yaml`。規約バージョン 2)のうち、導入・解錠・同期・共有・管理画面に要るものを返す:
 * `GET /v1/hello` / `POST /v1/invites/{token}/redeem` / `GET /v1/me` / `GET /v1/sync` / `PUT`・`DELETE /v1/vaults/{v}/items/{i}` /
 * `GET /v1/restore-declaration`(常に 404)/ `GET /v1/admin/status` / `POST /v1/admin/invites` / `POST /v1/admin/members/{id}/approve` /
 * `POST /v1/admin/devices/{id}/revoke`(以後その端末は 401 `device_revoked`。自分に残った最後の有効な端末は 403 `last_active_device`)。
 * 共有(ADR-020): `GET /v1/members` / `POST /v1/vaults` / `PUT`・`DELETE /v1/vaults/{v}/members/{m}` / `POST /v1/vaults/{v}/rotate` /
 * `GET /v1/vaults/{v}/items` / `PUT /v1/admin/roster` / `POST /v1/admin/members/{id}/disable` / `GET /v1/admin/ownerless-vaults` /
 * `PUT /v1/admin/vaults/{v}/owner`。判定順は契約と同じ(権限 403 → 存在 404 → 版 409 → 世代 409。アイテムの書き込みは
 * `gkx.domain.ServerWriteRule` = ベクタ `key_rotation` の `server_write`)。
 *
 * 規約バージョン: 2 と 1 を受ける(それ以外・欠落は 426)。版 1 の要求には共有の保管庫を見せない(同期は個人の保管庫の変更だけ、
 * 共有の保管庫のアイテムへの操作は 403 `not_member`、共有のための口は 426 `unsupported_proto`)。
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

    private class Wrap(val memberId: String, val generation: Long, val wrappedVk: String, val wrappedBy: String?)

    private class Vault(val id: String, val kind: String, var meta: String, var owner: String?) {
        var generation = 1L
        var rotationPending = false

        /** メンバー ID → 役割(`editor` / `viewer`)。 */
        val roles = LinkedHashMap<String, String>()
        val wraps = ArrayList<Wrap>()
    }

    private class Version(
        val version: Long, val seq: Long, val blob: String, val deleted: Boolean, val author: String, val generation: Long, val resealed: Boolean,
    )

    /** 変更ログの 1 件。[memberId] は membership / key_wrap の対象。[snapshot] は書いた時点の JSON(保管庫と現行の membership は読むときに作る)。 */
    private class Change(val seq: Long, val vaultId: String, val kind: String, val memberId: String? = null, val snapshot: String? = null, val removed: Boolean = false)

    private val members = LinkedHashMap<String, Member>()
    private val devices = LinkedHashMap<String, Device>()
    private val invites = HashMap<String, String>() // token -> role
    private val vaults = LinkedHashMap<String, Vault>()
    private val items = HashMap<Pair<String, String>, ArrayList<Version>>()
    private val log = ArrayList<Change>()
    private var seq = 0L
    private var issued = 0
    private var rosterVersion = 0L
    private var rosterJson: String? = null

    /** アイテムの版を受け付けた数(PUT と DELETE)。 */
    val itemWriteCount: Int get() = log.count { it.kind == "item" }

    /**
     * 招待を発行し、招待 QR の文字列(`gkx://invite?...`)を返す。[role] は `admin` か `member`。
     * member 招待の `ak`(管理者の署名公開鍵)は固定の 32 バイト(偽の値)。この招待で入ったメンバーは名簿を検証できないので、
     * 共有の操作はできない(個人の保管庫は使える)。共有を試すときは、管理者の `MemberAdmin.inviteMember` で作った招待を使う。
     */
    fun issueInvite(role: String): String {
        require(role == "admin" || role == "member") { "role は admin か member" }
        issued++
        val token = "loopback-invite-token-${issued.toString().padStart(4, '0')}"
        invites[token] = role
        val ak = if (role == "member") "ak=${Percent.encode(b64(ByteArray(32) { 3 }))}&" else ""
        return "gkx://invite?${ak}fp=${Percent.encode(FINGERPRINT)}&r=$role&sid=$serverId&t=$token&u=${Percent.encode(SERVER_URL)}&v=1"
    }

    /**
     * 承認待ちのメンバーを承認済みにする(管理者の承認操作の代わり)。名簿は変えないので、こうして承認した人には誰も包めない
     * (共有を試すときは、管理者の `MemberAdmin.approve` を使う)。
     */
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

    private fun protoErr(code: String, minProto: Int = MIN_PROTO) = err(426, code, ",\"proto\":$PROTO,\"min_proto\":$minProto")

    private fun body(r: HttpRequestData): Map<String, Any?> = Json.parse(r.body.decodeToString()).obj("body")

    private fun query(r: HttpRequestData, name: String): String? =
        r.pathAndQuery.substringAfter('?', "").split('&').firstOrNull { it.startsWith("$name=") }?.substringAfter('=')

    private fun handle(r: HttpRequestData): HttpResponseData {
        if (!online) throw RuntimeException("loopback offline")
        requestCount++
        val path = r.pathAndQuery.substringBefore('?')
        if (path == "/v1/hello") {
            return resp(
                200,
                "{\"proto\":$PROTO,\"min_proto\":$MIN_PROTO,\"server_id\":\"$serverId\",\"server_version\":\"loopback\"," +
                    "\"restore_epoch\":0,\"restore_id\":\"$RESTORE_ID\",\"restore_declared\":false}",
            )
        }
        val proto = r.headers["X-GK-Proto"]?.trim()?.toIntOrNull() ?: return protoErr("invalid_proto")
        if (proto !in MIN_PROTO..PROTO) return protoErr("unsupported_proto")
        if (path.startsWith("/v1/invites/") && path.endsWith("/redeem") && r.method == "POST") return redeem(r, path)
        val device = devices[r.headers["X-GK-Device"]] ?: return err(401, "bad_signature")
        if (device.status != "active") return err(401, "device_revoked")
        val member = members.getValue(device.memberId)
        val item = ITEM_PATH.find(path)
        val sharing = path == "/v1/vaults" || VAULT_MEMBER_PATH.matches(path) || ROTATE_PATH.matches(path) || VAULT_ITEMS_PATH.matches(path) ||
            path == "/v1/admin/ownerless-vaults" || OWNER_PATH.matches(path)
        // 共有のための口は版 2 だけ(版 1 の端末は鍵の世代・送り主つきの包み・名簿を扱えない)
        if (sharing && proto < 2) return protoErr("unsupported_proto", minProto = 2)
        return when {
            path == "/v1/me" && r.method == "GET" -> me(member, device)
            path == "/v1/restore-declaration" -> err(404, "not_found")
            path == "/v1/sync" && r.method == "GET" -> statusError(member) ?: sync(member, r, proto)
            path == "/v1/members" && r.method == "GET" -> statusError(member) ?: rosterJson?.let { resp(200, it) } ?: err(404, "not_found")
            item != null && (r.method == "PUT" || r.method == "DELETE") -> {
                val (vaultId, itemId) = item.destructured
                statusError(member) ?: writeItem(member, vaultId, itemId, r, proto)
            }
            path.startsWith("/v1/admin/") -> {
                if (member.role != "admin") return err(403, "not_admin")
                admin(r, path, member)
            }
            sharing -> statusError(member) ?: sharing(r, path, member)
            else -> err(404, "not_found")
        }
    }

    private fun statusError(m: Member): HttpResponseData? = when (m.status) {
        "pending" -> err(403, "member_not_approved")
        "disabled" -> err(403, "member_disabled")
        else -> null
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
        val vault = Vault(vaultId, "personal", v.str("meta_blob"), id)
        vault.roles[id] = "editor"
        vault.wraps += Wrap(id, 1, v.str("wrapped_vk"), null)
        vaults[vaultId] = vault
        append(vaultId, "vault")
        append(vaultId, "membership", id)
        appendWrap(vault, vault.wraps.last())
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

    // ---- 同期 ----

    private fun q(s: String?) = s?.let { "\"$it\"" } ?: "null"

    private fun vaultJson(v: Vault) =
        "{\"id\":\"${v.id}\",\"kind\":\"${v.kind}\",\"meta_blob\":\"${v.meta}\",\"created_at\":1,\"owner_member\":${q(v.owner)}," +
            "\"key_generation\":${v.generation},\"rotation_pending\":${v.rotationPending}}"

    private fun membershipJson(v: Vault, memberId: String, role: String, removed: Boolean = false) =
        "{\"vault_id\":\"${v.id}\",\"member_id\":\"$memberId\",\"role\":\"$role\"," +
            "\"key_generation\":${v.wraps.filter { it.memberId == memberId }.maxOfOrNull { it.generation } ?: v.generation}" +
            (if (removed) ",\"removed\":true" else "") + "}"

    private fun wrapJson(v: Vault, w: Wrap) =
        "{\"vault_id\":\"${v.id}\",\"member_id\":\"${w.memberId}\",\"key_generation\":${w.generation},\"wrapped_vk\":\"${w.wrappedVk}\",\"wrapped_by\":${q(w.wrappedBy)}}"

    private fun append(vaultId: String, kind: String, memberId: String? = null, snapshot: String? = null, removed: Boolean = false) {
        seq++
        log += Change(seq, vaultId, kind, memberId, snapshot, removed)
    }

    private fun appendWrap(v: Vault, w: Wrap) = append(v.id, "key_wrap", w.memberId, wrapJson(v, w))

    /** 呼び出し元に見せる変更の JSON(見せないものは null)。保管庫と現行のメンバーシップは今の状態で返す。 */
    private fun render(c: Change, caller: Member, proto: Int): String? {
        val v = vaults[c.vaultId] ?: return null
        if (proto < 2 && v.kind != "personal") return null
        val isMember = caller.id in v.roles
        val payload = when (c.kind) {
            "vault" -> if (isMember) "\"vault\":${vaultJson(v)}" else null
            "membership" -> when {
                // 外れたことは、本人と残りのメンバーに届く
                c.removed -> if (isMember || c.memberId == caller.id) "\"membership\":${c.snapshot}" else null
                !isMember -> null
                else -> v.roles[c.memberId]?.let { "\"membership\":${membershipJson(v, c.memberId!!, it)}" }
            }
            "key_wrap" -> if (isMember && c.memberId == caller.id && v.wraps.any { wrapJson(v, it) == c.snapshot }) "\"key_wrap\":${c.snapshot}" else null
            else -> if (isMember) "\"item\":${c.snapshot}" else null
        } ?: return null
        return "{\"seq\":${c.seq},\"kind\":\"${c.kind}\",\"vault_id\":\"${c.vaultId}\",$payload}"
    }

    private fun sync(m: Member, r: HttpRequestData, proto: Int): HttpResponseData {
        val since = query(r, "since")?.toLongOrNull() ?: 0L
        val limit = query(r, "limit")?.toIntOrNull() ?: 200
        val mine = log.filter { it.seq > since }.mapNotNull { c -> render(c, m, proto)?.let { c.seq to it } }
        val page = mine.take(limit)
        val more = mine.size > page.size
        // 続きが無ければ、見せない変更の分もカーソルを進める(次の同期で読み直させない)
        val cursor = if (more) page.last().first else seq.coerceAtLeast(since)
        return resp(
            200,
            "{\"changes\":[${page.joinToString(",") { it.second }}],\"cursor\":$cursor,\"has_more\":$more,\"head_seq\":$seq," +
                "\"restore_epoch\":0,\"restore_id\":\"$RESTORE_ID\",\"restore_declared\":false,\"members\":[],\"roster_version\":$rosterVersion}",
        )
    }

    // ---- アイテム ----

    private fun itemJson(vaultId: String, itemId: String, l: Version) =
        "{\"vault_id\":\"$vaultId\",\"item_id\":\"$itemId\",\"version\":${l.version},\"seq\":${l.seq},\"blob\":\"${l.blob}\"," +
            "\"deleted\":${l.deleted},\"author_member\":\"${l.author}\",\"created_at\":1800000000,\"key_generation\":${l.generation},\"resealed\":${l.resealed}}"

    /** 判定順: 権限(403)→ 存在(404)→ `base_version`(409)→ 世代(409)→ 封じ直しの印(400)。 */
    private fun writeItem(m: Member, vaultId: String, itemId: String, r: HttpRequestData, proto: Int): HttpResponseData {
        val vault = vaults[vaultId]
        val role = vault?.roles?.get(m.id)
        if (vault == null || role == null || (proto < 2 && vault.kind != "personal")) return err(403, "not_member")
        if (role != "editor") return err(403, "viewer_cannot_write", ",\"required_role\":\"editor\"")
        val deleting = r.method == "DELETE"
        val o = if (deleting) emptyMap() else body(r)
        val base = if (deleting) query(r, "base_version")?.toLongOrNull() ?: return err(400, "bad_request") else o.long("base_version")
        val generation = if (deleting) vault.generation else (o["key_generation"] as? Long ?: 1L)
        val resealed = o["resealed"] == true
        val versions = items.getOrPut(vaultId to itemId) { ArrayList() }
        val head = versions.lastOrNull()
        val outcome = ServerWriteRule.decide(
            headVersion = head?.version ?: 0L, headDeleted = head?.deleted ?: false, headKeyGeneration = head?.generation ?: 0L,
            baseVersion = base, vaultGeneration = vault.generation, keyGeneration = generation, resealed = resealed, delete = deleting,
        )
        return when (outcome) {
            ServerWriteOutcome.NotFound -> err(404, "not_found")
            ServerWriteOutcome.VersionConflict -> err(409, "version_conflict", ",\"latest\":${itemJson(vaultId, itemId, head!!)}")
            is ServerWriteOutcome.StaleKeyGeneration -> err(409, "stale_key_generation", ",\"key_generation\":${outcome.keyGeneration}")
            ServerWriteOutcome.BadRequest -> err(400, "bad_request")
            is ServerWriteOutcome.Ok -> {
                seq++
                val l = Version(outcome.version, seq, if (deleting) "" else o.str("blob"), deleting, m.id, outcome.storedKeyGeneration, outcome.storedResealed)
                versions += l
                log += Change(seq, vaultId, "item", snapshot = itemJson(vaultId, itemId, l))
                resp(200, "{\"version\":${l.version},\"seq\":${l.seq},\"created_at\":1800000000}")
            }
        }
    }

    // ---- 共有の保管庫(ADR-020) ----

    private fun sharedCount(memberId: String, owned: Boolean) =
        vaults.values.count { it.kind == "shared" && if (owned) it.owner == memberId else memberId in it.roles }

    /** 権限の判定(403): メンバーでない → 持ち主でない → 個人の保管庫。通れば保管庫。 */
    private fun ownedShared(vaultId: String, caller: Member): Pair<Vault?, HttpResponseData?> {
        val v = vaults[vaultId]
        if (v == null || caller.id !in v.roles) return null to err(403, "not_member")
        if (v.owner != caller.id) return null to err(403, "not_owner")
        if (v.kind != "shared") return null to err(403, "personal_vault")
        return v to null
    }

    private fun wrapOk(s: String?) = s != null && s.length == WRAP_V2_B64_CHARS

    private fun sharing(r: HttpRequestData, path: String, caller: Member): HttpResponseData {
        if (path == "/v1/vaults" && r.method == "POST") return createVault(r, caller)
        VAULT_ITEMS_PATH.find(path)?.let { m ->
            if (r.method != "GET") return err(405, "method_not_allowed")
            val v = vaults[m.groupValues[1]]
            if (v == null || caller.id !in v.roles) return err(403, "not_member")
            val after = query(r, "after")
            val limit = query(r, "limit")?.toIntOrNull() ?: 200
            val all = items.filter { it.key.first == v.id && it.value.isNotEmpty() && (after == null || it.key.second > after) }
                .map { it.key.second to it.value.last() }.sortedBy { it.first }
            val page = all.take(limit)
            return resp(200, "{\"items\":[${page.joinToString(",") { itemJson(v.id, it.first, it.second) }}],\"has_more\":${all.size > page.size}}")
        }
        ROTATE_PATH.find(path)?.let { m -> return if (r.method == "POST") rotate(r, m.groupValues[1], caller) else err(405, "method_not_allowed") }
        VAULT_MEMBER_PATH.find(path)?.let { m ->
            val (vaultId, memberId) = m.destructured
            return when (r.method) {
                "PUT" -> putVaultMember(r, vaultId, memberId, caller)
                "DELETE" -> deleteVaultMember(vaultId, memberId, caller)
                else -> err(405, "method_not_allowed")
            }
        }
        return err(404, "not_found")
    }

    private fun createVault(r: HttpRequestData, caller: Member): HttpResponseData {
        val o = body(r)
        val id = o.str("id")
        val meta = o.str("meta_blob")
        val wrap = o.strOrNull("wrapped_vk")
        if (!gkx.domain.isCanonicalUuid(id) || (gkx.sync.Wire.unb64(meta)?.size ?: 0) < 40 || !wrapOk(wrap)) return err(400, "bad_request")
        if (id in vaults) return err(409, "already_exists")
        if (sharedCount(caller.id, owned = true) >= VAULT_LIMIT || sharedCount(caller.id, owned = false) >= VAULT_LIMIT) return err(409, "vault_limit_reached")
        val v = Vault(id, "shared", meta, caller.id)
        v.roles[caller.id] = "editor"
        v.wraps += Wrap(caller.id, 1, wrap!!, caller.id)
        vaults[id] = v
        append(id, "vault")
        append(id, "membership", caller.id)
        appendWrap(v, v.wraps.last())
        return resp(201, vaultJson(v))
    }

    private fun putVaultMember(r: HttpRequestData, vaultId: String, memberId: String, caller: Member): HttpResponseData {
        val v = ownedShared(vaultId, caller).let { it.first ?: return it.second!! }
        val target = members[memberId] ?: return err(404, "not_found")
        val o = body(r)
        val role = o.str("role")
        if (role != "editor" && role != "viewer") return err(400, "bad_request")
        val wraps = (o["key_wraps"] as? List<*>)?.map { it.obj("key_wrap") }
        if (memberId in v.roles) {
            // 権限の変更: 包みは付けない。持ち主自身の権限は変えられない
            if (wraps != null || memberId == v.owner) return err(400, "bad_request")
            v.roles[memberId] = role
            append(vaultId, "membership", memberId)
            return resp(200, membershipJson(v, memberId, role))
        }
        val byGen = LinkedHashMap<Long, String>()
        for (w in wraps.orEmpty()) {
            val g = w.long("key_generation")
            val wrapped = w.strOrNull("wrapped_vk")
            if (g < 1 || g > v.generation || g in byGen || !wrapOk(wrapped)) return err(400, "bad_request")
            byGen[g] = wrapped!!
        }
        if (target.status != "active") return err(409, "member_not_active")
        if (v.generation !in byGen) return err(409, "stale_key_generation", ",\"key_generation\":${v.generation}")
        val live = items.filter { it.key.first == vaultId }.values.flatten().filter { !it.deleted }.map { it.generation }.distinct().sorted()
        val missing = live.filter { it !in byGen }
        if (missing.isNotEmpty()) return err(409, "key_wraps_missing", ",\"key_generations\":[${missing.joinToString(",")}]")
        if (sharedCount(memberId, owned = false) >= VAULT_LIMIT) return err(409, "vault_limit_reached")
        v.roles[memberId] = role
        val added = byGen.map { (g, w) -> Wrap(memberId, g, w, caller.id) }
        v.wraps += added
        // 途中から入った人に届くよう、保管庫と全員のメンバーシップを新しい seq で積み直す
        append(vaultId, "vault")
        for (id in v.roles.keys) append(vaultId, "membership", id)
        for (w in added) appendWrap(v, w)
        return resp(200, membershipJson(v, memberId, role))
    }

    private fun removeFromVault(v: Vault, memberId: String) {
        val role = v.roles.remove(memberId) ?: return
        val snapshot = membershipJson(v, memberId, role, removed = true)
        v.wraps.removeAll { it.memberId == memberId }
        append(v.id, "membership", memberId, snapshot, removed = true)
    }

    private fun deleteVaultMember(vaultId: String, memberId: String, caller: Member): HttpResponseData {
        val v = vaults[vaultId]
        if (v == null || caller.id !in v.roles) return err(403, "not_member")
        if (memberId != caller.id && v.owner != caller.id) return err(403, "not_owner")
        if (v.kind != "shared") return err(403, "personal_vault")
        if (memberId !in v.roles) return err(404, "not_found")
        if (memberId == v.owner) return err(409, "owner_cannot_leave")
        removeFromVault(v, memberId)
        v.rotationPending = true
        append(vaultId, "vault")
        return resp(200, vaultJson(v))
    }

    /** 判定順: 権限(403)→ 世代(409)→ 除外の対象(409 / 404)→ 包みの宛先(409)。 */
    private fun rotate(r: HttpRequestData, vaultId: String, caller: Member): HttpResponseData {
        val v = ownedShared(vaultId, caller).let { it.first ?: return it.second!! }
        val o = body(r)
        val from = o.long("from_generation")
        val meta = o.str("meta_blob")
        if ((gkx.sync.Wire.unb64(meta)?.size ?: 0) < 40) return err(400, "bad_request")
        val remove = (o["remove_members"] as? List<*>).orEmpty().map { it as? String ?: return err(400, "bad_request") }
        val wraps = o["key_wraps"].list("key_wraps").map { it.obj("key_wrap") }.map { it.str("member_id") to it.strOrNull("wrapped_vk") }
        if (wraps.any { !wrapOk(it.second) }) return err(400, "bad_request")
        if (from != v.generation) return err(409, "stale_key_generation", ",\"key_generation\":${v.generation}")
        if (v.owner in remove) return err(409, "owner_cannot_leave")
        if (remove.any { it !in v.roles }) return err(404, "not_found")
        val remaining = v.roles.keys.filter { it !in remove }.toSet()
        if (wraps.map { it.first }.toSet() != remaining || wraps.size != remaining.size) return err(409, "key_wraps_mismatch")
        for (m in remove) removeFromVault(v, m)
        v.generation++
        v.meta = meta
        v.rotationPending = false
        val added = wraps.map { Wrap(it.first, v.generation, it.second!!, caller.id) }
        v.wraps += added
        append(vaultId, "vault")
        for (id in v.roles.keys) append(vaultId, "membership", id)
        for (w in added) appendWrap(v, w)
        return resp(200, vaultJson(v))
    }

    // ---- 管理 ----

    /** 名簿を保存する(形と版だけを確かめる。署名は検証しない)。保存できなければエラー応答。 */
    private fun storeRoster(roster: Map<String, Any?>, raw: String): HttpResponseData? {
        val version = roster["version"] as? Long ?: return err(400, "bad_request")
        val ids = (roster["members"] as? List<*>).orEmpty().map { it.obj("member").str("member_id") }
        if (ids.isEmpty() || ids != ids.sorted() || ids.toSet().size != ids.size || roster.strOrNull("sig") == null) return err(400, "bad_request")
        if (version <= rosterVersion) return err(409, "roster_version_conflict", ",\"version\":$rosterVersion")
        rosterVersion = version
        rosterJson = raw
        return null
    }

    /** 要求の本文の中の `roster` の JSON(原文のまま保存して配るため、文字列から切り出す)。 */
    private fun rawRoster(r: HttpRequestData): String? {
        val text = r.body.decodeToString()
        val i = text.indexOf("\"roster\":")
        return if (i < 0) null else text.substring(i + 9, text.lastIndexOf('}'))
    }

    private fun admin(r: HttpRequestData, path: String, caller: Member): HttpResponseData = when {
        path == "/v1/admin/status" && r.method == "GET" -> resp(
            200,
            "{\"server_id\":\"$serverId\",\"server_version\":\"loopback\",\"schema_version\":1,\"proto\":$PROTO,\"checks\":[]," +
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
        path == "/v1/admin/roster" && r.method == "PUT" -> storeRoster(body(r), r.body.decodeToString()) ?: resp(200, rosterJson!!)
        path.startsWith("/v1/admin/members/") && path.endsWith("/approve") && r.method == "POST" -> {
            val m = members[path.removePrefix("/v1/admin/members/").removeSuffix("/approve")]
            val o = body(r)
            val roster = o["roster"] as? Map<*, *>
            when {
                m == null -> err(404, "not_found")
                m.status == "active" && m.approvalSig != null && m.role != "admin" -> resp(200, memberJson(m)) // 冪等(名簿も保存しない)
                else -> {
                    @Suppress("UNCHECKED_CAST")
                    val failed = roster?.let { ro ->
                        val listed = (ro["members"] as? List<*>).orEmpty().any { it.obj("member").let { x -> x.str("member_id") == m.id && x.str("status") == "active" } }
                        if (!listed) err(400, "bad_request") else storeRoster(ro as Map<String, Any?>, rawRoster(r)!!)
                    }
                    failed ?: run {
                        m.status = "active"
                        m.approvalSig = o.strOrNull("approval_sig") ?: m.approvalSig
                        resp(200, memberJson(m))
                    }
                }
            }
        }
        path.startsWith("/v1/admin/members/") && path.endsWith("/disable") && r.method == "POST" -> {
            val m = members[path.removePrefix("/v1/admin/members/").removeSuffix("/disable")]
            @Suppress("UNCHECKED_CAST")
            val roster = body(r)["roster"] as? Map<String, Any?>
            when {
                m == null -> err(404, "not_found")
                m.role == "admin" -> err(409, "cannot_disable_admin")
                m.status == "disabled" -> resp(200, memberJson(m))
                roster == null -> err(400, "bad_request")
                else -> storeRoster(roster, rawRoster(r)!!) ?: run {
                    m.status = "disabled"
                    for (v in vaults.values.filter { it.kind == "shared" && m.id in it.roles }) {
                        removeFromVault(v, m.id)
                        if (v.owner == m.id) v.owner = null
                        v.rotationPending = true
                        append(v.id, "vault")
                    }
                    resp(200, memberJson(m))
                }
            }
        }
        path == "/v1/admin/ownerless-vaults" && r.method == "GET" -> resp(
            200,
            "{\"vaults\":[${vaults.values.filter { it.kind == "shared" && it.owner == null }.joinToString(",") { v ->
                "{\"vault_id\":\"${v.id}\",\"member_ids\":[${v.roles.keys.joinToString(",") { "\"$it\"" }}]}"
            }}]}",
        )
        OWNER_PATH.matches(path) && r.method == "PUT" -> {
            val v = vaults[OWNER_PATH.find(path)!!.groupValues[1]]
            val target = body(r).str("member_id")
            when {
                v == null || v.kind != "shared" || target !in v.roles -> err(404, "not_found")
                v.owner != null -> err(409, "owner_exists")
                members[target]?.status != "active" -> err(409, "member_not_active")
                else -> {
                    v.owner = target
                    v.roles[target] = "editor"
                    append(v.id, "vault")
                    append(v.id, "membership", target)
                    resp(200, vaultJson(v))
                }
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

    companion object {
        const val DEFAULT_SERVER_ID: String = "0f1e2d3c4b5a69788796a5b4c3d2e1f0"
        private const val RESTORE_ID = "5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a"
        private const val FINGERPRINT = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
        private const val SERVER_URL = "https://loopback.invalid/"
        private val ITEM_PATH = Regex("^/v1/vaults/([^/]+)/items/([^/]+)$")
        private val VAULT_ITEMS_PATH = Regex("^/v1/vaults/([^/]+)/items$")
        private val VAULT_MEMBER_PATH = Regex("^/v1/vaults/([^/]+)/members/([^/]+)$")
        private val ROTATE_PATH = Regex("^/v1/vaults/([^/]+)/rotate$")
        private val OWNER_PATH = Regex("^/v1/admin/vaults/([^/]+)/owner$")

        /** 受ける規約バージョン(現行と一つ前)。 */
        private const val PROTO = 2
        private const val MIN_PROTO = 1

        /** 1 人が持ち主になれる・入れる共有の保管庫の数(契約の【仮定】と同じ)。 */
        private const val VAULT_LIMIT = 50

        /** 送り主つきの包み(109 バイト)の Base64 の長さ。 */
        private const val WRAP_V2_B64_CHARS = 148
    }
}
