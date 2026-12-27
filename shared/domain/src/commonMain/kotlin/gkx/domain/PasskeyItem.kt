package gkx.domain

import gkx.crypto.P256
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * パスキー(ADR-019)。秘密鍵 [privateKey] は PKCS#8 の DER(P-256)で、保管庫のアイテムの中に置く。
 * [userHandle] と [credentialId] はサイトが決めたバイト列。配列は保存値そのもの(複製して持つ)。
 * 画面には秘密鍵を出さない。`toString` は中身を出さない。
 */
class PasskeyItem(
    override val name: String,
    /** サイトの識別子(RP ID。例: `example.com`)。 */
    val relyingParty: String,
    val username: String,
    val displayName: String?,
    userHandle: ByteArray,
    credentialId: ByteArray,
    privateKey: ByteArray,
    /** 作成日時(Unix 秒)。分からなければ null。 */
    val createdAt: Long? = null,
    override val conflictOf: String? = null,
    override val tags: List<String> = emptyList(),
) : ItemContent {
    val userHandle: ByteArray = userHandle.copyOf()
    val credentialId: ByteArray = credentialId.copyOf()
    val privateKey: ByteArray = privateKey.copyOf()

    override val type: ItemType get() = ItemType.PASSKEY

    override fun equals(other: Any?): Boolean =
        other is PasskeyItem && name == other.name && relyingParty == other.relyingParty && username == other.username &&
            displayName == other.displayName && userHandle.contentEquals(other.userHandle) && credentialId.contentEquals(other.credentialId) &&
            privateKey.contentEquals(other.privateKey) && createdAt == other.createdAt && conflictOf == other.conflictOf && tags == other.tags

    override fun hashCode(): Int = listOf(name, relyingParty, username, displayName, credentialId.contentHashCode(), createdAt).hashCode()

    override fun toString(): String = "PasskeyItem(<redacted>)"

    companion object {
        /** WebAuthn の上限(ユーザーハンドルは 64 バイト、クレデンシャル ID は 1023 バイト)。 */
        const val MAX_USER_HANDLE = 64
        const val MAX_CREDENTIAL_ID = 1023
        const val MAX_PRIVATE_KEY = 512
    }
}

/**
 * PKCS#8 の DER が P-256 の鍵の入れ物として読めるかの形だけの検査(ADR-019 (b))。暗号の計算はしない(署名は OS の API。ADR-005)。
 * 読み方は `shared/crypto` の [P256.isAcceptablePkcs8] に 1 つだけ置く(署名のときと同じ判定)。通すのは、版 0・P-256 の識別子・
 * 公開鍵つきの形だけ。公開鍵の無い形(67 バイト)は通さない。鍵の値そのものが正しいかは、署名のときに OS が確かめる。
 */
object Pkcs8P256 {
    fun looksValid(der: ByteArray): Boolean = der.size <= PasskeyItem.MAX_PRIVATE_KEY && P256.isAcceptablePkcs8(der)
}

/** アイテムの JSON に入れるバイト列の表記(標準の Base64・パディングあり。ADR-006)。 */
@OptIn(ExperimentalEncodingApi::class)
internal object ItemBytes {
    fun encode(bytes: ByteArray): String = Base64.encode(bytes)

    /** 不正な表記・正規形でない表記(パディングなし・余分な文字)は null。 */
    fun decode(text: String): ByteArray? {
        val bytes = try {
            Base64.decode(text)
        } catch (e: IllegalArgumentException) {
            return null
        }
        return bytes.takeIf { Base64.encode(it) == text }
    }
}
