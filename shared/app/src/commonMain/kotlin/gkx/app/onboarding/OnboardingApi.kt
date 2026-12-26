package gkx.app.onboarding

import gkx.sync.long
import gkx.sync.str
import gkx.sync.obj
import gkx.sync.JsonException
import gkx.sync.Json
import gkx.app.common.unb64
import gkx.app.common.b64
import gkx.crypto.KdfParams
import gkx.crypto.SignedMessages
import gkx.platform.Clock
import gkx.sync.ApiResult
import gkx.sync.CLIENT_PROTO
import gkx.sync.HelloInfo
import gkx.sync.NonceSource
import gkx.sync.RequestSigner
import gkx.sync.SignedCaller
import gkx.sync.enumStr
import gkx.sync.uuid
import gkx.sync.Transport
import gkx.sync.bool
import gkx.sync.nonNegative
import gkx.sync.restoreHex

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
 * 送受信・ヘッダ規約・JSON は `shared/sync` の [SignedCaller] / [Json](同期・管理のクライアントと共通)。
 * サーバーから受け取る ID は正規形の UUID であることを確かめる(違えば `MalformedResponse`)。
 */
class OnboardingApi(
    transport: Transport,
    nonces: NonceSource,
    clock: Clock,
    proto: Int = CLIENT_PROTO,
    isPinFailure: (Throwable) -> Boolean = { false },
) {
    /** 同じ接続の上で、別の口(家族リカバリー)のクライアントを作るために使う。 */
    internal val caller = SignedCaller(transport, nonces, clock, proto, isPinFailure)

    /**
     * `GET /v1/hello`(認証・`X-GK-Proto` なし)。系統の識別子 `restore_*`(付録 B.3a)も契約どおり必須として読む
     * (導入・新端末登録・復旧の直後に、サーバーの `restore_id` をそのまま採用するため)。`restore_id` が正規形でなければ
     * `MalformedResponse`。`server_id` は QR / キットの `sid` と比べるだけなので形は問わない。
     */
    suspend fun hello(): ApiResult<HelloInfo> = call("GET", "/v1/hello", ByteArray(0), signer = null, sendProto = false) { o ->
        HelloInfo(
            o.long("proto").toInt(), o.long("min_proto").toInt(), o.str("server_id"), o.str("server_version"),
            o.nonNegative("restore_epoch"), o.restoreHex("restore_id"), o.bool("restore_declared"),
        )
    }

    /** 登録する端末の署名鍵で署名する([signer] はまだ未登録の端末の署名器)。 */
    suspend fun redeem(token: String, req: RedeemRequest, signer: RequestSigner): ApiResult<RedeemResult> {
        val body = buildString {
            append('{')
            append("\"member_id\":").append(Json.quote(req.memberId))
            append(",\"display_name\":").append(Json.quote(req.displayName))
            append(",\"personal_pk\":").append(Json.quote(b64(req.personalPk)))
            append(",\"account_auth_pk\":").append(Json.quote(b64(req.accountAuthPk)))
            append(",\"kdf_salt\":").append(Json.quote(b64(req.kdfSalt)))
            append(",\"kdf_params\":").append(kdfParamsJson(req.kdfParams))
            append(",\"e_wrap_personal_sk\":").append(Json.quote(b64(req.eWrapPersonalSk)))
            req.adminSignWrap?.let { append(",\"admin_sign_wrap\":").append(Json.quote(b64(it))) }
            append(",\"recovery_wrap\":").append(Json.quote(b64(req.recoveryWrap)))
            append(",\"recovery_auth_pk\":").append(Json.quote(b64(req.recoveryAuthPk)))
            append(",\"device\":").append(deviceJson(req.deviceId, req.deviceSignPk, req.deviceName))
            append(",\"personal_vault\":{\"id\":").append(Json.quote(req.personalVaultId))
            append(",\"meta_blob\":").append(Json.quote(b64(req.vaultMetaBlob)))
            append(",\"wrapped_vk\":").append(Json.quote(b64(req.wrappedVk))).append('}')
            append('}')
        }.encodeToByteArray()
        return call("POST", "/v1/invites/$token/redeem", body, signer, sendProto = true) { o ->
            RedeemResult(o.enumStr("role", MEMBER_ROLES), o.uuid("member_id"), o.uuid("device_id"), o.uuid("personal_vault_id"), o.enumStr("status", MEMBER_STATUSES))
        }
    }

    /** 署名なし(付録 A.4。AK を導出する前なので署名できない)。 */
    suspend fun challenge(memberId: String): ApiResult<ChallengeInfo> {
        val body = "{\"member_id\":${Json.quote(memberId)}}".encodeToByteArray()
        return call("POST", "/v1/auth/challenge", body, signer = null, sendProto = true) { o ->
            val challenge = o.str("challenge")
            if (unb64(challenge)?.size != 32) throw JsonException("challenge は 32 バイトの Base64")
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
        val body = ("{\"member_id\":${Json.quote(memberId)},\"challenge\":${Json.quote(challengeB64)}," +
            "\"signature\":${Json.quote(signatureB64)},\"device\":${deviceJson(deviceId, deviceSignPk, deviceName)}}").encodeToByteArray()
        return call("POST", "/v1/auth/enroll-device", body, signer = null, sendProto = true) { o ->
            EnrollResult(o.uuid("device_id"), bytes(o, "e_wrap_personal_sk"), optionalBytes(o, "admin_sign_wrap"), member(o["member"]))
        }
    }

    /**
     * 署名なし(`POST /v1/auth/recovery-challenge`。RC で署名するためのチャレンジと `recovery_wrap` を得る)。
     * 未知の `member_id` にも同じ形の応答が返る(サーバーが偽の値を作る)ので、ここでは区別できない。
     */
    suspend fun recoveryChallenge(memberId: String): ApiResult<RecoveryChallengeInfo> {
        val body = "{\"member_id\":${Json.quote(memberId)}}".encodeToByteArray()
        return call("POST", "/v1/auth/recovery-challenge", body, signer = null, sendProto = true) { o ->
            val challenge = o.str("challenge")
            if (unb64(challenge)?.size != 32) throw JsonException("challenge は 32 バイトの Base64")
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
        val body = ("{\"member_id\":${Json.quote(memberId)},\"challenge\":${Json.quote(challengeB64)}," +
            "\"signature\":${Json.quote(signatureB64)},\"device\":${deviceJson(deviceId, deviceSignPk, deviceName)}," +
            "\"credentials\":${credentialsJson(credentials)}}").encodeToByteArray()
        return call("POST", "/v1/auth/recover", body, signer = null, sendProto = true) { o ->
            RecoverResult(o.uuid("device_id"), member(o["member"]))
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
                append("\"recovery\":{\"recovery_wrap\":").append(Json.quote(b64(it.recoveryWrap)))
                append(",\"recovery_auth_pk\":").append(Json.quote(b64(it.recoveryAuthPk))).append("},")
            }
            append("\"current_auth_sig\":").append(Json.quote(currentAuthSigB64))
            append('}')
        }.encodeToByteArray()
        return call("PUT", "/v1/me/credentials", body, signer, sendProto = true) { o -> member(o) }
    }

    /** 端末署名付き `GET /v1/me`。 */
    suspend fun me(signer: RequestSigner): ApiResult<MeInfo> = call("GET", "/v1/me", ByteArray(0), signer, sendProto = true) { o ->
        MeInfo(member(o["member"]), bytes(o, "e_wrap_personal_sk"), optionalBytes(o, "admin_sign_wrap"), salt(o), kdfParams(o["kdf_params"]))
    }

    // ---- 内部 ----

    private companion object {
        val MEMBER_ROLES = setOf("admin", "member")
        val MEMBER_STATUSES = setOf("pending", "active", "disabled")
    }

    private fun deviceJson(id: String, pk: ByteArray, name: String) = OnboardingJson.device(id, pk, name)

    private fun credentialsJson(c: NewCredentials) = OnboardingJson.credentials(c)

    private fun kdfParamsJson(p: KdfParams) = OnboardingJson.kdfParamsJson(p)

    private fun kdfParams(v: Any?): KdfParams = OnboardingJson.kdfParams(v)

    private fun salt(o: Map<String, Any?>): ByteArray =
        unb64(o.str("kdf_salt"))?.takeIf { it.size == 16 } ?: throw JsonException("kdf_salt は 16 バイトの Base64")

    private fun bytes(o: Map<String, Any?>, k: String): ByteArray = unb64(o.str(k)) ?: throw JsonException("$k: Base64 が不正")

    private fun optionalBytes(o: Map<String, Any?>, k: String): ByteArray? = if (o[k] == null) null else bytes(o, k)

    private fun member(v: Any?): MemberPublicInfo = OnboardingJson.member(v)

    private suspend fun <T> call(
        method: String,
        path: String,
        body: ByteArray,
        signer: RequestSigner?,
        sendProto: Boolean,
        parse: (Map<String, Any?>) -> T,
    ): ApiResult<T> = caller.call(method, path, body, signer, sendProto, parse = parse) // 409(admin_exists など)は BadRequest(409, code)
}

/** 導入の API の JSON の形(端末・資格情報・KDF・メンバー)。家族リカバリーのクライアントも同じ形を使う。 */
internal object OnboardingJson {
    private val MEMBER_ROLES = setOf("admin", "member")
    private val MEMBER_STATUSES = setOf("pending", "active", "disabled")

    fun device(id: String, pk: ByteArray, name: String): String =
        "{\"id\":${Json.quote(id)},\"sign_pk\":${Json.quote(b64(pk))},\"name\":${Json.quote(name)}}"

    fun kdfParamsJson(p: KdfParams): String = "{\"alg\":\"${KdfParams.WIRE_ALG}\",\"opslimit\":${p.opsLimit},\"memlimit\":${p.memLimitBytes}}"

    fun credentials(c: NewCredentials): String = buildString {
        append("{\"kdf_salt\":").append(Json.quote(b64(c.kdfSalt)))
        append(",\"kdf_params\":").append(kdfParamsJson(c.kdfParams))
        append(",\"account_auth_pk\":").append(Json.quote(b64(c.accountAuthPk)))
        append(",\"e_wrap_personal_sk\":").append(Json.quote(b64(c.eWrapPersonalSk)))
        c.adminSignWrap?.let { append(",\"admin_sign_wrap\":").append(Json.quote(b64(it))) }
        append('}')
    }

    /** 形が違えば [JsonException]。 */
    fun kdfParams(v: Any?): KdfParams {
        val o = v.obj("kdf_params")
        if (o.str("alg") != KdfParams.WIRE_ALG) throw JsonException("kdf_params.alg が未知")
        val ops = o.long("opslimit")
        val mem = o.long("memlimit")
        if (ops < 1 || mem < 8192) throw JsonException("kdf_params が範囲外")
        return KdfParams(ops.toULong(), mem)
    }

    fun member(v: Any?): MemberPublicInfo {
        val m = v.obj("member")
        return MemberPublicInfo(m.uuid("id"), m.enumStr("role", MEMBER_ROLES), m.str("personal_pk"), m.enumStr("status", MEMBER_STATUSES))
    }
}
