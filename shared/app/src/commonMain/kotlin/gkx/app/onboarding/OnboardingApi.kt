package gkx.app.onboarding

import gkx.crypto.KdfParams
import gkx.crypto.SignedMessages
import gkx.platform.Clock
import gkx.sync.ApiError
import gkx.sync.ApiResult
import gkx.sync.CLIENT_PROTO
import gkx.sync.HelloInfo
import gkx.sync.HttpRequestData
import gkx.sync.HttpResponseData
import gkx.sync.NonceSource
import gkx.sync.RequestSigner
import gkx.sync.Transport

/** `POST /v1/invites/{token}/redeem` の本文(`RedeemRequest`)。バイト列は送信時に Base64 にする。 */
class RedeemRequest(
    val memberId: String,
    val displayName: String,
    val personalPk: ByteArray,
    val accountAuthPk: ByteArray,
    val kdfSalt: ByteArray,
    val kdfParams: KdfParams,
    val eWrapPersonalSk: ByteArray,
    val adminSignWrap: ByteArray?,
    val deviceId: String,
    val deviceName: String,
    val deviceSignPk: ByteArray,
    val personalVaultId: String,
    val vaultMetaBlob: ByteArray,
    val wrappedVk: ByteArray,
    /** FR-009: 復旧コード RC 由来(A.2a)。必須。member 72 バイト / admin 104 バイト。 */
    val recoveryWrap: ByteArray,
    val recoveryAuthPk: ByteArray,
)

/** `NewCredentials`(パスワード変更・復旧で置き換える資格情報)。 */
class NewCredentials(
    val kdfSalt: ByteArray,
    val kdfParams: KdfParams,
    val accountAuthPk: ByteArray,
    val eWrapPersonalSk: ByteArray,
    /** 管理者のみ。 */
    val adminSignWrap: ByteArray?,
) {
    /** 署名対象に束縛する canonical(`recover` と `current_auth_sig` で共通。ベクタ `recover_signature`)。 */
    fun canonical(): String = SignedMessages.credentialsCanonical(
        b64(kdfSalt), kdfParams, b64(accountAuthPk), b64(eWrapPersonalSk), adminSignWrap?.let { b64(it) },
    )
}

/** `PUT /v1/me/credentials` の `recovery`(復旧コードの作り直し)。 */
class NewRecovery(val recoveryWrap: ByteArray, val recoveryAuthPk: ByteArray) {
    fun canonical(): String = SignedMessages.recoveryCanonical(b64(recoveryWrap), b64(recoveryAuthPk))
}

class RecoveryChallengeInfo(val challengeB64: String, val expiresAt: Long, val recoveryWrap: ByteArray)

class RecoverResult(val deviceId: String, val member: MemberPublicInfo)

data class RedeemResult(val role: String, val memberId: String, val deviceId: String, val personalVaultId: String, val status: String)

class ChallengeInfo(val challengeB64: String, val expiresAt: Long, val kdfSalt: ByteArray, val kdfParams: KdfParams)

class MemberPublicInfo(val id: String, val role: String, val personalPkB64: String, val status: String)

class EnrollResult(val deviceId: String, val eWrapPersonalSk: ByteArray, val adminSignWrap: ByteArray?, val member: MemberPublicInfo)

class MeInfo(val member: MemberPublicInfo, val eWrapPersonalSk: ByteArray, val adminSignWrap: ByteArray?, val kdfSalt: ByteArray, val kdfParams: KdfParams)

/**
 * 導入系 API(redeem / challenge / enroll-device / me。契約は `protocol/openapi.yaml`)の署名付きクライアント。
 * `shared/sync` の [gkx.sync.ApiClient] には導入用の呼び出しがないため、同じ [Transport] / ヘッダ規約でここに持つ。
 */
