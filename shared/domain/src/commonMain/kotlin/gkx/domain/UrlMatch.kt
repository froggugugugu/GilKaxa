package gkx.domain

/**
 * 自動入力の照合(FR-019)。保存した URL のサイトと、いま開いているサイトが同じかを決める。
 *
 * 規則:
 * - ホストが一致する、または開いているホストが保存したホストの下位ドメイン(`login.example.com` に `example.com` のログインを出す)
 * - 逆(保存が `login.example.com`、開いているのが `example.com`)は出さない
 * - 文字列の後ろが同じだけでは一致にしない(`evil-example.com` は `example.com` と別)。区切りは必ず `.`
 * - 保存したホストがラベル 1 つ(`com`、`localhost`)のときは、下位ドメインを認めず完全一致だけ(上位のドメインに保存したログインを全サイトへ出さない)
 * - IP アドレスは完全一致だけ
 * - ポートは見ない。スキームは、開いている側が `http` で保存が `https` のときだけ出さない(暗号化されないページへ出さない)
 *
 * 公開サフィックスの一覧は使わない(依存を増やさない)。そのため `co.jp` のような 2 段の上位ドメインを保存した場合は下位へ出てしまうが、
 * そのような URL を保存することは通常ない(保存するのはサイトの URL)。
 */
object UrlMatch {
    /** 照合用に分解した URL。[host] は小文字・末尾の `.` を除いたもの。 */
    class Site internal constructor(val scheme: String?, val host: String) {
        override fun toString(): String = "Site($scheme, $host)"
    }

    /** URL(またはホストだけの文字列)を分解する。ホストが取れなければ null。 */
    fun parse(url: String): Site? {
        var s = url.trim()
        var scheme: String? = null
        val i = s.indexOf("://")
        if (i >= 0) {
            scheme = s.substring(0, i).lowercase().takeIf { it.isNotEmpty() && it.all { c -> c in 'a'..'z' || c in '0'..'9' || c == '+' || c == '-' || c == '.' } } ?: return null
            s = s.substring(i + 3)
        }
        s = s.substringBefore('/').substringBefore('?').substringBefore('#')
        s = s.substringAfterLast('@')
        s = if (s.startsWith("[")) {
            if (']' !in s) return null
            s.substringBefore(']') + "]"
        } else {
            s.substringBefore(':')
        }
        s = s.lowercase().trimEnd('.')
        if (s.isEmpty() || s.any { it.isWhitespace() } || s.startsWith(".") || ".." in s) return null
        return Site(scheme, s)
    }

    /** [saved](アイテムの URL)のログインを、[current](開いているページ・アプリの識別子)へ出してよいか。 */
    fun matches(saved: String, current: String): Boolean {
        val a = parse(saved) ?: return false
        val b = parse(current) ?: return false
        if (a.scheme == "https" && b.scheme == "http") return false
        if (a.host == b.host) return true
        if (isIpAddress(a.host) || isIpAddress(b.host)) return false
        if ('.' !in a.host) return false
        return b.host.endsWith("." + a.host)
    }

    private fun isIpAddress(host: String): Boolean =
        host.startsWith("[") || (host.isNotEmpty() && host.all { it in '0'..'9' || it == '.' })
}
