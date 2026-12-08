package gkx.app.wiring

import gkx.app.device.RandomNonceSource
import gkx.app.onboarding.OnboardingApi
import gkx.app.onboarding.ServerConnection
import gkx.app.onboarding.ServerConnector
import gkx.crypto.Hashes
import gkx.crypto.RandomSource
import gkx.platform.Clock
import gkx.platform.HttpEngineOptions
import gkx.platform.PinnedTls
import gkx.platform.Sha256
import gkx.platform.createHttpClient
import gkx.sync.CLIENT_PROTO
import gkx.sync.KtorTransport
import gkx.sync.Transport

/** SPKI 指紋で固定した 1 本の接続。導入・同期・管理の API クライアントがこの [transport] を共有する。 */
internal class ServerLink(val transport: Transport, val isPinFailure: (Throwable) -> Boolean, private val onClose: () -> Unit) {
    private var closed = false

    fun close() {
        if (closed) return
        closed = true
        onClose()
    }
}

/** URL と指紋から [ServerLink] を開く口。本番は [PinnedServerLinks]、テストは模擬サーバー。 */
internal fun interface ServerLinks {
    fun open(serverUrl: String, fingerprint: String): ServerLink
}

/** 本番: `PinnedTls`(システム CA を使わず SPKI 指紋で固定。ARCH §12.3)+ OS 標準の HTTP エンジン + [KtorTransport]。 */
internal object PinnedServerLinks : ServerLinks {
    override fun open(serverUrl: String, fingerprint: String): ServerLink {
        val pin = PinnedTls(fingerprint, Sha256 { Hashes.sha256(it) })
        val client = createHttpClient(HttpEngineOptions(tlsHook = pin.hook))
        return ServerLink(KtorTransport(client, serverUrl), pin::isPinFailure) { client.close() }
    }
}

/** 導入系ユースケースが使う [ServerConnector] を [ServerLinks] から作る(接続の作り方を 1 か所にまとめる)。 */
internal fun ServerLinks.asConnector(clock: Clock, random: RandomSource): ServerConnector = ServerConnector { url, fp ->
    val link = open(url, fp)
    val api = OnboardingApi(link.transport, RandomNonceSource(random), clock, CLIENT_PROTO, link.isPinFailure)
    object : ServerConnection {
        override val api: OnboardingApi = api
        override fun close() = link.close()
    }
}
