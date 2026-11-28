package gkx.sync

import gkx.domain.isCanonicalRestoreId
import gkx.domain.isCanonicalUuid
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** 応答の形が契約と違う([SignedCaller] が [ApiError.MalformedResponse] に写す)。メッセージに秘密を入れないこと。 */
class JsonException(message: String) : Exception(message)

/**
 * サーバー応答(信頼できない入力)の最小 JSON パーサ。値は Map / List / String / Long / Double / Boolean / null。
 * 重複キー・深すぎる入れ子・末尾の余分・先頭ゼロの数値・不正な `\u` は拒否する。外部ライブラリを足さないための実装。
 * API クライアント(同期・導入・管理)はすべてこの 1 つを使う。
 */
object Json {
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
                                val hex = s.substring(i + 1, i + 5)
                                // toIntOrNull(16) は符号("+1ab")を受けるので、4 文字とも 16 進であることを先に確かめる
                                if (!hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) fail("不正な \\u")
                                sb.append(hex.toInt(16).toChar())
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
            val firstDigit = i
            while (i < s.length && s[i] in '0'..'9') i++
            if (s[firstDigit] == '0' && i - firstDigit > 1) fail("先頭ゼロの数値")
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
fun Any?.obj(what: String): Map<String, Any?> = this as? Map<String, Any?> ?: throw JsonException("$what: オブジェクトが必要")

@Suppress("UNCHECKED_CAST")
fun Any?.list(what: String): List<Any?> = this as? List<Any?> ?: throw JsonException("$what: 配列が必要")

fun Map<String, Any?>.str(k: String): String = this[k] as? String ?: throw JsonException("$k: 文字列が必要")
fun Map<String, Any?>.strOrNull(k: String): String? = this[k] as? String
fun Map<String, Any?>.long(k: String): Long = this[k] as? Long ?: throw JsonException("$k: 整数が必要")
fun Map<String, Any?>.bool(k: String): Boolean = this[k] as? Boolean ?: throw JsonException("$k: 真偽値が必要")

/**
 * サーバーから受け取る ID(`vault_id` / `item_id` / `member_id` / `device_id`)。正規形の UUID(小文字 16 進、8-4-4-4-12)でなければ拒否する。
 * ID は AEAD の AD に入る(付録 A.3)ので、大文字などの別表記を同じ ID として受けない。
 */
fun Map<String, Any?>.uuid(k: String): String = str(k).also { if (!isCanonicalUuid(it)) throw JsonException("$k: 正規形の UUID が必要") }

/**
 * `server_id` / `restore_id` / `base_restore_id`(付録 B.3a)。正規形(小文字 16 進 32 文字)でなければ拒否する。
 * 署名対象に文字列のまま入るので、大文字などの別表記を同じ ID として受けない。
 */
fun Map<String, Any?>.restoreHex(k: String): String =
    str(k).also { if (!isCanonicalRestoreId(it)) throw JsonException("$k: 16 進 32 文字(小文字)が必要") }

/** 0 以上の整数。 */
fun Map<String, Any?>.nonNegative(k: String): Long = long(k).also { if (it < 0) throw JsonException("$k: 0 以上が必要") }

/** 無い / null なら null。あれば正規形の UUID であること。 */
fun Map<String, Any?>.uuidOrNull(k: String): String? = if (this[k] == null) null else uuid(k)

/** 契約の enum。[allowed] に無い値は拒否する(未知の値を下の層の変換に渡して例外にしない)。 */
fun Map<String, Any?>.enumStr(k: String, allowed: Set<String>): String =
    str(k).also { if (it !in allowed) throw JsonException("$k: 未知の値") }

/** 標準 Base64(パディングあり)。 */
object Wire {
    @OptIn(ExperimentalEncodingApi::class)
    fun b64(bytes: ByteArray): String = Base64.encode(bytes)

    /** 不正は null。 */
    @OptIn(ExperimentalEncodingApi::class)
    fun unb64(text: String): ByteArray? = try {
        Base64.decode(text)
    } catch (e: IllegalArgumentException) {
        null
    }
}

/** Base64 の文字列フィールドをバイト列にする。不正は [JsonException]。 */
fun Map<String, Any?>.bytes(k: String): ByteArray = Wire.unb64(str(k)) ?: throw JsonException("$k: Base64 が不正")
