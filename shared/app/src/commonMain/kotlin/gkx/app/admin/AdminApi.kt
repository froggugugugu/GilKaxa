package gkx.app.admin

import gkx.sync.long
import gkx.sync.strOrNull
import gkx.sync.str
import gkx.sync.obj
import gkx.sync.JsonException
import gkx.sync.Json
import gkx.app.common.unb64
import gkx.app.common.b64
import gkx.domain.Roster
import gkx.platform.Clock
import gkx.sync.ApiResult
import gkx.sync.CLIENT_PROTO
import gkx.sync.NonceSource
import gkx.sync.RequestSigner
import gkx.sync.SignedCaller
import gkx.sync.enumStr
import gkx.sync.list
import gkx.sync.uuid
import gkx.sync.uuidOrNull
import gkx.sync.Transport
import gkx.sync.RestoreDeclaration
import gkx.sync.bool
import gkx.sync.bytes
import gkx.sync.nonNegative
import gkx.sync.restoreHex

/**
 * 管理 API(`/v1/admin` 配下。契約は `protocol/openapi.yaml`)の署名付きクライアント。サーバーが管理者でなければ 403 を返す。
 * クライアント側の管理者判定は [MemberAdmin] / [DeviceAdmin] が先に行う(両方で守る)。
 * 送受信・JSON は `shared/sync` の [SignedCaller] / [Json](同期・導入のクライアントと共通)。受け取る ID は正規形の UUID であること。
 */
