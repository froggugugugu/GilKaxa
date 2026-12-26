package gkx.domain

import gkx.crypto.Otp
import gkx.crypto.OtpAlgorithm

/**
 * ワンタイムコードの設定(`otpauth://totp/...` を読んだ結果)。[secret] は共有の秘密そのもの。
 * `toString` は中身を出さない(ログ混入の防止)。
 */
class TotpConfig internal constructor(
    val secret: ByteArray,
    val algorithm: OtpAlgorithm,
    val digits: Int,
    val periodSeconds: Int,
) {
    /** [unixSeconds] の時点のコード(先頭の 0 を落とさない)。時刻は呼び出し側が渡す(決定論)。 */
    fun code(unixSeconds: Long): String = Otp.totp(algorithm, secret, unixSeconds, periodSeconds, digits)

    /** いまのコードが切り替わるまでの秒数(1〜[periodSeconds])。 */
    fun secondsRemaining(unixSeconds: Long): Int = periodSeconds - (unixSeconds % periodSeconds).toInt()

    override fun toString(): String = "TotpConfig(<redacted>)"
}

/**
 * `otpauth://` の URI(Key URI Format)の解析。保存値は URI の文字列そのまま([LoginItem.totp])で、これは読むだけ。
 * 不正な入力は例外にせず null(取り込み・手入力のどちらも外から来る文字列)。
 * 受け付ける範囲: 種類は `totp` だけ(カウンター式は対象外)、`secret` は RFC 4648 の Base32、`digits` は 6〜8、`period` は 1〜[MAX_PERIOD] 秒。
 */
object TotpUri {
    const val MAX_PERIOD = 3600
    const val MAX_SECRET_BYTES = 256
    private const val PREFIX = "otpauth://totp/"
    private const val BASE32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

    fun parse(uri: String): TotpConfig? {
        if (uri.length > ItemSchema.MAX_FIELD || !uri.startsWith(PREFIX, ignoreCase = true)) return null
        val q = uri.indexOf('?')
        if (q < 0) return null
        val params = HashMap<String, String>()
        for (pair in uri.substring(q + 1).substringBefore('#').split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            if (eq <= 0) return null
            val key = pair.substring(0, eq).lowercase()
            val value = percentDecode(pair.substring(eq + 1)) ?: return null
            if (params.put(key, value) != null) return null // 同じ項目が 2 回あると、どちらを使うかが実装で分かれる
        }
        val secret = base32Decode(params["secret"] ?: return null) ?: return null
        val algorithm = params["algorithm"]?.let { OtpAlgorithm.fromWire(it) ?: return null } ?: OtpAlgorithm.DEFAULT
        val digits = params["digits"]?.let { smallInt(it) ?: return null } ?: 6
        val period = params["period"]?.let { smallInt(it) ?: return null } ?: 30
        if (digits !in Otp.MIN_DIGITS..Otp.MAX_DIGITS || period !in 1..MAX_PERIOD) return null
        return TotpConfig(secret, algorithm, digits, period)
    }

    /**
     * 手入力・取り込みの値を保存値(URI)にそろえる。`otpauth://` はそのまま、それ以外は Base32 の秘密とみなして既定(6 桁・30 秒)の URI にする。
     * 読めなければ null。
     */
    fun normalize(input: String): String? {
        val text = input.trim()
        if (text.startsWith("otpauth://", ignoreCase = true)) return if (parse(text) != null) text else null
        val secret = base32Decode(text) ?: return null
        return (PREFIX + "?secret=" + base32Encode(secret)).takeIf { parse(it) != null }
    }

    /**
     * 部品から保存値(URI)を組み立てる(取り込み元が秘密・桁数・周期を別々に渡すとき)。検証はしない([parse] に通るかは呼び出し側が確かめる)。
     * [algorithmName] は英数字だけを通す(それ以外は読めない URI になり、取り込みで値の不正として扱われる)。
     */
    fun build(secret: ByteArray, algorithmName: String, digits: Int, periodSeconds: Int): String {
        val algorithm = algorithmName.takeIf { it.isNotEmpty() && it.all { c -> c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' } } ?: "-"
        return PREFIX + "?secret=" + base32Encode(secret) + "&algorithm=" + algorithm.uppercase() + "&digits=" + digits + "&period=" + periodSeconds
    }

    private fun smallInt(s: String): Int? = if (s.length in 1..4 && s.all { it in '0'..'9' }) s.toInt() else null

    /** `%XX` を戻す(結果は UTF-8 として正しいこと)。`+` は空白にしない(Base32 の値に空白は要らない)。 */
    private fun percentDecode(s: String): String? {
        if ('%' !in s) return s
        val out = ArrayList<Byte>(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '%') {
                if (i + 2 >= s.length) return null
                val hi = s[i + 1].digitToIntOrNull(16) ?: return null
                val lo = s[i + 2].digitToIntOrNull(16) ?: return null
                out += ((hi shl 4) or lo).toByte()
                i += 3
            } else {
                if (c.code > 0x7f) return null
                out += c.code.toByte()
                i++
            }
        }
        return try {
            out.toByteArray().decodeToString(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            null
        }
    }

    /** RFC 4648 の Base32。大文字小文字・空白・`-`・末尾の `=` を許す(各サービスの表示の揺れ)。端数のビットが 0 でない入力は拒否する。 */
    internal fun base32Decode(text: String): ByteArray? {
        val clean = text.filterNot { it == ' ' || it == '-' }.trimEnd('=').uppercase()
        if (clean.isEmpty() || clean.length > MAX_SECRET_BYTES * 8 / 5 + 1) return null
        val out = ByteArray(clean.length * 5 / 8)
        var buffer = 0
        var bits = 0
        var n = 0
        for (c in clean) {
            val v = BASE32.indexOf(c)
            if (v < 0) return null
            buffer = (buffer shl 5) or v
            bits += 5
            if (bits >= 8) {
                bits -= 8
                out[n++] = (buffer ushr bits).toByte()
                buffer = buffer and ((1 shl bits) - 1)
            }
        }
        if (buffer != 0 || bits >= 5 || out.isEmpty() || out.size > MAX_SECRET_BYTES) return null
        return out
    }

    internal fun base32Encode(bytes: ByteArray): String = buildString {
        var buffer = 0
        var bits = 0
        for (b in bytes) {
            buffer = (buffer shl 8) or (b.toInt() and 0xff)
            bits += 8
            while (bits >= 5) {
                bits -= 5
                append(BASE32[(buffer ushr bits) and 31])
            }
            buffer = buffer and ((1 shl bits) - 1)
        }
        if (bits > 0) append(BASE32[(buffer shl (5 - bits)) and 31])
    }
}
