package gkx.domain

/**
 * カード番号の保存値と表示値。保存値は数字だけ([normalize])。区切り・伏せ字は表示のたびに作り、保存値は変えない。
 */
object CardNumber {
    const val MIN_DIGITS = 8
    const val MAX_DIGITS = 19 // ISO/IEC 7812
    private const val GROUP = 4
    private const val VISIBLE_TAIL = 4

    /** 入力(空白・ハイフン区切りを許す)を保存値にする。数字以外が混じる・桁数が範囲外なら null。 */
    fun normalize(input: String): String? {
        val digits = StringBuilder(input.length)
        for (c in input) {
            when {
                c in '0'..'9' -> digits.append(c)
                c == ' ' || c == '-' || c == '　' -> {}
                else -> return null
            }
        }
        return digits.toString().takeIf { isStored(it) }
    }

    /** 保存値の形(半角数字だけ・[MIN_DIGITS]〜[MAX_DIGITS] 桁)か。 */
    fun isStored(value: String): Boolean = value.length in MIN_DIGITS..MAX_DIGITS && value.all { it in '0'..'9' }

    /** Luhn の検査(ISO/IEC 7812-1)。入力の誤りの警告に使う。合わなくても保存は拒まない(検査しない発行者がある)。 */
    fun passesLuhn(stored: String): Boolean {
        if (!isStored(stored)) return false
        var sum = 0
        var double = false
        for (i in stored.indices.reversed()) {
            var d = stored[i] - '0'
            if (double) {
                d *= 2
                if (d > 9) d -= 9
            }
            sum += d
            double = !double
        }
        return sum % 10 == 0
    }

    /** 4 桁区切り(`4111 1111 1111 1111`)。保存値の形でなければそのまま返す。 */
    fun grouped(stored: String): String = if (isStored(stored)) stored.chunked(GROUP).joinToString(" ") else stored

    /** 下 4 桁だけを見せる固定長の表示(`•••• 1111`)。桁数は漏らさない。保存値の形でなければ全体を伏せる。 */
    fun masked(stored: String): String = if (isStored(stored)) "•••• " + stored.takeLast(VISIBLE_TAIL) else ItemDisplay.MASK
}

/** カードの有効期限。保存値は `YYYY-MM`。入力はカードの表記(`MM/YY`)も受け、表示はカードの表記にする。 */
object CardExpiry {
    private val STORED = Regex("""^([0-9]{4})-(0[1-9]|1[0-2])$""")
    private val ON_CARD = Regex("""^(0?[1-9]|1[0-2])\s*/\s*([0-9]{2}|[0-9]{4})$""")

    fun isStored(value: String): Boolean = STORED.matches(value)

    /** 入力(`YYYY-MM` / `MM/YY` / `MM/YYYY`)を保存値にする。2 桁の年は 2000 年代とみなす。読めなければ null。 */
    fun normalize(input: String): String? {
        val text = input.trim()
        if (isStored(text)) return text
        val m = ON_CARD.matchEntire(text) ?: return null
        val month = m.groupValues[1].padStart(2, '0')
        val year = m.groupValues[2].let { if (it.length == 2) "20$it" else it }
        return "$year-$month"
    }

    /** カードの表記(`07/31`)。保存値の形でなければそのまま返す。 */
    fun onCard(stored: String): String {
        val m = STORED.matchEntire(stored) ?: return stored
        return m.groupValues[2] + "/" + m.groupValues[1].takeLast(2)
    }
}
