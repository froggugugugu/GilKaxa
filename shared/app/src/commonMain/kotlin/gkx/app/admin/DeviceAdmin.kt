package gkx.app.admin

import gkx.domain.MemberRole
import gkx.sync.ApiError
import gkx.sync.ApiResult

/** 端末一覧の 1 行(「家族と端末」画面用)。 */
class DeviceListing(val device: AdminDevice, val memberDisplayName: String?, val memberRole: String?)

/**
 * 端末を無効化したときの案内(FR-011)。管理者は他人の個人保管庫を復号できないので、重要アイテムの一覧は出せない。
 * 一覧はメンバー本人の端末で vault 側の `PasswordChangeReview` が作る。管理者側はメンバーに促す文言と、消せないことの案内を返す。
 */
class RevocationGuidance(
    val device: AdminDevice,
    val memberId: String,
    val memberDisplayName: String?,
    /** 管理者がメンバー本人に伝える(または送る)文言。 */
    val passwordChangePrompt: String,
    /** 端末内の暗号化データは消せない旨。 */
    val dataNotErasableNotice: String,
)

object RevocationNotices {
    fun passwordChangePrompt(memberDisplayName: String?): String {
        val who = memberDisplayName?.let { "${it}さん" } ?: "メンバー"
        return "${who}の端末を無効化しました。${who}自身のアプリで、アイテム一覧の上にある「パスワード変更を促す一覧」を開き、" +
            "この端末に保存されていた可能性のあるログインのうち、重要なものからパスワードを変更するよう伝えてください。"
    }

    const val DATA_NOT_ERASABLE: String =
        "無効化したあとも、その端末の中にある暗号化されたデータは消せません。" +
            "マスターパスワードとシークレットキーが漏れていなければ開かれませんが、端末が戻らない場合は重要なパスワードの変更を優先してください。"
}

/**
 * 端末の一覧・無効化(管理者のみ)。クライアント側の判定とサーバーの 403 の両方で守る。
 * 自分に残った最後の有効な端末の無効化は、サーバーが 403 `last_active_device` を返し、[AdminError.LastActiveDevice] にする。
 */
class DeviceAdmin(private val api: AdminApi, private val selfRole: MemberRole) {
    suspend fun devices(): AdminResult<List<DeviceListing>> {
        guard()?.let { return it }
        return api.status().toAdminResult { st ->
            val byId = st.members.associateBy { it.id }
            st.devices.map { DeviceListing(it, byId[it.memberId]?.displayName, byId[it.memberId]?.role) }
        }
    }

    suspend fun revoke(deviceId: String): AdminResult<RevocationGuidance> {
        guard()?.let { return it }
        // 案内に載せるメンバー名のため、先に現在の状態を取る(端末が無ければここで NotFound)
        val st = when (val r = api.status()) {
            is ApiResult.Ok -> r.value
            is ApiResult.Failure -> return adminErr(r.error.toAdmin())
        }
        if (st.devices.none { it.id == deviceId }) return adminErr(AdminError.NotFound)
        return when (val r = api.revokeDevice(deviceId)) {
            is ApiResult.Ok -> {
                val name = st.members.firstOrNull { it.id == r.value.memberId }?.displayName
                AdminResult.Ok(
                    RevocationGuidance(r.value, r.value.memberId, name, RevocationNotices.passwordChangePrompt(name), RevocationNotices.DATA_NOT_ERASABLE),
                )
            }
            is ApiResult.Failure -> adminErr(
                when (val e = r.error) {
                    is ApiError.Forbidden -> if (e.code == "last_active_device") AdminError.LastActiveDevice else AdminError.NotAdmin
                    else -> e.toAdmin()
                },
            )
        }
    }

    private fun guard(): AdminResult.Err? = if (selfRole == MemberRole.ADMIN) null else adminErr(AdminError.NotAdmin)
}
