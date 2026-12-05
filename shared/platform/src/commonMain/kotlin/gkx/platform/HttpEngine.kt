package gkx.platform

import io.ktor.client.HttpClient

/**
 * 証明書検証を差し込む口の目印。実体は各プラットフォームの型
 * (JVM: [OkHttpEngineHook]、iOS: [DarwinEngineHook])で、`PinnedTls`(T35)がこれを実装して SPKI 固定を行う。
 * 別プラットフォームの型を渡すと [IllegalArgumentException]。
 */
interface TlsHook

/** [createHttpClient] の設定。 */
data class HttpEngineOptions(
    val tlsHook: TlsHook? = null,
    val connectTimeoutMillis: Long = 10_000,
    val requestTimeoutMillis: Long = 30_000,
)

/** OS 標準のエンジン(JVM: OkHttp / iOS: Darwin)で Ktor の [HttpClient] を作る。 */
expect fun createHttpClient(options: HttpEngineOptions = HttpEngineOptions()): HttpClient
