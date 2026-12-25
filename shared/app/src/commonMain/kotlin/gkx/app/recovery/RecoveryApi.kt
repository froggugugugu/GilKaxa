package gkx.app.recovery

import gkx.app.common.b64
import gkx.app.common.unb64
import gkx.app.onboarding.MemberPublicInfo
import gkx.app.onboarding.NewCredentials
import gkx.app.onboarding.NewRecovery
import gkx.app.onboarding.OnboardingApi
import gkx.app.onboarding.OnboardingJson
import gkx.app.onboarding.RecoverResult
import gkx.crypto.FamilyShares
import gkx.crypto.KdfParams
import gkx.domain.Roster
import gkx.sync.ApiError
import gkx.sync.ApiResult
import gkx.sync.Json
import gkx.sync.JsonException
import gkx.sync.RequestSigner
import gkx.sync.SignedCaller
import gkx.sync.bytes
import gkx.sync.list
import gkx.sync.long
import gkx.sync.obj
import gkx.sync.str
import gkx.sync.toRoster
import gkx.sync.uuid

/** 家族リカバリーの設定(秘密を含まない)。 */
class RecoveryConfigInfo(val memberId: String, val approverMemberId: String, val version: Long, val createdAt: Long)

/** 自分を承認者に選んだ人の、自分宛ての断片の包み。 */
class ApproverShareInfo(val memberId: String, val version: Long, val approverShare: ByteArray, val createdAt: Long)

class RecoveryConfigView(val config: RecoveryConfigInfo?, val configVersion: Long, val approverFor: List<ApproverShareInfo>)

/** 復旧の要求(秘密を含まない)。[state] は契約の文字列のまま(未知の値は「進行中でない」として扱う)。 */
class RecoveryRequestInfo(
    val id: String,
    val memberId: String,
    val approverMemberId: String,
    val state: String,
    val requestedAt: Long,
    val availableAt: Long,
    val expiresAt: Long,
    val collectedAt: Long?,
)

class RecoveryPendingInfo(val memberId: String, val requestedAt: Long, val availableAt: Long)

class RecoveryUndoInfo(val requestId: String, val completedAt: Long, val expiresAt: Long, val kdfSalt: ByteArray, val kdfParams: KdfParams)

class RecoveryStatusInfo(
    val now: Long,
    val incoming: List<RecoveryRequestInfo>,
    val approved: List<RecoveryRequestInfo>,
    val family: List<RecoveryPendingInfo>,
    /** この端末が取り消せる完了のうち、いちばん新しいもの([undos] の先頭)。 */
    val undo: RecoveryUndoInfo?,
    /** この端末が取り消せる完了(新しい順)。古いサーバーは `undos` を返さないので、[undo] の 1 件だけになる。 */
    val undos: List<RecoveryUndoInfo> = listOfNotNull(undo),
)

/** `collect` の応答。[roster] は形だけ読んだもの(署名の検証は呼び出し側)。[approverPersonalPk] はサーバーの申告(送り主の鍵として使わない)。 */
class RecoveryCollected(
    val memberId: String,
    val approverMemberId: String,
    val approverPersonalPk: ByteArray,
    val ephemeralPk: ByteArray,
    val serverShare: ByteArray,
    val handoffShare: ByteArray,
    val familyWrap: ByteArray,
    val roster: Roster?,
)

/** `PUT /v1/recovery/config` の本文。 */
class RecoveryConfigUpload(
    val version: Long,
    val approverMemberId: String,
    val shareSrvB64: String,
    val approverShareB64: String,
    val familyWrapB64: String,
    val familyAuthPkB64: String,
)

/**
 * 家族リカバリーの API(`/v1/recovery` 配下の 9 本。契約は `protocol/openapi.yaml`。ADR-004 改訂)のクライアント。
 * 送受信・ヘッダ規約・JSON は `shared/sync` の [SignedCaller](同期・導入・管理と共通)。[signer] が null の接続(新しい端末)は、
 * 認証の要らない `collect` / `complete` だけを使う。
 */
