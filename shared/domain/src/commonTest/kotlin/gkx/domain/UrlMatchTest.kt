package gkx.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class UrlMatchTest {
    @Test
    fun matchingTable() {
        // (保存した URL, 開いているサイト, 出してよいか)
        val cases = listOf(
            Triple("https://example.com/login", "https://example.com", true),
            Triple("https://example.com", "https://login.example.com/path?x=1", true),
            Triple("example.com", "https://a.b.example.com", true),
            Triple("https://EXAMPLE.com.", "https://example.COM", true),
            Triple("https://example.com:8443", "https://example.com", true), // ポートは見ない
            Triple("https://user:pw@example.com/", "https://example.com", true),
            Triple("https://login.example.com", "https://example.com", false), // 逆は出さない
            Triple("https://example.com", "https://evil-example.com", false),
            Triple("https://example.com", "https://example.com.evil.test", false),
            Triple("https://example.com", "https://notexample.com", false),
            Triple("https://example.com", "https://example.org", false),
            Triple("https://example.com", "http://example.com", false), // 暗号化されないページへ出さない
            Triple("http://example.com", "https://example.com", true),
            Triple("http://example.com", "http://example.com", true),
            Triple("example.com", "http://example.com", true), // スキームなしで保存したもの
            Triple("https://com", "https://example.com", false), // ラベル 1 つは完全一致だけ
            Triple("localhost", "http://localhost:3000", true),
            Triple("https://192.168.1.10", "https://192.168.1.10:8080", true),
            Triple("https://1.10", "https://192.168.1.10", false), // IP は完全一致だけ
            Triple("https://[::1]", "https://[::1]:8443/x", true),
            Triple("https://[::1]", "https://[::2]", false),
            Triple("https://例え.jp", "https://www.例え.jp", true),
            Triple("", "https://example.com", false),
            Triple("https://example.com", "", false),
            Triple("https:///path", "https://example.com", false),
            Triple("not a url", "https://example.com", false),
        )
        for ((saved, current, expected) in cases) assertEquals(expected, UrlMatch.matches(saved, current), "$saved → $current")
    }

    @Test
    fun parseNormalizesHost() {
        assertEquals("example.com", UrlMatch.parse(" HTTPS://Example.COM./a?b#c ")?.host)
        assertEquals("https", UrlMatch.parse("HTTPS://example.com")?.scheme)
        assertNull(UrlMatch.parse("example.com")?.scheme)
        assertEquals("[::1]", UrlMatch.parse("https://[::1]:8443")?.host)
        for (bad in listOf("", " ", "://x", "https://", "https://a b", "https://[::1", "https://.example.com", "https://a..b", "ht tp://example.com")) {
            assertNull(UrlMatch.parse(bad), bad)
        }
    }
}
