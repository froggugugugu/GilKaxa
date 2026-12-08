package gkx.crypto

/**
 * シークレットキー(128 ビット)の表記: Crockford Base32 + チェック記号(リカバリーキット用。付録 A.2)。
 *
 * 【仮定】形式(設計に細部の指定なし): 16 バイトを Crockford Base32 の 26 文字(130 ビット、末尾 2 ビットは 0)にし、
 * 続けて Crockford のチェック記号 1 文字(数値を 37 で割った余り。37 種類 `0-9A-Z*~$=U` から選ぶ)を付ける。計 27 文字を
 * 5 文字ずつハイフンで区切る(`XXXXX-XXXXX-XXXXX-XXXXX-XXXXX-XX`)。
 * 32 と 37 は互いに素なので、1 文字の置換は必ず検出され、隣接 2 文字の入れ替えも検出される。
 * 復号は大文字小文字・ハイフン・空白を無視し、I / L は 1、O は 0 として読む(Crockford の規則)。
 */
object SecretKeyCodec {
    const val SECRET_KEY_BYTES = 16
    private const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
    private const val CHECK_ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ*~$=U"
    private const val DATA_CHARS = 26

    fun generate(random: RandomSource = SystemRandom): ByteArray = random.nextBytes(SECRET_KEY_BYTES)

    fun encode(secretKey: ByteArray): String {
        require(secretKey.size == SECRET_KEY_BYTES) { "SK は 16 バイト" }
        val digits = IntArray(DATA_CHARS)
        // 128 ビットを左詰めで 5 ビットずつ取り出す(最後は 3 ビット + 末尾 2 ビットの 0)
        for (i in 0 until DATA_CHARS) {
            var v = 0
            for (j in 0 until 5) {
                val bit = i * 5 + j
                v = v shl 1
                if (bit < 128) v = v or ((secretKey[bit / 8].toInt() ushr (7 - bit % 8)) and 1)
            }
            digits[i] = v
        }
        val sb = StringBuilder()
        for (d in digits) sb.append(ALPHABET[d])
        sb.append(CHECK_ALPHABET[checkValue(digits)])
        return sb.chunked(5).joinToString("-")
    }

    /** 形式不正・チェック不一致(1 文字違い含む)は null。 */
    fun decode(text: String): ByteArray? {
        val cleaned = text.filter { it != '-' && !it.isWhitespace() }.uppercase()
        if (cleaned.length != DATA_CHARS + 1) return null
        val digits = IntArray(DATA_CHARS)
        fun canonical(ch: Char): Char = when (ch) {
            'I', 'L' -> '1'
            'O' -> '0'
            else -> ch
        }
        for (i in 0 until DATA_CHARS) {
            val d = ALPHABET.indexOf(canonical(cleaned[i]))
            if (d < 0) return null
            digits[i] = d
        }
        val check = CHECK_ALPHABET.indexOf(canonical(cleaned[DATA_CHARS]))
        if (check < 0 || check != checkValue(digits)) return null
        if ((digits[DATA_CHARS - 1] and 0b11) != 0) return null // 末尾 2 ビットは 0
        val out = ByteArray(SECRET_KEY_BYTES)
        for (bit in 0 until 128) {
            val d = digits[bit / 5]
            val b = (d ushr (4 - bit % 5)) and 1
            out[bit / 8] = (out[bit / 8].toInt() or (b shl (7 - bit % 8))).toByte()
        }
        return out
    }

    private fun checkValue(digits: IntArray): Int {
        var r = 0
        for (d in digits) r = (r * 32 + d) % 37
        return r
    }
}

/**
 * 復旧コード RC(128 ビット乱数。SK とは別の乱数)の表記。SK と同じ形式(Crockford Base32 + チェック記号、5 文字ずつハイフン。付録 A.2a)。
 * 型で取り違えないよう入口だけ分けてある。RC は端末にもサーバーにも保存しない(リカバリーキットにだけ印字する)。
 */
object RecoveryCodeCodec {
    const val RECOVERY_CODE_BYTES = SecretKeyCodec.SECRET_KEY_BYTES

    fun generate(random: RandomSource = SystemRandom): ByteArray = random.nextBytes(RECOVERY_CODE_BYTES)

    fun encode(recoveryCode: ByteArray): String = SecretKeyCodec.encode(recoveryCode)

    /** 形式不正・チェック不一致は null。 */
    fun decode(text: String): ByteArray? = SecretKeyCodec.decode(text)
}