class RecoveryApi(private val caller: SignedCaller, private val signer: RequestSigner?) {
    /** 導入の接続([OnboardingApi])の上に作る(同じ固定済みの接続を使う)。 */
    constructor(onboarding: OnboardingApi, signer: RequestSigner?) : this(onboarding.caller, signer)

    suspend fun config(): ApiResult<RecoveryConfigView> = signed("GET", "/v1/recovery/config", ByteArray(0), ::configView)

    /** 版が今の版以下なら [ApiError.BadRequest](409, `recovery_config_version_conflict`)。 */
    suspend fun putConfig(c: RecoveryConfigUpload, currentAuthSigB64: String): ApiResult<RecoveryConfigInfo> {
        val body = ("{\"version\":${c.version},\"approver_member_id\":${Json.quote(c.approverMemberId)},\"share_srv\":${Json.quote(c.shareSrvB64)}," +
            "\"approver_share\":${Json.quote(c.approverShareB64)},\"family_wrap\":${Json.quote(c.familyWrapB64)}," +
            "\"family_auth_pk\":${Json.quote(c.familyAuthPkB64)},\"current_auth_sig\":${Json.quote(currentAuthSigB64)}}").encodeToByteArray()
        return signed("PUT", "/v1/recovery/config", body, ::configInfo)
    }

    suspend fun deleteConfig(): ApiResult<RecoveryConfigView> = signed("DELETE", "/v1/recovery/config", ByteArray(0), ::configView)

    suspend fun startRequest(requestId: String, memberId: String, ephemeralPk: ByteArray, handoffShare: ByteArray): ApiResult<RecoveryRequestInfo> {
        val body = ("{\"id\":${Json.quote(requestId)},\"member_id\":${Json.quote(memberId)},\"ephemeral_pk\":${Json.quote(b64(ephemeralPk))}," +
            "\"handoff_share\":${Json.quote(b64(handoffShare))}}").encodeToByteArray()
        return signed("POST", "/v1/recovery/requests", body, ::request)
    }

    private fun undoInfo(u: Map<String, Any?>): RecoveryUndoInfo {
        val salt = unb64(u.str("kdf_salt"))?.takeIf { s -> s.size == 16 } ?: throw JsonException("kdf_salt は 16 バイトの Base64")
        return RecoveryUndoInfo(u.uuid("request_id"), u.long("completed_at"), u.long("expires_at"), salt, OnboardingJson.kdfParams(u["kdf_params"]))
    }

    suspend fun status(): ApiResult<RecoveryStatusInfo> = signed("GET", "/v1/recovery/status", ByteArray(0)) { o ->
        val single = (o["undo"] as? Map<*, *>)?.let { undoInfo(it.obj("undo")) }
        // `undos`(任意。新しい順)があればそれを正とし、無ければ `undo` の 1 件
        val all = (o["undos"] as? List<*>)?.map { undoInfo(it.obj("undos")) }?.sortedByDescending { it.completedAt } ?: listOfNotNull(single)
        RecoveryStatusInfo(
            now = o.long("now"),
            incoming = o["incoming"].list("incoming").map { request(it.obj("request")) },
            approved = o["approved"].list("approved").map { request(it.obj("request")) },
            family = o["family"].list("family").map { x ->
                val p = x.obj("pending")
                RecoveryPendingInfo(p.uuid("member_id"), p.long("requested_at"), p.long("available_at"))
            },
            undo = all.firstOrNull() ?: single,
            undos = all.ifEmpty { listOfNotNull(single) },
        )
    }

    suspend fun cancel(requestId: String): ApiResult<RecoveryRequestInfo> =
        signed("POST", "/v1/recovery/requests/$requestId/cancel", ByteArray(0), ::request)

