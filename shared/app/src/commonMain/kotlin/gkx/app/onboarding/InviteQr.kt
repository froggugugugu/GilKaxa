package gkx.app.onboarding

import gkx.app.common.Percent
import gkx.app.common.unb64
/** 招待の role(QR の `r`)。 */
enum class InviteRole { ADMIN, MEMBER }

/**
 * 招待 QR の内容(`gkx://invite?v=1&u=<URL>&fp=<SPKI 指紋>&sid=<サーバー ID>&t=<招待トークン>&r=admin|member[&ak=<管理者署名公開鍵>]`。
 * 形式の正は `server/internal/ops/qr.go`。`ak` は member 招待で管理者端末が足す(A.4 手順 1、信頼の起点 A.5)。
 */
data class InviteQr(
    val serverUrl: String,
    /** SPKI 指紋(SHA-256 の標準 Base64、44 文字)。 */
    val fingerprint: String,
    val serverId: String,
    val token: String,
    val role: InviteRole,
    /** 管理者の署名公開鍵(32 バイト)。member 招待では必須、admin 招待では null。 */
    val adminSignPk: ByteArray?,
) {
    override fun equals(other: Any?): Boolean = other is InviteQr && serverUrl == other.serverUrl && fingerprint == other.fingerprint &&
        serverId == other.serverId && token == other.token && role == other.role && adminSignPk.contentEqualsNullable(other.adminSignPk)

    override fun hashCode(): Int = listOf(serverUrl, fingerprint, serverId, token, role).hashCode() * 31 + (adminSignPk?.contentHashCode() ?: 0)

    /** 招待トークンは秘密に近い(使い切りだが)ので文字列化で出さない。 */
    override fun toString(): String = "InviteQr(serverUrl=$serverUrl, serverId=$serverId, role=$role, token=<redacted>)"
}

private fun ByteArray?.contentEqualsNullable(o: ByteArray?): Boolean = if (this == null || o == null) this == o else contentEquals(o)

enum class InviteQrError {
    NOT_AN_INVITE,
    MALFORMED,
    UNSUPPORTED_VERSION,
    MISSING_SERVER_URL,
    INVALID_SERVER_URL,
    MISSING_FINGERPRINT,
    INVALID_FINGERPRINT,
    MISSING_SERVER_ID,
    MISSING_TOKEN,
    INVALID_TOKEN,
    INVALID_ROLE,
    MISSING_ADMIN_KEY,
    INVALID_ADMIN_KEY,
}

sealed interface InviteQrResult {
    data class Ok(val qr: InviteQr) : InviteQrResult
    data class Invalid(val reason: InviteQrError) : InviteQrResult
}

/** 招待 QR の文字列を厳格に解析する。不正な形式・未知の版・指紋の欠落は拒否(指紋なしでは TLS を固定できない)。 */
object InviteQrParser {
    const val SUPPORTED_VERSION = "1"
    private const val PREFIX = "gkx://invite?"

    fun parse(text: String): InviteQrResult {
        val t = text.trim()
        if (!t.startsWith(PREFIX)) return InviteQrResult.Invalid(InviteQrError.NOT_AN_INVITE)
        val params = parseQuery(t.substring(PREFIX.length)) ?: return fail(InviteQrError.MALFORMED)

        when (params["v"]) {
            null -> return fail(InviteQrError.MALFORMED)
            SUPPORTED_VERSION -> Unit
            else -> return fail(InviteQrError.UNSUPPORTED_VERSION)
        }
        val url = params["u"]?.takeIf { it.isNotEmpty() } ?: return fail(InviteQrError.MISSING_SERVER_URL)
        if (!isHttpsUrl(url)) return fail(InviteQrError.INVALID_SERVER_URL)

        val fp = params["fp"]?.takeIf { it.isNotEmpty() } ?: return fail(InviteQrError.MISSING_FINGERPRINT)
        if (!isFingerprint(fp)) return fail(InviteQrError.INVALID_FINGERPRINT)

        val sid = params["sid"]?.takeIf { it.isNotEmpty() } ?: return fail(InviteQrError.MISSING_SERVER_ID)
        val token = params["t"]?.takeIf { it.isNotEmpty() } ?: return fail(InviteQrError.MISSING_TOKEN)
        if (token.length !in 16..128 || !token.all { it.isLetterOrDigit() && it.code < 128 || it == '-' || it == '_' }) {
            return fail(InviteQrError.INVALID_TOKEN)
        }
        val role = when (params["r"]) {
            "admin" -> InviteRole.ADMIN
            "member" -> InviteRole.MEMBER
            else -> return fail(InviteQrError.INVALID_ROLE)
        }
        var ak: ByteArray? = null
        if (role == InviteRole.MEMBER) {
            val raw = params["ak"]?.takeIf { it.isNotEmpty() } ?: return fail(InviteQrError.MISSING_ADMIN_KEY)
            ak = unb64(raw)?.takeIf { it.size == 32 } ?: return fail(InviteQrError.INVALID_ADMIN_KEY)
        }
        return InviteQrResult.Ok(InviteQr(url, fp, sid, token, role, ak))
    }

    private fun fail(r: InviteQrError) = InviteQrResult.Invalid(r)
}

/** `a=b&c=d` を解析する。キー重複・`=` なし・不正な % は null(曖昧な入力は受けない)。 */
internal fun parseQuery(query: String): Map<String, String>? {
    if (query.isEmpty() || '#' in query) return null
    val out = HashMap<String, String>()
    for (pair in query.split('&')) {
        val i = pair.indexOf('=')
        if (i <= 0) return null
        val k = Percent.decode(pair.substring(0, i)) ?: return null
        val v = Percent.decode(pair.substring(i + 1)) ?: return null
        if (out.put(k, v) != null) return null
    }
    return out
}

internal fun isHttpsUrl(url: String): Boolean {
    if (!url.startsWith("https://") || url.any { it.isWhitespace() }) return false
    val authority = url.removePrefix("https://").substringBefore('/')
    return authority.isNotEmpty() && '@' !in authority && !authority.startsWith(":")
}

/** SHA-256 の標準 Base64(44 文字、デコードして 32 バイト)。 */
internal fun isFingerprint(fp: String): Boolean = fp.length == 44 && unb64(fp)?.size == 32
