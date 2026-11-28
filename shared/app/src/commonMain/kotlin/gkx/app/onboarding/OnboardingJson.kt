package gkx.app.onboarding

/** 導入 API の応答用の最小 JSON(sync の JSON は internal のため、ここに必要分だけ持つ)。数値は Long。 */
internal class JsonFormatException(message: String) : Exception(message)

internal object OJson {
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

    fun parse(text: String): Any? = Parser(text).document()

    private class Parser(val s: String) {
        var i = 0

        fun document(): Any? {
            val v = value(0)
            ws()
            if (i != s.length) fail("余分な文字")
            return v
        }

        fun fail(m: String): Nothing = throw JsonFormatException("$m (位置 $i)")
        fun ws() { while (i < s.length && s[i] in " \t\n\r") i++ }

        fun value(depth: Int): Any? {
            if (depth > 32) fail("入れ子が深すぎる")
            ws()
            if (i >= s.length) fail("入力が途中で終わった")
            return when (val c = s[i]) {
                '{' -> obj(depth)
                '[' -> arr(depth)
                '"' -> str()
                't' -> lit("true", true)
                'f' -> lit("false", false)
                'n' -> lit("null", null)
                else -> if (c == '-' || c.isDigit()) num() else fail("不正な文字 $c")
            }
        }

        fun lit(t: String, v: Any?): Any? {
            if (!s.startsWith(t, i)) fail("不正なリテラル")
            i += t.length
            return v
        }

        fun obj(depth: Int): Any? {
            i++
            val m = LinkedHashMap<String, Any?>()
            ws()
            if (i < s.length && s[i] == '}') { i++; return m }
            while (true) {
                ws()
                if (i >= s.length || s[i] != '"') fail("キーが必要")
                val k = str()
                ws()
                if (i >= s.length || s[i] != ':') fail(": が必要")
                i++
                m[k] = value(depth + 1)
                ws()
                if (i >= s.length) fail("入力が途中で終わった")
                if (s[i] == ',') { i++; continue }
                if (s[i] == '}') { i++; return m }
                fail(", か } が必要")
            }
        }

        fun arr(depth: Int): Any? {
            i++
            val l = ArrayList<Any?>()
            ws()
            if (i < s.length && s[i] == ']') { i++; return l }
            while (true) {
                l += value(depth + 1)
                ws()
                if (i >= s.length) fail("入力が途中で終わった")
                if (s[i] == ',') { i++; continue }
                if (s[i] == ']') { i++; return l }
                fail(", か ] が必要")
            }
        }

        fun str(): String {
            i++
            val sb = StringBuilder()
            while (true) {
                if (i >= s.length) fail("文字列が閉じていない")
                val c = s[i++]
                when {
                    c == '"' -> return sb.toString()
                    c == '\\' -> {
                        if (i >= s.length) fail("不正なエスケープ")
                        when (val e = s[i++]) {
                            '"', '\\', '/' -> sb.append(e)
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000c')
                            'u' -> {
                                if (i + 4 > s.length) fail("不正な \\u")
                                val n = s.substring(i, i + 4).toIntOrNull(16) ?: fail("不正な \\u")
                                sb.append(n.toChar())
                                i += 4
                            }
                            else -> fail("不正なエスケープ")
                        }
                    }
                    c.code < 0x20 -> fail("制御文字")
                    else -> sb.append(c)
                }
            }
        }

        fun num(): Any {
            val st = i
            if (s[i] == '-') i++
            while (i < s.length && (s[i].isDigit() || s[i] in ".eE+-")) i++
            val raw = s.substring(st, i)
            return raw.toLongOrNull() ?: raw.toDoubleOrNull() ?: fail("不正な数値")
        }
    }
}

internal fun Any?.asObj(what: String): Map<String, Any?> {
    @Suppress("UNCHECKED_CAST")
    return this as? Map<String, Any?> ?: throw JsonFormatException("$what: オブジェクトが必要")
}

internal fun Map<String, Any?>.string(k: String): String = this[k] as? String ?: throw JsonFormatException("$k: 文字列が必要")
internal fun Map<String, Any?>.stringOrNull(k: String): String? = this[k] as? String
internal fun Map<String, Any?>.long(k: String): Long = this[k] as? Long ?: throw JsonFormatException("$k: 整数が必要")
