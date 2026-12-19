package gkx.app.admin

import gkx.app.common.Percent
import gkx.app.common.b64
import gkx.crypto.Signer
import gkx.crypto.Wipe
import gkx.domain.MemberRole
import gkx.sync.ApiError
import gkx.sync.ApiResult

/** 発行した member 招待。[qr] を QR にして新メンバーに見せる(`InviteQrParser` が読める形式)。 */
class MemberInvite(val qr: String, val expiresAt: Long) {
    override fun toString(): String = "MemberInvite(qr=<redacted>, expiresAt=$expiresAt)"
}

/**
 * 直近のパスワード忘却からの復旧(FR-009。管理者の承認は要らないので、管理者はここで知る)。名前はサーバーの一覧から引く
 * (消えたメンバー・端末なら null)。[at] は UNIX 秒(不明なら null)。本人が行っていない復旧なら、キットが漏れた疑いがある。
 */
class RecentRecovery(val at: Long?, val memberId: String?, val memberDisplayName: String?, val deviceId: String?, val deviceName: String?)

/** 承認待ちのメンバー。[fingerprintWords] を本人の端末の表示と対面で読み合わせる。 */
class PendingMember(val member: AdminMember, val fingerprintWords: List<String>)

internal fun ApiError.toAdmin(): AdminError = when (this) {
    is ApiError.Forbidden -> AdminError.NotAdmin
    ApiError.NotFound -> AdminError.NotFound
    else -> AdminError.Api(this)
}

internal fun <T, R> ApiResult<T>.toAdminResult(map: (T) -> R): AdminResult<R> = when (this) {
    is ApiResult.Ok -> AdminResult.Ok(map(value))
    is ApiResult.Failure -> adminErr(error.toAdmin())
}

/**
 * メンバーの招待・承認(管理者のみ。A.4 / A.5)。管理者かどうかは [selfRole] でクライアント側でも判定し、
 * サーバーも 403 を返す(二重)。
 *
 * @param adminSignSeed 管理者の署名鍵の種(32 バイト。`admin_sign_wrap` を AK で開いたもの)。呼び出し側の所有で、ここではゼロ化しない。
 *   管理者以外の端末は null。
 */
class MemberAdmin(
    private val api: AdminApi,
    private val selfRole: MemberRole,
    private val adminSignSeed: ByteArray?,
    private val server: ServerIdentity,
) {
    /** member 招待を発行する。サーバーの招待トークンに管理者署名公開鍵 `ak` を付けて QR の文字列にする。 */
    suspend fun inviteMember(expiresInSeconds: Long? = null): AdminResult<MemberInvite> {
        guard()?.let { return it }
        if (expiresInSeconds != null && expiresInSeconds !in 60..604_800) return adminErr(AdminError.InvalidInput("expires_in"))
        val pk = adminSignPk() ?: return adminErr(AdminError.AdminKeyUnavailable)
        return api.createInvite(expiresInSeconds).toAdminResult { created ->
            MemberInvite(inviteQr(server, created.token, pk), created.expiresAt)
        }
    }

    /**
     * メンバー全員(承認待ち・承認済み・無効を含む。端末が 0 台のメンバーも含む)。サーバーの `GET /v1/admin/status` の `members`
     * (契約の `MemberPublic` の配列)をそのまま返す。並びはサーバーの順。
     */
    suspend fun members(): AdminResult<List<AdminMember>> {
        guard()?.let { return it }
        return api.status().toAdminResult { it.members }
    }

    /** 直近の復旧(`GET /v1/admin/status` の `last_recovery`)。0 件か 1 件の一覧(復旧が一度も無ければ空)。 */
    suspend fun recentRecoveries(): AdminResult<List<RecentRecovery>> {
        guard()?.let { return it }
        return api.status().toAdminResult { st ->
            val r = st.lastRecovery ?: return@toAdminResult emptyList()
            listOf(
                RecentRecovery(
                    at = r.ts,
                    memberId = r.memberId,
                    memberDisplayName = st.members.firstOrNull { it.id == r.memberId }?.displayName,
                    deviceId = r.deviceId,
                    deviceName = st.devices.firstOrNull { it.id == r.deviceId }?.name,
                ),
            )
        }
    }

    /**
     * サーバーのセルフチェックの結果を画面向けの形で返す(`GET /v1/admin/status` の `self_check`。FR-028 #3)。
     * 結果の無いサーバーでは [ServerHealth.NOT_REPORTED]。
     */
    suspend fun serverHealth(): AdminResult<ServerHealth> {
        guard()?.let { return it }
        return api.status().toAdminResult { ServerHealth.from(it.selfCheck) }
    }

    /** 承認待ち(status = pending)のメンバーと、その公開鍵の指紋の単語列。 */
    suspend fun pendingMembers(): AdminResult<List<PendingMember>> {
        guard()?.let { return it }
        return api.status().toAdminResult { st ->
            st.members.filter { it.state == MemberState.PENDING }
                .map { PendingMember(it, PublicKeyFingerprint.words(it.id, it.personalPk)) }
        }
    }

    /**
     * メンバーを承認する。[confirmedFingerprint] は管理者が本人の端末の表示と読み合わせて確認した単語列。
     * 承認の直前にサーバーから公開鍵を取り直し、その指紋が違えば署名しない([AdminError.FingerprintMismatch])。
     */
    suspend fun approve(memberId: String, confirmedFingerprint: String): AdminResult<AdminMember> {
        guard()?.let { return it }
        val seed = adminSignSeed ?: return adminErr(AdminError.AdminKeyUnavailable)
        val st = when (val r = api.status()) {
            is ApiResult.Ok -> r.value
            is ApiResult.Failure -> return adminErr(r.error.toAdmin())
        }
        val m = st.members.firstOrNull { it.id == memberId } ?: return adminErr(AdminError.NotFound)
        if (m.state != MemberState.PENDING || m.approvalSig != null) return adminErr(AdminError.NotPending)
        if (!PublicKeyFingerprint.matches(m.id, m.personalPk, confirmedFingerprint)) return adminErr(AdminError.FingerprintMismatch)
        val sig = Signer.signWithSeed(ApprovalMessage.build(m.id, m.personalPk), seed)
        return api.approve(m.id, sig).toAdminResult { it }
    }

    private fun guard(): AdminResult.Err? = if (selfRole == MemberRole.ADMIN) null else adminErr(AdminError.NotAdmin)

    private fun adminSignPk(): ByteArray? {
        val seed = adminSignSeed ?: return null
        val kp = Signer.keyPairFromSeed(seed)
        Wipe.wipe(kp.secretKey)
        return kp.publicKey
    }

    internal companion object {
        /** `gkx://invite?v=1&u=&fp=&sid=&t=&r=member&ak=`(形式の正は `InviteQrParser` / `server/internal/ops/qr.go`)。 */
        fun inviteQr(server: ServerIdentity, token: String, adminSignPk: ByteArray): String =
            "gkx://invite?v=1&u=${Percent.encode(server.serverUrl)}&fp=${Percent.encode(server.fingerprint)}" +
                "&sid=${Percent.encode(server.serverId)}&t=${Percent.encode(token)}&r=member&ak=${Percent.encode(b64(adminSignPk))}"
    }
}