    /** 認証なし。48 時間より前・停止済み・失効・完了済み・無い ID は、区別なく [ApiError.NotFound]。 */
    suspend fun collect(requestId: String): ApiResult<RecoveryCollected> =
        caller.call("POST", "/v1/recovery/requests/$requestId/collect", ByteArray(0), signer = null) { o ->
            fun sized(k: String, size: Int) = o.bytes(k).also { if (it.size != size) throw JsonException("$k: $size バイトが必要") }
            RecoveryCollected(
                memberId = o.uuid("member_id"),
                approverMemberId = o.uuid("approver_member_id"),
                approverPersonalPk = sized("approver_personal_pk", 32),
                ephemeralPk = sized("ephemeral_pk", 32),
                serverShare = sized("server_share", FamilyShares.SERVER_SEAL_SIZE),
                handoffShare = sized("handoff_share", FamilyShares.HANDOFF_SIZE),
                familyWrap = o.bytes("family_wrap"),
                // 名簿が無い・null の応答では完了しない(呼び出し側が止める)
                roster = (o["roster"] as? Map<*, *>)?.let { it.obj("roster").toRoster() },
            )
        }

    /** 認証なし(署名は本文の `signature` = `K_fr_auth`)。失敗の理由は区別されない(401 `bad_signature`)。 */
    suspend fun complete(
        requestId: String,
        memberId: String,
        signatureB64: String,
        deviceId: String,
        deviceName: String,
        deviceSignPk: ByteArray,
        credentials: NewCredentials,
        recovery: NewRecovery,
    ): ApiResult<RecoverResult> {
        val body = ("{\"member_id\":${Json.quote(memberId)},\"signature\":${Json.quote(signatureB64)}," +
            "\"device\":${OnboardingJson.device(deviceId, deviceSignPk, deviceName)},\"credentials\":${OnboardingJson.credentials(credentials)}," +
            "\"recovery\":{\"recovery_wrap\":${Json.quote(b64(recovery.recoveryWrap))},\"recovery_auth_pk\":${Json.quote(b64(recovery.recoveryAuthPk))}}}")
            .encodeToByteArray()
        return caller.call("POST", "/v1/recovery/requests/$requestId/complete", body, signer = null) { o ->
            RecoverResult(o.uuid("device_id"), OnboardingJson.member(o["member"]))
        }
    }

    /** 取り消せる完了が無い・期限切れ・復旧の時か後に登録された端末からは、区別なく [ApiError.NotFound]。 */
    suspend fun undo(requestId: String, oldAuthSigB64: String): ApiResult<List<String>> {
        val body = "{\"request_id\":${Json.quote(requestId)},\"old_auth_sig\":${Json.quote(oldAuthSigB64)}}".encodeToByteArray()
        return signed("POST", "/v1/recovery/undo", body) { o ->
            o["revoked_device_ids"].list("revoked_device_ids").map { it as? String ?: throw JsonException("revoked_device_ids") }
        }
    }

    private suspend fun <T> signed(method: String, path: String, body: ByteArray, parse: (Map<String, Any?>) -> T): ApiResult<T> {
        val s = signer ?: return ApiResult.Failure(ApiError.Unauthorized("no_device"))
        return caller.call(method, path, body, s, parse = parse)
    }

    private fun configInfo(o: Map<String, Any?>) =
        RecoveryConfigInfo(o.uuid("member_id"), o.uuid("approver_member_id"), o.long("version"), o.long("created_at"))

    private fun configView(o: Map<String, Any?>) = RecoveryConfigView(
        config = (o["config"] as? Map<*, *>)?.let { configInfo(it.obj("config")) },
        configVersion = o.long("config_version"),
        approverFor = o["approver_for"].list("approver_for").map { x ->
            val a = x.obj("approver_for")
            val share = a.bytes("approver_share")
            if (share.size != FamilyShares.APPROVER_SIZE) throw JsonException("approver_share: ${FamilyShares.APPROVER_SIZE} バイトが必要")
            ApproverShareInfo(a.uuid("member_id"), a.long("version"), share, a.long("created_at"))
        },
    )

    private fun request(o: Map<String, Any?>) = RecoveryRequestInfo(
        o.uuid("id"), o.uuid("member_id"), o.uuid("approver_member_id"), o.str("state"),
        o.long("requested_at"), o.long("available_at"), o.long("expires_at"), o["collected_at"] as? Long,
    )
}
