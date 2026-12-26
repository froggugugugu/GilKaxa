package gkx.crypto

/**
 * ワンタイムコードの HMAC の種類(`otpauth://` の `algorithm`)。
 * 名前の解釈はここに閉じる(`shared/crypto` の外でアルゴリズム名を綴らない)。
 */
enum class OtpAlgorithm(val wire: String) {
    SHA1("SHA1"),
    SHA256("SHA256"),
    SHA512("SHA512"),
    ;

    companion object {
        /** `algorithm` が無いときの既定(Key URI Format)。 */
        val DEFAULT: OtpAlgorithm = SHA1

        /** `otpauth://` の `algorithm` の値(大文字小文字を区別しない)。知らない名前は null。 */
        fun fromWire(name: String): OtpAlgorithm? = entries.firstOrNull { it.wire.equals(name, ignoreCase = true) }
    }
}

/**
 * OS 標準の HMAC(ADR-005。libsodium は HMAC-SHA1 を持たない)。iOS は CommonCrypto、JVM は JCA。自前実装はしない。
 * 鍵は呼び出し側の配列をそのまま使う(ゼロ化は呼び出し側)。
 */
internal expect object OsMac {
    fun hmac(algorithm: OtpAlgorithm, key: ByteArray, message: ByteArray): ByteArray
}

/** HOTP(RFC 4226)と TOTP(RFC 6238)。時刻は引数で受ける(決定論。NFR-010)。 */
object Otp {
    const val MIN_DIGITS = 6
    const val MAX_DIGITS = 8

    /** HOTP。[counter] は 0 以上、[digits] は 6〜8、[secret] は 1 バイト以上。戻り値は先頭を 0 で埋めた [digits] 桁。 */
    fun hotp(algorithm: OtpAlgorithm, secret: ByteArray, counter: Long, digits: Int): String {
        require(secret.isNotEmpty()) { "secret が空" }
        require(counter >= 0) { "counter は 0 以上" }
        require(digits in MIN_DIGITS..MAX_DIGITS) { "digits は $MIN_DIGITS〜$MAX_DIGITS" }
        val message = ByteArray(8) { (counter ushr (8 * (7 - it))).toByte() }
        val mac = OsMac.hmac(algorithm, secret, message)
        // 動的な切り出し(RFC 4226 §5.3): 末尾 4 ビットを位置にして 31 ビットを取る
        val offset = mac[mac.size - 1].toInt() and 0x0f
        val binary = ((mac[offset].toInt() and 0x7f) shl 24) or
            ((mac[offset + 1].toInt() and 0xff) shl 16) or
            ((mac[offset + 2].toInt() and 0xff) shl 8) or
            (mac[offset + 3].toInt() and 0xff)
        Wipe.wipe(mac)
        var modulus = 1
        repeat(digits) { modulus *= 10 }
        return (binary % modulus).toString().padStart(digits, '0')
    }

    /** TOTP。カウンターは `unixSeconds / periodSeconds`(T0 = 0)。[unixSeconds] は 0 以上、[periodSeconds] は 1 以上。 */
    fun totp(algorithm: OtpAlgorithm, secret: ByteArray, unixSeconds: Long, periodSeconds: Int, digits: Int): String {
        require(unixSeconds >= 0) { "時刻は 0 以上" }
        require(periodSeconds >= 1) { "period は 1 以上" }
        return hotp(algorithm, secret, unixSeconds / periodSeconds, digits)
    }
}
