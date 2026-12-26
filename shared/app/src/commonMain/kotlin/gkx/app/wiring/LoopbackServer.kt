package gkx.app.wiring

import gkx.app.common.Percent
import gkx.app.common.b64
import gkx.app.passkey.PasskeyAuthenticator
import gkx.crypto.FamilyShares
import gkx.crypto.KdfParams
import gkx.crypto.SignedMessages
import gkx.crypto.Signer
import gkx.crypto.Wipe
import gkx.domain.PasskeyItem
import gkx.domain.RecoveryRequestAction
import gkx.domain.RecoveryRequestRule
import gkx.domain.RecoveryRequestState
import gkx.domain.ResealAuthorship
import gkx.domain.ServerWriteOutcome
import gkx.domain.ServerWriteRule
import gkx.domain.VersionAuthorship
import gkx.platform.Clock
import gkx.platform.SystemClock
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
 * 家族リカバリー(ADR-004 改訂): `GET`・`PUT`・`DELETE /v1/recovery/config` / `POST /v1/recovery/requests` / `GET /v1/recovery/status` /
 * `POST /v1/recovery/requests/{id}/cancel`・`collect`・`complete` / `POST /v1/recovery/undo`。状態の遷移は `gkx.domain.RecoveryRequestRule`
 * (ベクタ `family_recovery_state`)。48 時間の待機は [advanceClock] で進める。`current_auth_sig`・完了の署名・`old_auth_sig` は実際に検証する。
 * 断片は平文で持つ(本物は `server_secret` 由来の鍵で封じる)。レート制限と通知メールは無い。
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
        var accountAuthPk: String,
        var eWrap: String,
        var adminSignWrap: String?,
        var kdfSalt: String,
        var kdfOps: Long,
        var kdfMem: Long,
        var status: String,
        var approvalSig: String?,
    ) {
        var createdAt: Long = 0

        /** 最後に家族リカバリーで復旧された時刻と、その復旧が取り消された時刻(同期の任意の項目)。 */
        var familyRecoveredAt: Long? = null
        var familyRecoveryUndoneAt: Long? = null
    }

    private class Device(val id: String, val memberId: String, val name: String, val createdAt: Long) {
        var status: String = "active"
        var revokedAt: Long? = null
    }

    private class RecoveryConfig(
        val approverId: String, val version: Long, val shareSrv: ByteArray, val approverShare: String, val familyWrap: String,
        val familyAuthPk: String, val createdAt: Long,
    )

    private class RecoveryRequest(
        val id: String, val memberId: String, val approverId: String, val ephemeralPk: String, val handoffShare: String,
        val startedBy: String, val requestedAt: Long,
    ) {
        var state: String = RecoveryRequestState.WAITING
        var updatedAt: Long = requestedAt
        var collectedAt: Long? = null
    }

    /** 完了の前の資格情報の退避(30 日のあいだ取り消せる)。 */
    private class RecoveryUndo(
        val requestId: String, val memberId: String, val completedAt: Long, val accountAuthPk: String, val eWrap: String,
        val adminSignWrap: String?, val kdfSalt: String, val kdfOps: Long, val kdfMem: Long,
    )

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
        val createdAt: Long,
        /** 封じ直しの版だけ: 最後に内容を変えた版の更新者と日時(前の版から写す。端末は申告しない)。 */
        val originalAuthor: String? = null, val originalCreatedAt: Long? = null,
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
    private val recoveryConfigs = HashMap<String, RecoveryConfig>() // 本人 -> 設定
    private val recoveryConfigVersions = HashMap<String, Long>() // 本人 -> 使った最大の版(設定をやめても下がらない)
    private val recoveryRequests = LinkedHashMap<String, RecoveryRequest>()
    private val recoveryUndos = HashMap<String, ArrayList<RecoveryUndo>>() // 本人 -> 退避(古い順)

    /**
     * サーバーの時計(Unix 秒)。家族リカバリーの待機・失効・取り消しの期限に使う。作ったときの実時刻から始まり、
     * [advanceClock] でだけ進む(自分では進まない。同じ操作の列から同じ結果になる)。アイテムの版の日時には使わない([itemClock])。
     */
    var now: Long = SystemClock.nowEpochMillis() / 1000
        private set

    /**
     * アイテムの版・メンバーの `created_at` と、招待の期限を付ける時計。既定は実時刻(端末の時計と同じ)。
     * 固定の日付にすると、その日付が過去になったときに、端末の時計で数える表示(ゴミ箱の 30 日)が合わなくなる。
     */
    var itemClock: Clock = SystemClock

    /** サーバーの時計を進める(家族リカバリーの 48 時間の待機・7 日の失効・30 日の取り消しの期限の確認用)。 */
    fun advanceClock(seconds: Long) {
        require(seconds >= 0) { "時計は戻せない" }
        now += seconds
    }

    /** 家族リカバリーの要求の数(テストの確認用)。 */
    val recoveryRequestCount: Int get() = recoveryRequests.size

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

    /**
     * テスト用: 要求を処理した**後**に応答を失わせる(true を返した要求は、サーバーには届いたが端末は通信失敗を受け取る)。
     * 引数はメソッドとパス。
     */
    internal var loseResponse: ((String, String) -> Boolean)? = null

    /** テスト用: 成功の応答の本文を書き換える(材料をすり替えるサーバーの役)。引数はパスと本文。 */
    internal var rewriteBody: ((String, String) -> String)? = null

    private fun handle(r: HttpRequestData): HttpResponseData {
        if (!online) throw RuntimeException("loopback offline")
        val res = handleOnline(r)
        val path = r.pathAndQuery.substringBefore('?')
        if (loseResponse?.invoke(r.method, path) == true) throw RuntimeException("loopback: response lost")
        val rewrite = rewriteBody
        return if (rewrite != null && res.status in 200..299) HttpResponseData(res.status, res.headers, rewrite(path, res.body.decodeToString()).encodeToByteArray()) else res
    }

    private fun handleOnline(r: HttpRequestData): HttpResponseData {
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
        // 認証なしの口(新しい端末は、まだ登録されていない)
        RECOVERY_REQUEST_PATH.find(path)?.let { m ->
            val (id, action) = m.destructured
            if (r.method == "POST" && action == "collect") return recoveryCollect(id)
            if (r.method == "POST" && action == "complete") return recoveryComplete(id, r)
        }
        val device = devices[r.headers["X-GK-Device"]] ?: return err(401, "bad_signature")
        val member = members.getValue(device.memberId)
        if (device.status != "active") {
            // 無効化された本人の端末の例外: 自分への進行中の要求を見る・止める、取り消せる完了を見る・取り消すだけ
            val watched = watchedByRevoked(device)
            val undoable = undoableBy(device)
            val cancel = RECOVERY_REQUEST_PATH.find(path)?.takeIf { r.method == "POST" && it.groupValues[2] == "cancel" }
            return when {
                watched.isEmpty() && undoable.isEmpty() -> err(401, "device_revoked")
                path == "/v1/recovery/status" && r.method == "GET" ->
                    resp(200, "{\"now\":$now,\"incoming\":[${watched.joinToString(",") { requestJson(it) }}],\"approved\":[],\"family\":[],${undosJson(device)}}")
                path == "/v1/recovery/undo" && r.method == "POST" && undoable.isNotEmpty() -> undoRecovery(r, member, device)
                cancel != null && watched.isNotEmpty() -> watched.firstOrNull { it.id == cancel.groupValues[1] }?.let { cancelRequest(it) } ?: err(404, "not_found")
                else -> err(401, "device_revoked")
            }
        }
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
            path.startsWith("/v1/recovery/") -> statusError(member) ?: recovery(r, path, member, device)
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
        ).also { it.createdAt = itemClock.nowEpochMillis() / 1000 }
        devices[dev.str("id")] = Device(dev.str("id"), id, dev.str("name"), now)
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
            "\"status\":\"${m.status}\",\"created_at\":${m.createdAt}}"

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
                "\"restore_epoch\":0,\"restore_id\":\"$RESTORE_ID\",\"restore_declared\":false," +
                "\"members\":[${members.values.joinToString(",") { memberJson(it) }}],\"roster_version\":$rosterVersion," +
                "\"recovery_pending\":[${recoveryRequests.values.filter { inProgress(it) }.joinToString(",") {
                    "{\"member_id\":\"${it.memberId}\",\"requested_at\":${it.requestedAt},\"available_at\":${it.requestedAt + RecoveryRequestState.WAIT_SECONDS}}"
                }}],\"family_recovered_at\":${m.familyRecoveredAt ?: "null"},\"family_recovery_undone_at\":${m.familyRecoveryUndoneAt ?: "null"}}",
        )
    }

    // ---- アイテム ----

    private fun itemJson(vaultId: String, itemId: String, l: Version) =
        "{\"vault_id\":\"$vaultId\",\"item_id\":\"$itemId\",\"version\":${l.version},\"seq\":${l.seq},\"blob\":\"${l.blob}\"," +
            "\"deleted\":${l.deleted},\"author_member\":\"${l.author}\",\"created_at\":${l.createdAt},\"key_generation\":${l.generation},\"resealed\":${l.resealed}" +
            (if (l.resealed && l.originalAuthor != null) ",\"original_author_member\":\"${l.originalAuthor}\",\"original_created_at\":${l.originalCreatedAt}" else "") + "}"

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
                // 封じ直しの版には、前の版の元の更新者と日時を写す(封じ直しが続いても、最後に内容を変えた版のものが残る)
                val original = head?.takeIf { outcome.storedResealed }?.let {
                    ResealAuthorship.originalFor(VersionAuthorship(it.author, it.createdAt, it.resealed, it.originalAuthor, it.originalCreatedAt))
                }
                val l = Version(
                    outcome.version, seq, if (deleting) "" else o.str("blob"), deleting, m.id, outcome.storedKeyGeneration, outcome.storedResealed,
                    createdAt = itemClock.nowEpochMillis() / 1000, originalAuthor = original?.authorMember, originalCreatedAt = original?.updatedAt,
                )
                versions += l
                log += Change(seq, vaultId, "item", snapshot = itemJson(vaultId, itemId, l))
                resp(200, "{\"version\":${l.version},\"seq\":${l.seq},\"created_at\":${l.createdAt}}")
            }
        }
    }

    /**
     * 本物のサーバーの 30 日の削除を、時刻を見ずにその場で起こす(テスト用): 最新が削除(tombstone)のアイテムは tombstone だけを残し、
     * それ以外のアイテムは、保管庫の今の世代より古い世代の、最新でない版を消す。消えた版は同期の変更として流れない
     * (すでに受け取った端末には残る。これから同期する端末には届かない)。消した版の数を返す。
     */
    fun purgeExpiredVersions(): Int {
        var purged = 0
        for ((key, versions) in items) {
            val head = versions.lastOrNull() ?: continue
            val generation = vaults[key.first]?.generation ?: continue
            val gone = versions.filter { it !== head && (head.deleted || it.generation < generation) }
            if (gone.isEmpty()) continue
            val seqs = gone.map { it.seq }.toSet()
            versions.removeAll(gone)
            log.removeAll { it.kind == "item" && it.seq in seqs }
            purged += gone.size
        }
        return purged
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
        if (wraps.isEmpty() || wraps.any { !wrapOk(it.second) }) return err(400, "bad_request")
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

    // ---- 家族リカバリー(ADR-004 改訂) ----

    private fun revokeDevice(d: Device) {
        if (d.status != "active") return
        d.status = "revoked"
        d.revokedAt = now
        // この端末が始めた進行中の要求は失効する
        for (q in recoveryRequests.values.filter { it.startedBy == d.id && inProgress(it) }) endRequest(q, RecoveryRequestState.EXPIRED)
    }

    private fun effective(q: RecoveryRequest) = RecoveryRequestState.effective(q.state, q.requestedAt, now)
    private fun inProgress(q: RecoveryRequest) = RecoveryRequestState.isInProgress(effective(q))

    /** 要求を終わらせる。断片を渡した後なら、本人の設定も消す。 */
    private fun endRequest(q: RecoveryRequest, state: String) {
        q.state = state
        q.updatedAt = now
        if (q.collectedAt != null) recoveryConfigs.remove(q.memberId)
    }

    /** 時間で失効した要求を片付ける(断片を渡したまま失効したら設定も消える)。 */
    private fun sweepRecovery() {
        for (q in recoveryRequests.values) {
            val stored = q.state
            if ((stored == RecoveryRequestState.WAITING || stored == RecoveryRequestState.COLLECTED) && effective(q) == RecoveryRequestState.EXPIRED) {
                endRequest(q, RecoveryRequestState.EXPIRED)
            }
        }
        recoveryUndos.values.forEach { l -> l.removeAll { now >= it.completedAt + RecoveryRequestState.UNDO_WINDOW_SECONDS } }
    }

    /** 無効化された端末が見張れる要求: 持ち主への進行中の要求で、無効化が要求の開始の 30 日前より後。 */
    private fun watchedByRevoked(d: Device): List<RecoveryRequest> {
        sweepRecovery()
        val revokedAt = d.revokedAt ?: return emptyList()
        return recoveryRequests.values.filter { it.memberId == d.memberId && inProgress(it) && revokedAt > it.requestedAt - REVOKED_WATCH_SECONDS }
    }

    /**
     * [d] が取り消せる完了(新しい順): 完了の前から有った端末だけ。無効化された端末は、無効化がその完了の時か後のときだけ
     * (契約の「取り消しのための例外」。完了より前に無効化されていた端末は通さない)。
     */
    private fun undoableBy(d: Device): List<RecoveryUndo> {
        sweepRecovery()
        return recoveryUndos[d.memberId].orEmpty().filter { u ->
            d.createdAt < u.completedAt && (d.revokedAt?.let { it >= u.completedAt } ?: true)
        }.sortedByDescending { it.completedAt }
    }

    private fun undoJson(u: RecoveryUndo) =
        "{\"request_id\":\"${u.requestId}\",\"completed_at\":${u.completedAt},\"expires_at\":${u.completedAt + RecoveryRequestState.UNDO_WINDOW_SECONDS}," +
            "\"kdf_salt\":\"${u.kdfSalt}\",\"kdf_params\":{\"alg\":\"${KdfParams.WIRE_ALG}\",\"opslimit\":${u.kdfOps},\"memlimit\":${u.kdfMem}}}"

    /** `status` の `undo`(いちばん新しい 1 件)と `undos`(新しい順)。 */
    private fun undosJson(d: Device): String {
        val all = undoableBy(d)
        return "\"undo\":${all.firstOrNull()?.let(::undoJson) ?: "null"},\"undos\":[${all.joinToString(",", transform = ::undoJson)}]"
    }

    private fun requestJson(q: RecoveryRequest) =
        "{\"id\":\"${q.id}\",\"member_id\":\"${q.memberId}\",\"approver_member_id\":\"${q.approverId}\",\"state\":\"${effective(q)}\"," +
            "\"requested_at\":${q.requestedAt},\"available_at\":${q.requestedAt + RecoveryRequestState.WAIT_SECONDS}," +
            "\"expires_at\":${q.requestedAt + RecoveryRequestState.WAIT_SECONDS + RecoveryRequestState.COLLECT_WINDOW_SECONDS}," +
            "\"updated_at\":${q.updatedAt},\"collected_at\":${q.collectedAt ?: "null"}}"

    private fun configJson(memberId: String, c: RecoveryConfig) =
        "{\"member_id\":\"$memberId\",\"approver_member_id\":\"${c.approverId}\",\"version\":${c.version},\"created_at\":${c.createdAt}}"

    private fun configViewJson(memberId: String): String {
        val mine = recoveryConfigs[memberId]
        val approverFor = recoveryConfigs.filter { it.value.approverId == memberId }.toList().sortedBy { it.first }
        return "{\"config\":${mine?.let { configJson(memberId, it) } ?: "null"},\"config_version\":${recoveryConfigVersions[memberId] ?: 0}," +
            "\"approver_for\":[${approverFor.joinToString(",") { (id, c) ->
                "{\"member_id\":\"$id\",\"version\":${c.version},\"approver_share\":\"${c.approverShare}\",\"created_at\":${c.createdAt}}"
            }}]}"
    }

    /** 名簿に `active` で載っているか(名簿が無ければ false)。 */
    private fun inRoster(vararg memberIds: String): Boolean {
        val roster = rosterJson?.let { Json.parse(it).obj("roster") } ?: return false
        val active = (roster["members"] as? List<*>).orEmpty().map { it.obj("member") }.filter { it.str("status") == "active" }.map { it.str("member_id") }
        return memberIds.all { it in active }
    }

    private fun sized(s: String?, size: Int): ByteArray? = s?.let { gkx.sync.Wire.unb64(it) }?.takeIf { it.size == size }

    private fun verifies(sigB64: String?, message: ByteArray, pkB64: String): Boolean {
        val sig = sized(sigB64, 64) ?: return false
        val pk = sized(pkB64, 32) ?: return false
        return Signer.verify(sig, message, pk)
    }

    private fun recovery(r: HttpRequestData, path: String, caller: Member, device: Device): HttpResponseData {
        sweepRecovery()
        RECOVERY_REQUEST_PATH.find(path)?.let { m ->
            if (r.method != "POST" || m.groupValues[2] != "cancel") return err(404, "not_found")
            val q = recoveryRequests[m.groupValues[1]]
            if (q == null || !(q.memberId == caller.id || q.approverId == caller.id || caller.role == "admin")) return err(404, "not_found")
            return cancelRequest(q)
        }
        return when {
            path == "/v1/recovery/config" && r.method == "GET" -> resp(200, configViewJson(caller.id))
            path == "/v1/recovery/config" && r.method == "PUT" -> putRecoveryConfig(r, caller, device)
            path == "/v1/recovery/config" && r.method == "DELETE" -> {
                removeRecoveryConfig(caller.id)
                resp(200, configViewJson(caller.id))
            }
            path == "/v1/recovery/requests" && r.method == "POST" -> startRecovery(r, caller, device)
            path == "/v1/recovery/status" && r.method == "GET" -> {
                val all = recoveryRequests.values
                val recent = all.filter { it.requestedAt > now - RECENT_SECONDS }
                resp(
                    200,
                    "{\"now\":$now,\"incoming\":[${recent.filter { it.memberId == caller.id }.joinToString(",") { requestJson(it) }}]," +
                        "\"approved\":[${recent.filter { it.approverId == caller.id }.joinToString(",") { requestJson(it) }}]," +
                        "\"family\":[${all.filter { inProgress(it) }.joinToString(",") {
                            "{\"member_id\":\"${it.memberId}\",\"requested_at\":${it.requestedAt},\"available_at\":${it.requestedAt + RecoveryRequestState.WAIT_SECONDS}}"
                        }}],${undosJson(device)}}",
                )
            }
            path == "/v1/recovery/undo" && r.method == "POST" -> undoRecovery(r, caller, device)
            else -> err(404, "not_found")
        }
    }

    /** 設定を消す(待機中の要求は失効する)。 */
    private fun removeRecoveryConfig(memberId: String) {
        recoveryConfigs.remove(memberId)
        for (q in recoveryRequests.values.filter { it.memberId == memberId && inProgress(it) }) endRequest(q, RecoveryRequestState.EXPIRED)
    }

    private fun putRecoveryConfig(r: HttpRequestData, caller: Member, device: Device): HttpResponseData {
        val o = body(r)
        val version = o["version"] as? Long ?: return err(400, "bad_request")
        val approverId = o.strOrNull("approver_member_id") ?: return err(400, "bad_request")
        val shareSrv = sized(o.strOrNull("share_srv"), 32)
        val approverShare = o.strOrNull("approver_share")
        val familyWrap = o.strOrNull("family_wrap")
        val authPk = o.strOrNull("family_auth_pk")
        val wrapSize = if (caller.role == "admin") 104 else 72
        if (version < 1 || approverId == caller.id || shareSrv == null || sized(approverShare, FamilyShares.APPROVER_SIZE) == null ||
            sized(familyWrap, wrapSize) == null || sized(authPk, 32) == null
        ) return err(400, "bad_request")
        val msg = SignedMessages.familyRecoveryConfig(caller.id, device.id, version, approverId, o.str("share_srv"), approverShare!!, familyWrap!!, authPk!!)
        if (!verifies(o.strOrNull("current_auth_sig"), msg, caller.accountAuthPk)) return err(403, "current_auth_invalid")
        val approver = members[approverId] ?: return err(404, "not_found")
        val current = recoveryConfigVersions[caller.id] ?: 0
        if (version <= current) return err(409, "recovery_config_version_conflict", ",\"version\":$current")
        if (approver.status != "active") return err(409, "member_not_active")
        if (!inRoster(caller.id, approverId)) return err(409, "not_in_roster")
        removeRecoveryConfig(caller.id)
        val c = RecoveryConfig(approverId, version, shareSrv, approverShare, familyWrap, authPk, now)
        recoveryConfigs[caller.id] = c
        recoveryConfigVersions[caller.id] = version
        return resp(200, configJson(caller.id, c))
    }

    private fun startRecovery(r: HttpRequestData, caller: Member, device: Device): HttpResponseData {
        val o = body(r)
        val id = o.strOrNull("id")
        val memberId = o.strOrNull("member_id")
        val epk = sized(o.strOrNull("ephemeral_pk"), 32)
        if (id == null || !gkx.domain.isCanonicalUuid(id) || memberId == null || epk == null ||
            sized(o.strOrNull("handoff_share"), FamilyShares.HANDOFF_SIZE) == null || epk.all { it == 0.toByte() }
        ) return err(400, "bad_request")
        val config = recoveryConfigs[memberId]
        if (config == null || config.approverId != caller.id) return err(403, RecoveryRequestRule.NOT_APPROVER)
        if (!inRoster(memberId, caller.id)) return err(409, "not_in_roster")
        if (id in recoveryRequests) return err(409, "already_exists")
        for (q in recoveryRequests.values.filter { it.memberId == memberId }) {
            val out = RecoveryRequestRule.apply(q.state, q.requestedAt, now, RecoveryRequestAction.START)
            if (!out.allowed) return err(if (out.error == RecoveryRequestRule.NOT_APPROVER) 403 else 409, out.error!!)
        }
        recoveryRequests[id] = RecoveryRequest(id, memberId, caller.id, o.str("ephemeral_pk"), o.str("handoff_share"), device.id, now)
        return resp(201, requestJson(recoveryRequests.getValue(id)))
    }

    private fun cancelRequest(q: RecoveryRequest): HttpResponseData {
        val out = RecoveryRequestRule.apply(q.state, q.requestedAt, now, RecoveryRequestAction.CANCEL)
        if (!out.allowed) return err(409, out.error!!)
        if (q.state != RecoveryRequestState.CANCELLED) endRequest(q, RecoveryRequestState.CANCELLED)
        return resp(200, requestJson(q))
    }

    private fun recoveryCollect(id: String): HttpResponseData {
        sweepRecovery()
        val unavailable = err(404, RecoveryRequestRule.NOT_AVAILABLE)
        val q = recoveryRequests[id] ?: return unavailable
        val config = recoveryConfigs[q.memberId] ?: return unavailable
        val member = members[q.memberId]?.takeIf { it.status == "active" } ?: return unavailable
        val out = RecoveryRequestRule.apply(q.state, q.requestedAt, now, RecoveryRequestAction.COLLECT)
        if (!out.allowed) return unavailable
        val epk = sized(q.ephemeralPk, 32) ?: return unavailable
        val seal = FamilyShares.sealServerShare(config.shareSrv, member.id, q.id, epk)
        q.state = out.nextState
        q.updatedAt = now
        if (q.collectedAt == null) q.collectedAt = now
        return resp(
            200,
            "{\"member_id\":\"${q.memberId}\",\"approver_member_id\":\"${q.approverId}\",\"approver_personal_pk\":\"${members.getValue(q.approverId).personalPk}\"," +
                "\"ephemeral_pk\":\"${q.ephemeralPk}\",\"server_share\":\"${b64(seal)}\",\"handoff_share\":\"${q.handoffShare}\"," +
                "\"family_wrap\":\"${config.familyWrap}\",\"roster\":${rosterJson ?: "null"}}",
        )
    }

    private fun recoveryComplete(id: String, r: HttpRequestData): HttpResponseData {
        sweepRecovery()
        val bad = err(401, RecoveryRequestRule.BAD_SIGNATURE)
        val o = body(r)
        val dev = o["device"].obj("device")
        val cred = o["credentials"].obj("credentials")
        val rec = o["recovery"].obj("recovery")
        val kp = cred["kdf_params"].obj("kdf_params")
        val q = recoveryRequests[id] ?: return bad
        if (o.strOrNull("member_id") != q.memberId) return bad
        val config = recoveryConfigs[q.memberId] ?: return bad
        val member = members.getValue(q.memberId)
        if (!RecoveryRequestRule.apply(q.state, q.requestedAt, now, RecoveryRequestAction.COMPLETE).allowed) return bad
        val credCanonical = SignedMessages.credentialsCanonical(
            cred.str("kdf_salt"), KdfParams(kp.long("opslimit").toULong(), kp.long("memlimit")), cred.str("account_auth_pk"),
            cred.str("e_wrap_personal_sk"), cred.strOrNull("admin_sign_wrap"),
        )
        val recCanonical = SignedMessages.recoveryCanonical(rec.str("recovery_wrap"), rec.str("recovery_auth_pk"))
        val msg = SignedMessages.familyRecoveryComplete(q.memberId, q.id, dev.str("id"), dev.str("sign_pk"), credCanonical, recCanonical)
        if (!verifies(o.strOrNull("signature"), msg, config.familyAuthPk)) return bad
        if (member.status == "disabled") return err(403, "member_disabled")
        if (dev.str("id") in devices) return err(409, "already_exists")
        recoveryUndos.getOrPut(member.id) { ArrayList() } += RecoveryUndo(q.id, member.id, now, member.accountAuthPk, member.eWrap, member.adminSignWrap, member.kdfSalt, member.kdfOps, member.kdfMem)
        member.accountAuthPk = cred.str("account_auth_pk")
        member.eWrap = cred.str("e_wrap_personal_sk")
        member.adminSignWrap = cred.strOrNull("admin_sign_wrap")
        member.kdfSalt = cred.str("kdf_salt")
        member.kdfOps = kp.long("opslimit")
        member.kdfMem = kp.long("memlimit")
        devices[dev.str("id")] = Device(dev.str("id"), member.id, dev.str("name"), now)
        q.state = RecoveryRequestState.COMPLETED
        q.updatedAt = now
        member.familyRecoveredAt = now
        member.familyRecoveryUndoneAt = null
        recoveryConfigs.remove(member.id)
        return resp(200, "{\"device_id\":\"${dev.str("id")}\",\"member\":${memberJson(member)}}")
    }

    private fun undoRecovery(r: HttpRequestData, caller: Member, device: Device): HttpResponseData {
        val o = body(r)
        val unavailable = err(404, "recovery_undo_not_available")
        // この端末が取り消せる完了(復旧の時か後に登録された端末からは取り消せない)から、request_id で選ぶ
        val u = undoableBy(device).firstOrNull { it.requestId == o.strOrNull("request_id") } ?: return unavailable
        if (!verifies(o.strOrNull("old_auth_sig"), SignedMessages.familyRecoveryUndo(caller.id, u.requestId, device.id), u.accountAuthPk)) {
            return err(403, "current_auth_invalid")
        }
        caller.accountAuthPk = u.accountAuthPk
        caller.eWrap = u.eWrap
        caller.adminSignWrap = u.adminSignWrap
        caller.kdfSalt = u.kdfSalt
        caller.kdfOps = u.kdfOps
        caller.kdfMem = u.kdfMem
        val revoked = devices.values.filter { it.memberId == caller.id && it.status == "active" && it.createdAt >= u.completedAt }
        revoked.forEach { revokeDevice(it) }
        removeRecoveryConfig(caller.id)
        // その完了と、それより後の完了は、まとめて無かったことになる
        recoveryUndos[caller.id]?.removeAll { it.completedAt >= u.completedAt }
        caller.familyRecoveryUndoneAt = now
        return resp(200, "{\"member\":${memberJson(caller)},\"revoked_device_ids\":[${revoked.joinToString(",") { "\"${it.id}\"" }}]}")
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
            resp(201, "{\"token\":\"$token\",\"expires_at\":${itemClock.nowEpochMillis() / 1000 + INVITE_TTL_SECONDS}}")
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
            "{\"vaults\":[${vaults.values.filter { it.kind == "shared" && it.owner == null && it.roles.isNotEmpty() }.joinToString(",") { v ->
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
                    revokeDevice(d)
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
        private val RECOVERY_REQUEST_PATH = Regex("^/v1/recovery/requests/([^/]+)/(cancel|collect|complete)$")

        /** 無効化された端末が要求を見張れるのは、無効化が要求の開始の 30 日前より後のとき。 */
        /** 招待の期限(発行から 24 時間。この模擬サーバーは期限を判定しない。表示用)。 */
        private const val INVITE_TTL_SECONDS = 24L * 3600

        private const val REVOKED_WATCH_SECONDS = 30L * 24 * 3600

        /** `status` の `incoming` / `approved` に入れる期間(直近 30 日)。 */
        private const val RECENT_SECONDS = 30L * 24 * 3600

        /** 受ける規約バージョン(現行と一つ前)。 */
        private const val PROTO = 2
        private const val MIN_PROTO = 1

        /** 1 人が持ち主になれる・入れる共有の保管庫の数(契約の【仮定】と同じ)。 */
        private const val VAULT_LIMIT = 50

        /** 送り主つきの包み(109 バイト)の Base64 の長さ。 */
        private const val WRAP_V2_B64_CHARS = 148
    }
}
