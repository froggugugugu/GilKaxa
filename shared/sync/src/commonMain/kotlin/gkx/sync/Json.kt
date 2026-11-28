package gkx.sync

/**
 * サーバー応答(信頼できない入力)の最小 JSON パーサ。値は Map / List / String / Long / Double / Boolean / null。
 * 重複キー・深すぎる入れ子・末尾の余分は拒否する。外部ライブラリを足さないための実装。
 */
internal class JsonException(message: String) : Exception(message)

internal object Json {
    private const val MAX_DEPTH = 32

    fun parse(text: String): Any? = Parser(text).document()

    fun quote(s: String): String = buildString {
        append('"')
        for (c in s) when {
            c == '"' -> append("\\\"")
            c == '\\' -> append("\\\\")
            c == '\n' -> append("\\n")
            c == '\r' -> append("\\r")
            c == '\t' -> append("\\t")
            c.code < 0x20 -> append("\\u").append(c.code.toString(16).padStart(4, '0'))
            else -> append(c)
        }
        append('"')
    }

    private class Parser(private val s: String) {
        private var i = 0

        fun document(): Any? {
            val v = value(0)
            ws()
            if (i != s.length) fail("末尾に余分な文字")
            return v
        }

        private fun fail(m: String): Nothing = throw JsonException("$m (位置 $i)")
        private fun ws() { while (i < s.length && s[i] in " \t\n\r") i++ }
        private fun peek(): Char = if (i < s.length) s[i] else fail("入力が途中で終わった")

        private fun lit(t: String, v: Any?): Any? {
            if (!s.startsWith(t, i)) fail("不正なリテラル")
            i += t.length
            return v
        }

        private fun value(depth: Int): Any? {
            if (depth > MAX_DEPTH) fail("入れ子が深すぎる")
            ws()
            return when (val c = peek()) {
                '{' -> obj(depth)
                '[' -> arr(depth)
                '"' -> str()
                't' -> lit("true", true)
                'f' -> lit("false", false)
                'n' -> lit("null", null)
                else -> if (c == '-' || c in '0'..'9') num() else fail("不正な文字")
            }
        }

        private fun obj(depth: Int): Any? {
            i++
            val m = LinkedHashMap<String, Any?>()
            ws()
            if (peek() == '}') { i++; return m }
            while (true) {
                ws()
                if (peek() != '"') fail("キーは文字列")
                val k = str()
                if (m.containsKey(k)) fail("キーが重複")
                ws()
                if (peek() != ':') fail("':' が必要")
                i++
                m[k] = value(depth + 1)
                ws()
                when (peek()) {
                    ',' -> i++
                    '}' -> { i++; return m }
                    else -> fail("',' か '}' が必要")
                }
            }
        }

        private fun arr(depth: Int): Any? {
            i++
            val l = ArrayList<Any?>()
            ws()
            if (peek() == ']') { i++; return l }
            while (true) {
                l += value(depth + 1)
                ws()
                when (peek()) {
                    ',' -> i++
                    ']' -> { i++; return l }
                    else -> fail("',' か ']' が必要")
                }
            }
        }

        private fun str(): String {
            i++
            val sb = StringBuilder()
            while (true) {
                val c = peek()
                i++
                when {
                    c == '"' -> return sb.toString()
                    c.code < 0x20 -> fail("文字列内の制御文字")
                    c == '\\' -> {
                        when (val e = peek()) {
                            '"', '\\', '/' -> sb.append(e)
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'u' -> {
                                if (i + 5 > s.length) fail("\\u が途中で終わった")
                                sb.append((s.substring(i + 1, i + 5).toIntOrNull(16) ?: fail("不正な \\u")).toChar())
                                i += 4
                            }
                            else -> fail("不正なエスケープ")
                        }
                        i++
                    }
                    else -> sb.append(c)
                }
            }
        }

        private fun num(): Any {
            val st = i
            if (peek() == '-') i++
            if (i >= s.length || s[i] !in '0'..'9') fail("不正な数値")
            while (i < s.length && s[i] in '0'..'9') i++
            var isInt = true
            if (i < s.length && s[i] == '.') {
                isInt = false
                i++
                if (i >= s.length || s[i] !in '0'..'9') fail("不正な数値")
                while (i < s.length && s[i] in '0'..'9') i++
            }
            if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
                isInt = false
                i++
                if (i < s.length && (s[i] == '+' || s[i] == '-')) i++
                if (i >= s.length || s[i] !in '0'..'9') fail("不正な数値")
                while (i < s.length && s[i] in '0'..'9') i++
            }
            val raw = s.substring(st, i)
            return if (isInt) raw.toLongOrNull() ?: raw.toDouble() else raw.toDouble()
        }
    }
}

// --- 型付きアクセサ(形が違えば JsonException) ---

@Suppress("UNCHECKED_CAST")
internal fun Any?.obj(what: String): Map<String, Any?> = this as? Map<String, Any?> ?: throw JsonException("$what: オブジェクトが必要")

@Suppress("UNCHECKED_CAST")
internal fun Any?.list(what: String): List<Any?> = this as? List<Any?> ?: throw JsonException("$what: 配列が必要")

internal fun Map<String, Any?>.str(k: String): String = this[k] as? String ?: throw JsonException("$k: 文字列が必要")
internal fun Map<String, Any?>.strOrNull(k: String): String? = this[k] as? String
internal fun Map<String, Any?>.long(k: String): Long = this[k] as? Long ?: throw JsonException("$k: 整数が必要")
internal fun Map<String, Any?>.bool(k: String): Boolean = this[k] as? Boolean ?: throw JsonException("$k: 真偽値が必要")
