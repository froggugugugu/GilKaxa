package gkx.platform

import io.ktor.client.request.get
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DarwinEngineTest {
    @Test
    fun darwinHookIsAppliedToEngineConfig() {
        var applied = false
        val client = createHttpClient(HttpEngineOptions(tlsHook = DarwinEngineHook { applied = true }))
        assertNotNull(client.engine)
        assertTrue(applied, "Darwin エンジン設定のフックが呼ばれること")
        client.close()
    }

    /** 実 Darwin エンジンが https リクエストを発行できること。閉じたローカルポートへ送り、接続エラー(スキーム非対応ではない)になる。 */
    @Test
    fun darwinEngineAttemptsHttpsRequest() = runBlocking {
        val client = createHttpClient(HttpEngineOptions(connectTimeoutMillis = 3_000, requestTimeoutMillis = 5_000))
        try {
            val failure = runCatching { client.get("https://127.0.0.1:1/") }.exceptionOrNull()
            assertNotNull(failure, "接続できないので例外になる")
            val msg = failure.toString().lowercase()
            assertTrue("unsupported" !in msg && "scheme" !in msg, "https 自体は扱えること: $msg")
        } finally {
            client.close()
        }
    }
}
