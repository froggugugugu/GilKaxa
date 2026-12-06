package gkx.domain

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
) : ItemContent {
    val userHandle: ByteArray = userHandle.copyOf()
    val credentialId: ByteArray = credentialId.copyOf()
    val privateKey: ByteArray = privateKey.copyOf()

    override val type: ItemType get() = ItemType.PASSKEY

    override fun equals(other: Any?): Boolean =
        other is PasskeyItem && name == other.name && relyingParty == other.relyingParty && username == other.username &&
            displayName == other.displayName && userHandle.contentEquals(other.userHandle) && credentialId.contentEquals(other.credentialId) &&
            privateKey.contentEquals(other.privateKey) && createdAt == other.createdAt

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
 * 確かめるのは、全体が 1 つの SEQUENCE で長さが合っていること、版が 0 であること、アルゴリズムの識別子が
 * 「楕円曲線の公開鍵」+「P-256」であること。鍵の値そのものが正しいかは、署名のときに OS が確かめる。
 */
object Pkcs8P256 {
    // AlgorithmIdentifier { id-ecPublicKey(1.2.840.10045.2.1), prime256v1(1.2.840.10045.3.1.7) } の DER
    private val ALGORITHM = byteArrayOf(
        0x30, 0x13,
        0x06, 0x07, 0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x02, 0x01,
        0x06, 0x08, 0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x03, 0x01, 0x07,
    )
    private val VERSION_0 = byteArrayOf(0x02, 0x01, 0x00)
    private const val MIN_SIZE = 40

    fun looksValid(der: ByteArray): Boolean {
        if (der.size < MIN_SIZE || der.size > PasskeyItem.MAX_PRIVATE_KEY || der[0] != 0x30.toByte()) return false
        // 外側の長さ(短い形か、1〜2 バイトの長い形)が全体と合う
        val first = der[1].toInt() and 0xff
        val (length, header) = when {
            first < 0x80 -> first to 2
            first == 0x81 -> (der[2].toInt() and 0xff) to 3
            first == 0x82 -> (((der[2].toInt() and 0xff) shl 8) or (der[3].toInt() and 0xff)) to 4
            else -> return false
        }
        if (header + length != der.size) return false
        if (!matchesAt(der, header, VERSION_0)) return false
        if (!matchesAt(der, header + VERSION_0.size, ALGORITHM)) return false
        // 続きは鍵の本体を包む OCTET STRING
        val body = header + VERSION_0.size + ALGORITHM.size
        return body < der.size && der[body] == 0x04.toByte()
    }

    private fun matchesAt(data: ByteArray, offset: Int, expected: ByteArray): Boolean {
        if (offset + expected.size > data.size) return false
        for (i in expected.indices) if (data[offset + i] != expected[i]) return false
        return true
    }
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
