package gkx.crypto

/** テスト用の最小 JSON パーサ(外部依存を足さないため。protocol/vectors の読込専用)。 */
internal class MiniJson private constructor(private val s: String) {
    private var i = 0

    companion object {
        fun parse(text: String): Any? = MiniJson(text).run {
            ws()
            val v = value()
            ws()
            check(i == s.length) { "JSON の末尾に余分な文字" }
            v
        }
    }

    private fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }

    private fun value(): Any? {
        ws()
        return when (val c = s[i]) {
            '{' -> obj()
            '[' -> arr()
            '"' -> str()
            't' -> { i += 4; true }
            'f' -> { i += 5; false }
            'n' -> { i += 4; null }
            else -> if (c == '-' || c.isDigit()) num() else error("JSON 不正: $c @$i")
        }
    }

    private fun obj(): Map<String, Any?> {
        val m = LinkedHashMap<String, Any?>()
        i++
        ws()
        if (s[i] == '}') { i++; return m }
        while (true) {
            ws()
            val k = str()
            ws()
            check(s[i++] == ':')
            m[k] = value()
            ws()
            when (s[i++]) { ',' -> continue; '}' -> return m; else -> error("JSON 不正 @$i") }
        }
    }

    private fun arr(): List<Any?> {
        val l = ArrayList<Any?>()
        i++
        ws()
        if (s[i] == ']') { i++; return l }
        while (true) {
            l += value()
            ws()
            when (s[i++]) { ',' -> continue; ']' -> return l; else -> error("JSON 不正 @$i") }
        }
    }

    private fun str(): String {
        check(s[i++] == '"')
        val sb = StringBuilder()
        while (true) {
            val c = s[i++]
            when (c) {
                '"' -> return sb.toString()
                '\\' -> when (val e = s[i++]) {
                    'n' -> sb.append('\n'); 'r' -> sb.append('\r'); 't' -> sb.append('\t')
                    'b' -> sb.append('\b'); 'f' -> sb.append('\u000C')
                    'u' -> { sb.append(s.substring(i, i + 4).toInt(16).toChar()); i += 4 }
                    else -> sb.append(e)
                }
                else -> sb.append(c)
            }
        }
    }

    private fun num(): Any {
        val st = i
        while (i < s.length && (s[i].isDigit() || s[i] in "+-.eE")) i++
        val t = s.substring(st, i)
        return t.toLongOrNull() ?: t.toDouble()
    }
}

/** JSON(Map)から値を取り出す小さなヘルパ。 */
@Suppress("UNCHECKED_CAST")
internal class J(val raw: Any?) {
    operator fun get(k: String): J = J((raw as Map<String, Any?>)[k])
    fun has(k: String) = (raw as Map<String, Any?>).containsKey(k)
    val str: String get() = raw as String
    val long: Long get() = raw as Long
    val bool: Boolean get() = raw as Boolean
    val list: List<J> get() = (raw as List<Any?>).map { J(it) }
    val bytes: ByteArray get() = hex(str)
}

internal fun hex(s: String): ByteArray =
    ByteArray(s.length / 2) { ((s[it * 2].digitToInt(16) shl 4) or s[it * 2 + 1].digitToInt(16)).toByte() }

internal fun ByteArray.hex(): String = toHexLower()

/** 与えたバイト列を順に返す乱数(ノンス等を固定する決定論テスト用)。 */
internal class FixedRandom(vararg chunks: ByteArray) : RandomSource {
    private val queue = chunks.toMutableList()
    override fun nextBytes(size: Int): ByteArray {
        check(queue.isNotEmpty()) { "FixedRandom が空" }
        val b = queue.removeAt(0)
        check(b.size == size) { "要求 $size バイトに対し固定値は ${b.size} バイト" }
        return b
    }
}

internal fun vectors(file: String): List<J> = J(MiniJson.parse(file))["vectors"].list
