package gkx.platform

import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import io.ktor.client.engine.darwin.DarwinClientEngineConfig
import io.ktor.client.plugins.HttpTimeout

/** Darwin エンジン設定(`handleChallenge` での証明書検証など)を直接設定する差し込み口。 */
class DarwinEngineHook(val configure: DarwinClientEngineConfig.() -> Unit) : TlsHook

actual fun createHttpClient(options: HttpEngineOptions): HttpClient {
    val hook = when (val h = options.tlsHook) {
        null -> null
        is DarwinEngineHook -> h
        else -> throw IllegalArgumentException("iOS では DarwinEngineHook を使う: ${h::class}")
    }
    return HttpClient(Darwin) {
        engine { hook?.configure?.invoke(this) }
        install(HttpTimeout) {
            connectTimeoutMillis = options.connectTimeoutMillis
            requestTimeoutMillis = options.requestTimeoutMillis
        }
    }
}
