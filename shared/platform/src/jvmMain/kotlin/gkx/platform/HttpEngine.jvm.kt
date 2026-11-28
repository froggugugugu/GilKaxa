package gkx.platform

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import okhttp3.OkHttpClient

/** OkHttp の Builder を直接設定する差し込み口(`sslSocketFactory` / `hostnameVerifier` 等)。 */
class OkHttpEngineHook(val configure: (OkHttpClient.Builder) -> Unit) : TlsHook

actual fun createHttpClient(options: HttpEngineOptions): HttpClient {
    val hook = when (val h = options.tlsHook) {
        null -> null
        is OkHttpEngineHook -> h
        else -> throw IllegalArgumentException("JVM では OkHttpEngineHook を使う: ${h::class}")
    }
    return HttpClient(OkHttp) {
        engine {
            config { hook?.configure?.invoke(this) }
        }
        install(HttpTimeout) {
            connectTimeoutMillis = options.connectTimeoutMillis
            requestTimeoutMillis = options.requestTimeoutMillis
        }
    }
}
