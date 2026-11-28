package gkx.app.onboarding

import gkx.crypto.RandomSource
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

@OptIn(ExperimentalEncodingApi::class)
internal fun b64(bytes: ByteArray): String = Base64.encode(bytes)

/** 標準 Base64(パディングあり)。不正は null。 */
@OptIn(ExperimentalEncodingApi::class)
internal fun unb64(text: String): ByteArray? = try {
    Base64.decode(text)
} catch (e: IllegalArgumentException) {
    null
}

/** UUID v4(小文字ハイフン区切り 36 文字)。乱数は注入。 */
internal object Uuids {
    fun random(random: RandomSource): String {
        val b = random.nextBytes(16)
        b[6] = ((b[6].toInt() and 0x0f) or 0x40).toByte()
        b[8] = ((b[8].toInt() and 0x3f) or 0x80).toByte()
        val hex = b.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        return "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-${hex.substring(16, 20)}-${hex.substring(20)}"
    }
}

/** URL のクエリ用の % エンコード / デコード(UTF-8。非予約文字以外をエンコードする)。 */
internal object Percent {
    private const val UNRESERVED = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"

    fun encode(s: String): String {
        val sb = StringBuilder()
        for (b in s.encodeToByteArray()) {
            val c = (b.toInt() and 0xff).toChar()
            if (c in UNRESERVED) sb.append(c) else sb.append('%').append(HEX[(b.toInt() and 0xff) ushr 4]).append(HEX[b.toInt() and 15])
        }
        return sb.toString()
    }

    /** `+` は空白(Go の `url.Values.Encode` と同じ)。不正な % は null。 */
    fun decode(s: String): String? {
        val out = ArrayList<Byte>()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c == '%' -> {
                    if (i + 3 > s.length) return null
                    val hi = HEX.indexOf(s[i + 1].uppercaseChar())
                    val lo = HEX.indexOf(s[i + 2].uppercaseChar())
                    if (hi < 0 || lo < 0) return null
                    out += ((hi shl 4) or lo).toByte()
                    i += 3
                }
                c == '+' -> { out += ' '.code.toByte(); i++ }
                else -> { out.addAll(c.toString().encodeToByteArray().toList()); i++ }
            }
        }
        return try {
            out.toByteArray().decodeToString(throwOnInvalidSequence = true)
        } catch (e: CharacterCodingException) {
            null
        }
    }

    private const val HEX = "0123456789ABCDEF"
}
