@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package gkx.platform

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import kotlinx.cinterop.toKString
import kotlinx.coroutines.runBlocking
import platform.posix.getenv
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 実 Darwin エンジンで、自己署名 HTTPS サーバーに対する SPKI 固定を確かめる(T31 の未解決点「iOS で HTTPS 成功応答が未確認」)。
 * iOS のテストは同一プロセスにサーバーを立てられないため、外部で起動したローカルのサーバーを環境変数で指す
 * (`SIMCTL_CHILD_GKX_TLS_URL` / `SIMCTL_CHILD_GKX_TLS_FP`。シミュレータ内では接頭辞なしで見える)。未設定なら何もしない。
 * 手順: output/ のレポート(B4 T35)を参照。外部ネットワークは使わない(127.0.0.1 のみ)。
 */
class PinnedTlsIosServerTest {
    private val url = getenv("GKX_TLS_URL")?.toKString()
    private val fp = getenv("GKX_TLS_FP")?.toKString()

    @Test
    fun matchingFingerprintSucceedsOnDarwin() = runBlocking {
        if (url == null || fp == null) return@runBlocking
        val pin = PinnedTls(fp, TestSha256)
        val client = createHttpClient(HttpEngineOptions(tlsHook = pin.hook, connectTimeoutMillis = 5_000, requestTimeoutMillis = 10_000))
        try {
            assertEquals("pong", client.get(url).bodyAsText())
        } finally {
            client.close()
        }
    }

    @Test
    fun differentFingerprintFailsWithPinMismatchOnDarwin() = runBlocking {
        if (url == null || fp == null) return@runBlocking
        val pin = PinnedTls("A".repeat(43) + "=", TestSha256)
        val client = createHttpClient(HttpEngineOptions(tlsHook = pin.hook, connectTimeoutMillis = 5_000, requestTimeoutMillis = 10_000))
        try {
            val failure = runCatching { client.get(url) }.exceptionOrNull()
            assertTrue(failure != null, "指紋が違えば失敗する")
            assertTrue(pin.isPinFailure(failure), "エラー種別が指紋不一致として判別できる: $failure")
        } finally {
            client.close()
        }
    }
}
