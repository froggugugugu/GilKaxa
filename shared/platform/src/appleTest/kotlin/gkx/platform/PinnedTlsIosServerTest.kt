@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package gkx.platform

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import kotlinx.cinterop.toKString
import kotlinx.coroutines.runBlocking
import platform.posix.getenv
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 実 Darwin エンジンで、自己署名 HTTPS サーバーに対する SPKI 固定を確かめる(一致は成功、不一致は拒否)。
 * サーバーはホスト側で Gradle が起動する(`shared/platform/build.gradle.kts` の `KotlinNativeTest` の設定。macOS のテストにも同じように渡す。
 * `./gradlew :shared:platform:iosSimulatorArm64Test` で手作業なしに走る)。URL と指紋は環境変数 `GKX_TLS_URL` / `GKX_TLS_FP`。
 * 環境変数が無いときは**失敗**にする(何も検証せずに成功させない)。外部ネットワークは使わない(127.0.0.1 のみ)。
 */
class PinnedTlsIosServerTest {
    private fun env(name: String): String =
        assertNotNull(
            getenv(name)?.toKString() ?: getenv("SIMCTL_CHILD_$name")?.toKString(),
            "$name が無い。Gradle の iosSimulatorArm64Test から実行すること(テスト用 HTTPS サーバーを起動して渡す)",
        )

    private val url get() = env("GKX_TLS_URL")
    private val fp get() = env("GKX_TLS_FP")

    private fun client(pin: PinnedTls?) =
        createHttpClient(HttpEngineOptions(tlsHook = pin?.hook, connectTimeoutMillis = 5_000, requestTimeoutMillis = 10_000))

    @Test
    fun matchingFingerprintSucceedsOnDarwin() = runBlocking {
        val pin = PinnedTls(fp, TestSha256)
        val c = client(pin)
        try {
            assertEquals("pong", c.get(url).bodyAsText())
        } finally {
            c.close()
        }
    }

    @Test
    fun differentFingerprintIsRejectedAsPinMismatchOnDarwin() = runBlocking {
        // 1 文字だけ違う指紋(形式は正しい)
        val wrong = fp.replaceFirst(fp[0], if (fp[0] == 'A') 'B' else 'A')
        val pin = PinnedTls(wrong, TestSha256)
        val c = client(pin)
        try {
            val result = runCatching { c.get(url).bodyAsText() }
            assertTrue(result.isFailure, "指紋が違えば応答を受け取らない: ${result.getOrNull()}")
            assertTrue(pin.isPinFailure(result.exceptionOrNull()!!), "エラー種別が指紋不一致として判別できる: ${result.exceptionOrNull()}")
        } finally {
            c.close()
        }
    }

    /** 陽性対照: 固定なし(システム CA)では自己署名のサーバーは拒否される = 上の成功は固定によるもの。 */
    @Test
    fun selfSignedServerIsRejectedWithoutPinning() = runBlocking {
        val c = client(null)
        try {
            assertTrue(runCatching { c.get(url).bodyAsText() }.isFailure, "システム CA に無い証明書は拒否される")
        } finally {
            c.close()
        }
    }

    /** 不一致のあと、同じ固定で一致する検証が通れば「不一致」の記録は消える。 */
    @Test
    fun successfulVerificationAfterwardsIsNotReportedAsPinFailure() = runBlocking {
        val pin = PinnedTls(fp, TestSha256)
        val c = client(pin)
        try {
            assertEquals("pong", c.get(url).bodyAsText())
            assertFalse(pin.isPinFailure(RuntimeException("別の失敗")), "一致した直後の無関係な失敗は不一致ではない")
        } finally {
            c.close()
        }
    }
}
