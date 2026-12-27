package gkx.app.wiring

import gkx.app.common.b64
import gkx.app.common.unb64
import gkx.app.onboarding.InviteRole
import gkx.app.onboarding.KitConnectInfo
import gkx.sync.Json
import gkx.sync.JsonException
import gkx.sync.long
import gkx.sync.obj
import gkx.sync.str
import gkx.sync.strOrNull

/**
 * 導入済みの端末が覚えておく接続情報と識別子(秘密は含まない)。導入の完了時に書き、起動時にこれの有無で「未導入 / 導入済み」を判定する。
 *
 * 保存先はアプリのディレクトリの `account.json`(DB と同じ場所)。【仮定】ARCH §6.1 は ServerPin を Keychain に置くとするが、
 * LocalDb に接続情報の表が無く(storage の main は本タスクの範囲外)、Keychain は一時ディレクトリで判定を閉じられない
 * (テストや再導入で前の値が残る)ため、M1 の暫定としてファイルにした。指紋と `ak` は秘密ではないが、すり替えられると
 * 偽のサーバー・偽の管理者を信頼させられるので、T32 で Keychain(または DB の表)へ移す。
 */
internal class AccountRecord(
    val memberId: String,
    val deviceId: String,
    val role: InviteRole,
    val serverUrl: String,
    val fingerprint: String,
    val serverId: String,
    /** 信頼の起点(管理者の署名公開鍵。A.5)。 */
    val trustedAdminSignPk: ByteArray,
    /** 個人公開鍵(解錠時にサーバーの値と照合する)。 */
    val personalPublicKey: ByteArray,
    val personalVaultId: String?,
    val enrolledAt: Long,
) {
    fun connectInfo(): KitConnectInfo = KitConnectInfo(serverUrl, fingerprint, serverId, memberId, trustedAdminSignPk)

    fun toJson(): String = buildString {
        append("{\"v\":").append(VERSION)
        append(",\"member_id\":").append(Json.quote(memberId))
        append(",\"device_id\":").append(Json.quote(deviceId))
        append(",\"role\":").append(Json.quote(if (role == InviteRole.ADMIN) "admin" else "member"))
        append(",\"server_url\":").append(Json.quote(serverUrl))
        append(",\"fingerprint\":").append(Json.quote(fingerprint))
        append(",\"server_id\":").append(Json.quote(serverId))
        append(",\"admin_sign_pk\":").append(Json.quote(b64(trustedAdminSignPk)))
        append(",\"personal_pk\":").append(Json.quote(b64(personalPublicKey)))
        personalVaultId?.let { append(",\"personal_vault_id\":").append(Json.quote(it)) }
        append(",\"enrolled_at\":").append(enrolledAt)
        append('}')
    }

    override fun toString(): String = "AccountRecord(memberId=$memberId, deviceId=$deviceId, role=$role, serverId=$serverId)"

    companion object {
        const val FILE_NAME = "account.json"
        const val VERSION = 1L

        /** 壊れている・知らない版なら [JsonException]。 */
        fun parse(text: String): AccountRecord {
            val o = Json.parse(text).obj("account")
            if (o.long("v") != VERSION) throw JsonException("account.json の版が未知")
            val role = when (o.str("role")) {
                "admin" -> InviteRole.ADMIN
                "member" -> InviteRole.MEMBER
                else -> throw JsonException("role が未知")
            }
            fun bytes32(k: String) = unb64(o.str(k))?.takeIf { it.size == 32 } ?: throw JsonException("$k は 32 バイトの Base64")
            return AccountRecord(
                o.str("member_id"), o.str("device_id"), role, o.str("server_url"), o.str("fingerprint"), o.str("server_id"),
                bytes32("admin_sign_pk"), bytes32("personal_pk"), o.strOrNull("personal_vault_id"), o.long("enrolled_at"),
            )
        }
    }
}