class OnboardingApi(
    private val transport: Transport,
    private val nonces: NonceSource,
    private val clock: Clock,
    private val proto: Int = CLIENT_PROTO,
    private val isPinFailure: (Throwable) -> Boolean = { false },
) {
    /** `GET /v1/hello`(認証・`X-GK-Proto` なし)。 */
    suspend fun hello(): ApiResult<HelloInfo> = call("GET", "/v1/hello", ByteArray(0), signer = null, sendProto = false) { o ->
        HelloInfo(o.long("proto").toInt(), o.long("min_proto").toInt(), o.string("server_id"), o.string("server_version"))
    }

    /** 登録する端末の署名鍵で署名する([signer] はまだ未登録の端末の署名器)。 */
    suspend fun redeem(token: String, req: RedeemRequest, signer: RequestSigner): ApiResult<RedeemResult> {
        val body = buildString {
            append('{')
            append("\"member_id\":").append(OJson.quote(req.memberId))
            append(",\"display_name\":").append(OJson.quote(req.displayName))
            append(",\"personal_pk\":").append(OJson.quote(b64(req.personalPk)))
            append(",\"account_auth_pk\":").append(OJson.quote(b64(req.accountAuthPk)))
            append(",\"kdf_salt\":").append(OJson.quote(b64(req.kdfSalt)))
            append(",\"kdf_params\":").append(kdfParamsJson(req.kdfParams))
            append(",\"e_wrap_personal_sk\":").append(OJson.quote(b64(req.eWrapPersonalSk)))
            req.adminSignWrap?.let { append(",\"admin_sign_wrap\":").append(OJson.quote(b64(it))) }
            append(",\"recovery_wrap\":").append(OJson.quote(b64(req.recoveryWrap)))
            append(",\"recovery_auth_pk\":").append(OJson.quote(b64(req.recoveryAuthPk)))
            append(",\"device\":").append(deviceJson(req.deviceId, req.deviceSignPk, req.deviceName))
            append(",\"personal_vault\":{\"id\":").append(OJson.quote(req.personalVaultId))
            append(",\"meta_blob\":").append(OJson.quote(b64(req.vaultMetaBlob)))
            append(",\"wrapped_vk\":").append(OJson.quote(b64(req.wrappedVk))).append('}')
            append('}')
        }.encodeToByteArray()
        return call("POST", "/v1/invites/$token/redeem", body, signer, sendProto = true) { o ->
            RedeemResult(o.string("role"), o.string("member_id"), o.string("device_id"), o.string("personal_vault_id"), o.string("status"))
        }
    }

    /** 署名なし(付録 A.4。AK を導出する前なので署名できない)。 */
    suspend fun challenge(memberId: String): ApiResult<ChallengeInfo> {
        val body = "{\"member_id\":${OJson.quote(memberId)}}".encodeToByteArray()
        return call("POST", "/v1/auth/challenge", body, signer = null, sendProto = true) { o ->
            val challenge = o.string("challenge")
            if (unb64(challenge)?.size != 32) throw JsonFormatException("challenge は 32 バイトの Base64")
            ChallengeInfo(challenge, o.long("expires_at"), salt(o), kdfParams(o["kdf_params"]))
        }
    }

    /** [signatureB64] は account_auth の署名(`SignedMessages.enrollDevice`)。リクエスト自体は署名しない。 */
    suspend fun enrollDevice(
        memberId: String,
        challengeB64: String,
        signatureB64: String,
        deviceId: String,
        deviceName: String,
        deviceSignPk: ByteArray,
    ): ApiResult<EnrollResult> {
        val body = ("{\"member_id\":${OJson.quote(memberId)},\"challenge\":${OJson.quote(challengeB64)}," +
            "\"signature\":${OJson.quote(signatureB64)},\"device\":${deviceJson(deviceId, deviceSignPk, deviceName)}}").encodeToByteArray()
        return call("POST", "/v1/auth/enroll-device", body, signer = null, sendProto = true) { o ->
            EnrollResult(o.string("device_id"), bytes(o, "e_wrap_personal_sk"), optionalBytes(o, "admin_sign_wrap"), member(o["member"]))
        }
    }

    /**
     * 署名なし(`POST /v1/auth/recovery-challenge`。RC で署名するためのチャレンジと `recovery_wrap` を得る)。
     * 未知の `member_id` にも同じ形の応答が返る(サーバーが偽の値を作る)ので、ここでは区別できない。
     */
    suspend fun recoveryChallenge(memberId: String): ApiResult<RecoveryChallengeInfo> {
        val body = "{\"member_id\":${OJson.quote(memberId)}}".encodeToByteArray()
        return call("POST", "/v1/auth/recovery-challenge", body, signer = null, sendProto = true) { o ->
            val challenge = o.string("challenge")
            if (unb64(challenge)?.size != 32) throw JsonFormatException("challenge は 32 バイトの Base64")
            RecoveryChallengeInfo(challenge, o.long("expires_at"), bytes(o, "recovery_wrap"))
        }
    }

    /** `POST /v1/auth/recover`。[signatureB64] は `K_rc_auth` の署名(`SignedMessages.recover`)。リクエスト自体は端末署名しない。 */
    suspend fun recover(
        memberId: String,
        challengeB64: String,
        signatureB64: String,
        deviceId: String,
        deviceName: String,
        deviceSignPk: ByteArray,
        credentials: NewCredentials,
    ): ApiResult<RecoverResult> {
        val body = ("{\"member_id\":${OJson.quote(memberId)},\"challenge\":${OJson.quote(challengeB64)}," +
            "\"signature\":${OJson.quote(signatureB64)},\"device\":${deviceJson(deviceId, deviceSignPk, deviceName)}," +
            "\"credentials\":${credentialsJson(credentials)}}").encodeToByteArray()
        return call("POST", "/v1/auth/recover", body, signer = null, sendProto = true) { o ->
            RecoverResult(o.string("device_id"), member(o["member"]))
        }
    }

    /**
     * 端末署名付き `PUT /v1/me/credentials`。[currentAuthSigB64] は旧 AK の `account_auth` 鍵による署名(`SignedMessages.credentialsChange`。
     * 現在のパスワードを知っている証明)。[credentials] / [recovery] はどちらか一方でも両方でもよい(両方 null は呼ばない)。
     */
    suspend fun updateCredentials(
        credentials: NewCredentials?,
        recovery: NewRecovery?,
        currentAuthSigB64: String,
        signer: RequestSigner,
    ): ApiResult<MemberPublicInfo> {
        require(credentials != null || recovery != null) { "credentials か recovery が要る" }
        val body = buildString {
            append('{')
            credentials?.let { append("\"credentials\":").append(credentialsJson(it)).append(',') }
            recovery?.let {
                append("\"recovery\":{\"recovery_wrap\":").append(OJson.quote(b64(it.recoveryWrap)))
                append(",\"recovery_auth_pk\":").append(OJson.quote(b64(it.recoveryAuthPk))).append("},")
            }
            append("\"current_auth_sig\":").append(OJson.quote(currentAuthSigB64))
            append('}')
        }.encodeToByteArray()
        return call("PUT", "/v1/me/credentials", body, signer, sendProto = true) { o -> member(o) }
    }

    /** 端末署名付き `GET /v1/me`。 */
    suspend fun me(signer: RequestSigner): ApiResult<MeInfo> = call("GET", "/v1/me", ByteArray(0), signer, sendProto = true) { o ->
        MeInfo(member(o["member"]), bytes(o, "e_wrap_personal_sk"), optionalBytes(o, "admin_sign_wrap"), salt(o), kdfParams(o["kdf_params"]))
    }

    // ---- 内部 ----

    private fun deviceJson(id: String, pk: ByteArray, name: String) =
        "{\"id\":${OJson.quote(id)},\"sign_pk\":${OJson.quote(b64(pk))},\"name\":${OJson.quote(name)}}"

    private fun credentialsJson(c: NewCredentials) = buildString {
        append("{\"kdf_salt\":").append(OJson.quote(b64(c.kdfSalt)))
        append(",\"kdf_params\":").append(kdfParamsJson(c.kdfParams))
        append(",\"account_auth_pk\":").append(OJson.quote(b64(c.accountAuthPk)))
        append(",\"e_wrap_personal_sk\":").append(OJson.quote(b64(c.eWrapPersonalSk)))
        c.adminSignWrap?.let { append(",\"admin_sign_wrap\":").append(OJson.quote(b64(it))) }
        append('}')
    }

    private fun kdfParamsJson(p: KdfParams) = "{\"alg\":\"${KdfParams.WIRE_ALG}\",\"opslimit\":${p.opsLimit},\"memlimit\":${p.memLimitBytes}}"

    private fun kdfParams(v: Any?): KdfParams {
        val o = v.asObj("kdf_params")
        if (o.string("alg") != KdfParams.WIRE_ALG) throw JsonFormatException("kdf_params.alg が未知")
        val ops = o.long("opslimit")
        val mem = o.long("memlimit")
        if (ops < 1 || mem < 8192) throw JsonFormatException("kdf_params が範囲外")
        return KdfParams(ops.toULong(), mem)
    }

    private fun salt(o: Map<String, Any?>): ByteArray =
        unb64(o.string("kdf_salt"))?.takeIf { it.size == 16 } ?: throw JsonFormatException("kdf_salt は 16 バイトの Base64")

    private fun bytes(o: Map<String, Any?>, k: String): ByteArray = unb64(o.string(k)) ?: throw JsonFormatException("$k: Base64 が不正")

    private fun optionalBytes(o: Map<String, Any?>, k: String): ByteArray? = if (o[k] == null) null else bytes(o, k)

    private fun member(v: Any?): MemberPublicInfo {
        val m = v.asObj("member")
        return MemberPublicInfo(m.string("id"), m.string("role"), m.string("personal_pk"), m.string("status"))
    }

    private suspend fun <T> call(
        method: String,
        path: String,
        body: ByteArray,
        signer: RequestSigner?,
        sendProto: Boolean,
        parse: (Map<String, Any?>) -> T,
    ): ApiResult<T> {
        val headers = LinkedHashMap<String, String>()
        if (body.isNotEmpty()) headers["Content-Type"] = "application/json"
        headers["Accept"] = "application/json"
        if (sendProto || signer != null) headers["X-GK-Proto"] = proto.toString()
        if (signer != null) {
            val ts = clock.nowEpochMillis() / 1000
            val nonce = nonces.newNonceB64()
            val sig = signer.sign(method, path, body, ts, nonce, proto)
            headers["X-GK-Device"] = signer.deviceId
            headers["X-GK-Ts"] = ts.toString()
            headers["X-GK-Nonce"] = nonce
            headers["X-GK-Sig"] = b64(sig)
        }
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
            in 400..499 -> ApiResult.Failure(ApiError.BadRequest(res.status, code)) // 409(admin_exists など)もここ
            else -> ApiResult.Failure(ApiError.Server(res.status, code))
        }
    }
}