class AdminApi(
    transport: Transport,
    private val signer: RequestSigner,
    nonces: NonceSource,
    clock: Clock,
    proto: Int = CLIENT_PROTO,
    isPinFailure: (Throwable) -> Boolean = { false },
) {
    private val caller = SignedCaller(transport, nonces, clock, proto, isPinFailure)

    suspend fun createInvite(expiresInSeconds: Long? = null): ApiResult<CreatedInvite> {
        val body = if (expiresInSeconds == null) ByteArray(0) else "{\"expires_in\":$expiresInSeconds}".encodeToByteArray()
        return call("POST", "/v1/admin/invites", body) { o -> CreatedInvite(o.str("token"), o.long("expires_at")) }
    }

    /** [roster] は、承認した人を含む新しい版の名簿(ADR-020 判断 3。規約バージョン 2 の管理者の端末は必ず添える)。 */
    suspend fun approve(memberId: String, approvalSig: ByteArray, roster: Roster? = null): ApiResult<AdminMember> {
        val r = roster?.let { ",\"roster\":${rosterJson(it)}" } ?: ""
        val body = "{\"approval_sig\":${Json.quote(b64(approvalSig))}$r}".encodeToByteArray()
        return call("POST", "/v1/admin/members/$memberId/approve", body, ::member)
    }

    /** `PUT /v1/admin/roster`(名簿を新しい版に置き換える)。版が今の版以下なら 409 `roster_version_conflict`。 */
    suspend fun putRoster(roster: Roster): ApiResult<Unit> =
        call("PUT", "/v1/admin/roster", rosterJson(roster).encodeToByteArray()) { }

    /** `POST /v1/admin/members/{m}/disable`(家族を削除する。取り消せない)。[roster] は削除した人を `disabled` で残した新しい版。 */
    suspend fun disableMember(memberId: String, roster: Roster): ApiResult<AdminMember> =
        call("POST", "/v1/admin/members/$memberId/disable", "{\"roster\":${rosterJson(roster)}}".encodeToByteArray(), ::member)

    /** `GET /v1/admin/ownerless-vaults`(持ち主の居ない共有の保管庫と、そのメンバーの ID)。 */
    suspend fun ownerlessVaults(): ApiResult<List<OwnerlessVault>> = call("GET", "/v1/admin/ownerless-vaults", ByteArray(0)) { o ->
        list(o, "vaults").map { x ->
            val v = x.obj("vault")
            OwnerlessVault(v.uuid("vault_id"), v["member_ids"].list("member_ids").map { it as? String ?: throw JsonException("member_ids") }.onEach {
                if (!gkx.domain.isCanonicalUuid(it)) throw JsonException("member_ids: 正規形の UUID が必要")
            })
        }
    }

    /** `PUT /v1/admin/vaults/{v}/owner`(持ち主の居ない共有の保管庫に持ち主を指名する)。 */
    suspend fun appointVaultOwner(vaultId: String, memberId: String): ApiResult<Unit> =
        call("PUT", "/v1/admin/vaults/$vaultId/owner", "{\"member_id\":\"$memberId\"}".encodeToByteArray()) { }

    private fun rosterJson(r: Roster): String = r.members.joinToString(",", "{\"version\":${r.version},\"members\":[", "],\"sig\":${Json.quote(b64(r.signature))}}") {
        "{\"member_id\":\"${it.memberId}\",\"personal_pk\":${Json.quote(b64(it.personalPk))}," +
            "\"display_name\":${Json.quote(it.displayName)},\"status\":\"${it.status.wire}\"}"
    }

    suspend fun revokeDevice(deviceId: String): ApiResult<AdminDevice> =
        call("POST", "/v1/admin/devices/$deviceId/revoke", ByteArray(0), ::device)

    suspend fun status(): ApiResult<AdminStatusInfo> = call("GET", "/v1/admin/status", ByteArray(0)) { o ->
        AdminStatusInfo(
            serverId = o.str("server_id"),
            serverVersion = o.str("server_version"),
            members = list(o, "members").map { member(it.obj("member")) },
            devices = list(o, "devices").map { device(it.obj("device")) },
            lastBackup = (o["last_backup"] as? Map<*, *>)?.let { b ->
                BackupSummary(b["ts"] as? Long, b["ok"] as? Boolean)
            },
            lastRecovery = (o["last_recovery"] as? Map<*, *>)?.let { r ->
                RecoverySummary(r["ts"] as? Long, r.obj("last_recovery").uuidOrNull("member_id"), r.obj("last_recovery").uuidOrNull("device_id"))
            },
            restore = o["restore"]?.let { restoreStatus(it.obj("restore")) },
            selfCheck = selfCheck(o["self_check"]),
        )
    }

    /**
     * `POST /v1/admin/restore-declaration`(付録 B.3a)。[sig] は管理者署名鍵による 64 バイトの署名。
     * サーバーは `meta` との一致だけを確かめ(不一致は 409 `restore_mismatch` / 未復元は 409 `not_restored`)、署名は検証しない。
     */
    suspend fun postRestoreDeclaration(
        serverId: String,
        restoreId: String,
        baseRestoreId: String,
        headSeq: Long,
        declaredAt: Long,
        sig: ByteArray,
    ): ApiResult<RestoreDeclaration> {
        val body = ("{\"server_id\":${Json.quote(serverId)},\"restore_id\":${Json.quote(restoreId)}," +
            "\"base_restore_id\":${Json.quote(baseRestoreId)},\"head_seq\":$headSeq,\"declared_at\":$declaredAt," +
            "\"sig\":${Json.quote(b64(sig))}}").encodeToByteArray()
        return call("POST", "/v1/admin/restore-declaration", body) { o ->
            val s = o.bytes("sig")
            if (s.size != 64) throw JsonException("sig は 64 バイトの Base64")
            RestoreDeclaration(
                o.restoreHex("server_id"), o.restoreHex("restore_id"), o.restoreHex("base_restore_id"),
                o.nonNegative("head_seq"), o.nonNegative("declared_at"), s,
            )
        }
    }

    // ---- 内部 ----

    private fun list(o: Map<String, Any?>, k: String): List<Any?> = o[k].list(k)

    /**
     * `self_check`(FR-028)。補助の情報なので、形が合わなくても管理画面の全体を失敗にしない: 無い・null・オブジェクトでない・
     * `checked_at` が無いときは null(結果なし)。項目は欠けた値を空文字で受け、`ok` が true と明示されたものだけを正常とする
     * (読めない項目を正常として隠さない)。`id` と `code` は未知の値もそのまま通す。
     */
    private fun selfCheck(v: Any?): SelfCheckInfo? {
        val o = v as? Map<*, *> ?: return null
        val checkedAt = o["checked_at"] as? Long ?: return null
        val items = (o["items"] as? List<*>).orEmpty().map { raw ->
            val m = raw as? Map<*, *>
            SelfCheckItemInfo(
                id = m?.get("id") as? String ?: "",
                ok = m?.get("ok") == true,
                code = m?.get("code") as? String ?: "",
                message = m?.get("message") as? String ?: "",
                fix = m?.get("fix") as? String,
            )
        }
        return SelfCheckInfo(checkedAt, o["ok"] == true && items.all { it.ok }, items)
    }

    /** `RestoreStatus`。一度も復元していなければ `restore_epoch` = 0 で、`base_restore_id` / `head_seq` / `restored_at` は null。 */
    private fun restoreStatus(r: Map<String, Any?>): RestoreStatusInfo {
        val base = if (r["base_restore_id"] == null) null else r.restoreHex("base_restore_id")
        val head = if (r["head_seq"] == null) null else r.nonNegative("head_seq")
        val at = if (r["restored_at"] == null) null else r.long("restored_at")
        return RestoreStatusInfo(r.nonNegative("restore_epoch"), r.restoreHex("restore_id"), base, head, at, r.bool("declared"))
    }

    private fun member(m: Map<String, Any?>): AdminMember {
        val pk = unb64(m.str("personal_pk"))?.takeIf { it.size == 32 } ?: throw JsonException("personal_pk は 32 バイトの Base64")
        val sig = m.strOrNull("approval_sig")?.let { unb64(it)?.takeIf { s -> s.size == 64 } ?: throw JsonException("approval_sig は 64 バイトの Base64") }
        val state = when (m.str("status")) {
            "pending" -> MemberState.PENDING
            "active" -> MemberState.ACTIVE
            "disabled" -> MemberState.DISABLED
            else -> throw JsonException("status が未知")
        }
        return AdminMember(m.uuid("id"), m.str("display_name"), m.enumStr("role", setOf("admin", "member")), pk, sig, state, m.long("created_at"))
    }

    private fun device(d: Map<String, Any?>): AdminDevice {
        val active = when (d.str("status")) {
            "active" -> true
            "revoked" -> false
            else -> throw JsonException("端末の status が未知")
        }
        return AdminDevice(d.uuid("id"), d.uuid("member_id"), d.str("name"), active, d["last_seen"] as? Long)
    }

    private suspend fun <T> call(method: String, path: String, body: ByteArray, parse: (Map<String, Any?>) -> T): ApiResult<T> =
        caller.call(method, path, body, signer, parse = parse)
}
