package gkx.platform

import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Base64
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/** 指紋が一致しなかった。 */
class PinMismatchException(message: String) : CertificateException(message), PinMismatch

/** 証明書の SPKI DER の SHA-256 を標準 Base64 にした指紋(Go の spike と同じ定義)。 */
fun spkiFingerprintBase64(cert: X509Certificate, sha256: Sha256): String =
    Base64.getEncoder().encodeToString(sha256.digest(cert.publicKey.encoded))

/** JVM は不一致を [PinMismatchException](原因連鎖)で伝えるので、[onVerified] は使わない(リクエスト単位で判別できる)。 */
@Suppress("UNUSED_PARAMETER")
internal actual fun createPinnedHook(expectedFingerprint: String, sha256: Sha256, onVerified: (matched: Boolean) -> Unit): TlsHook {
    val expected = expectedFingerprint
    val tm = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) =
            throw CertificateException("クライアント証明書は使わない")

        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
            val leaf = chain.firstOrNull()
            val actual = leaf?.let { spkiFingerprintBase64(it, sha256) }
            if (actual == null || actual != expected) { // 指紋は公開値なので通常の比較でよい
                throw PinMismatchException("サーバー証明書の指紋が固定値と一致しない")
            }
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }
    val ctx = SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), null) }
    return OkHttpEngineHook { builder ->
        builder.sslSocketFactory(ctx.socketFactory, tm)
        builder.hostnameVerifier { _, _ -> true } // 鍵に固定するのでホスト名は見ない
    }
}
