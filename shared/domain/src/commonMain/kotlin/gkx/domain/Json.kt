package gkx.domain

/** JSON の構文木(アイテム本文の検証用。外部ライブラリを足さないための最小実装)。 */
internal sealed interface JsonValue
internal data object JsonNull : JsonValue
internal data class JsonBool(val value: Boolean) : JsonValue
/** 数値は文字列のまま保持する(丸めを避ける)。 */
internal data class JsonNumber(val raw: String) : JsonValue
internal data class JsonString(val value: String) : JsonValue
internal data class JsonArray(val items: List<JsonValue>) : JsonValue
internal data class JsonObject(val fields: Map<String, JsonValue>) : JsonValue

internal class JsonException(message: String) : Exception(message)

/**
 * 文字列が整った UTF-16 か(孤立サロゲートが無いか)。孤立サロゲートは UTF-8 にできず、
 * プラットフォームごとに別のバイト列(置換文字など)になりうるので、保存値にも受信値にも入れない。
 */
internal fun isWellFormedUtf16(s: String): Boolean {
    var i = 0
    while (i < s.length) {
        val c = s[i]
        if (c.isHighSurrogate()) {
            if (i + 1 >= s.length || !s[i + 1].isLowSurrogate()) return false
            i += 2
        } else {
            if (c.isLowSurrogate()) return false
            i++
        }
    }
    return true
}

/**
 * 厳密寄りの JSON パーサ / 直列化。信頼できない入力として扱う: 末尾の余分・制御文字・重複キー・深すぎる入れ子は拒否する。
 * `\u` エスケープは ASCII の 16 進 4 桁だけを受け、結果の文字列に孤立サロゲートが残るものは拒否する(JVM と iOS で同じ結果にする)。
 * 直列化は決定論的(キーは与えた順、非 ASCII はそのまま出力)。
 */
internal object Json {
    private const val MAX_DEPTH = 32

    fun parse(text: String): JsonValue = Parser(text).parseDocument()

    fun stringify(value: JsonValue): String = StringBuilder().also { write(value, it) }.toString()

    private fun write(v: JsonValue, sb: StringBuilder) {
        when (v) {
            JsonNull -> sb.append("null")
            is JsonBool -> sb.append(v.value)
            is JsonNumber -> sb.append(v.raw)
            is JsonString -> writeString(v.value, sb)
            is JsonArray -> {
                sb.append('[')
                v.items.forEachIndexed { i, e ->
                    if (i > 0) sb.append(',')
                    write(e, sb)
                }
                sb.append(']')
            }
            is JsonObject -> {
                sb.append('{')
                var first = true
                for ((k, e) in v.fields) {
                    if (!first) sb.append(',')
                    first = false
                    writeString(k, sb)
                    sb.append(':')
                    write(e, sb)
                }
                sb.append('}')
            }
        }
    }

    private fun writeString(s: String, sb: StringBuilder) {
        sb.append('"')
        for (c in s) when {
            c == '"' -> sb.append("\\\"")
            c == '\\' -> sb.append("\\\\")
            c == '\n' -> sb.append("\\n")
            c == '\r' -> sb.append("\\r")
            c == '\t' -> sb.append("\\t")
            c.code < 0x20 -> sb.append("\\u").append(c.code.toString(16).padStart(4, '0'))
            else -> sb.append(c)
        }
        sb.append('"')
    }

    private class Parser(private val s: String) {
        private var i = 0

        fun parseDocument(): JsonValue {
            ws()
            val v = value(0)
            ws()
            if (i != s.length) fail("末尾に余分な文字")
            return v
        }

        private fun fail(msg: String): Nothing = throw JsonException("$msg (位置 $i)")

        private fun ws() {
            while (i < s.length && (s[i] == ' ' || s[i] == '\t' || s[i] == '\n' || s[i] == '\r')) i++
        }

        private fun peek(): Char = if (i < s.length) s[i] else fail("入力が途中で終わった")

        private fun literal(lit: String, v: JsonValue): JsonValue {
            if (!s.startsWith(lit, i)) fail("不正なリテラル")
            i += lit.length
            return v
        }

        private fun value(depth: Int): JsonValue {
            if (depth > MAX_DEPTH) fail("入れ子が深すぎる")
            ws()
            return when (val c = peek()) {
                '{' -> obj(depth)
                '[' -> arr(depth)
                '"' -> JsonString(str())
                't' -> literal("true", JsonBool(true))
                'f' -> literal("false", JsonBool(false))
                'n' -> literal("null", JsonNull)
                else -> if (c == '-' || c in '0'..'9') num() else fail("不正な文字 '$c'")
            }
        }

        private fun obj(depth: Int): JsonValue {
            i++
            val m = LinkedHashMap<String, JsonValue>()
            ws()
            if (peek() == '}') {
                i++
                return JsonObject(m)
            }
            while (true) {
                ws()
                if (peek() != '"') fail("キーは文字列")
                val k = str()
                if (m.containsKey(k)) fail("キーが重複: $k")
                ws()
                if (peek() != ':') fail("':' が必要")
                i++
                m[k] = value(depth + 1)
                ws()
                when (peek()) {
                    ',' -> i++
                    '}' -> {
                        i++
                        return JsonObject(m)
                    }
                    else -> fail("',' か '}' が必要")
                }
            }
        }

        private fun arr(depth: Int): JsonValue {
            i++
            val l = ArrayList<JsonValue>()
            ws()
            if (peek() == ']') {
                i++
                return JsonArray(l)
            }
            while (true) {
                l += value(depth + 1)
                ws()
                when (peek()) {
                    ',' -> i++
                    ']' -> {
                        i++
                        return JsonArray(l)
                    }
                    else -> fail("',' か ']' が必要")
                }
            }
        }

        private fun str(): String {
            i++ // 開き引用符
            val sb = StringBuilder()
            while (true) {
                val c = peek()
                i++
                when {
                    c == '"' -> {
                        val out = sb.toString()
                        if (!isWellFormedUtf16(out)) fail("孤立サロゲート")
                        return out
                    }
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
                                var code = 0
                                for (k in 1..4) {
                                    // toInt(16) / digitToInt は符号や全角数字も受けるので使わない
                                    val d = when (val h = s[i + k]) {
                                        in '0'..'9' -> h - '0'
                                        in 'a'..'f' -> h - 'a' + 10
                                        in 'A'..'F' -> h - 'A' + 10
                                        else -> fail("不正な \\u")
                                    }
                                    code = (code shl 4) or d
                                }
                                sb.append(code.toChar())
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

        private fun digits() {
            if (i >= s.length || s[i] !in '0'..'9') fail("不正な数値")
            while (i < s.length && s[i] in '0'..'9') i++
        }

        private fun num(): JsonValue {
            val st = i
            if (peek() == '-') i++
            if (i < s.length && s[i] == '0') {
                i++
                if (i < s.length && s[i] in '0'..'9') fail("先頭の 0 は不可")
            } else {
                digits()
            }
            if (i < s.length && s[i] == '.') {
                i++
                digits()
            }
            if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
                i++
                if (i < s.length && (s[i] == '+' || s[i] == '-')) i++
                digits()
            }
            return JsonNumber(s.substring(st, i))
        }
    }
}
