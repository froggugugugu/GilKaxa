package gkx.app.onboarding

import gkx.app.device.RandomNonceSource
import gkx.crypto.Hashes
import gkx.platform.Clock
import gkx.platform.HttpEngineOptions
import gkx.platform.PinnedTls
import gkx.platform.Sha256
import gkx.platform.SystemClock
import gkx.platform.createHttpClient
import gkx.sync.ApiResult
import gkx.sync.CLIENT_PROTO
import gkx.sync.KtorTransport
import gkx.sync.NonceSource
import gkx.sync.ProtocolNegotiator

/** 固定済みの 1 接続(SPKI 指紋を固定した TLS 上の [OnboardingApi])。使い終わったら [close]。 */
interface ServerConnection {
    val api: OnboardingApi
    fun close()
}

/** QR / キットの URL と指紋から接続を作る差し込み口。実機は [PinnedServerConnector]、テストは模擬サーバーを返す。 */
fun interface ServerConnector {
    fun connect(serverUrl: String, fingerprint: String): ServerConnection
}

/** 本番の接続: `PinnedTls`(システム CA を使わず SPKI 指紋で固定。ARCH §12.3)+ Ktor + [KtorTransport]。 */
class PinnedServerConnector(
    private val clock: Clock = SystemClock,
    private val nonces: NonceSource = RandomNonceSource(),
) : ServerConnector {
    override fun connect(serverUrl: String, fingerprint: String): ServerConnection {
        val pin = PinnedTls(fingerprint, Sha256 { Hashes.sha256(it) })
        val client = createHttpClient(HttpEngineOptions(tlsHook = pin.hook))
        val onboardingApi = OnboardingApi(KtorTransport(client, serverUrl), nonces, clock, CLIENT_PROTO, pin::isPinFailure)
        return object : ServerConnection {
            override val api: OnboardingApi = onboardingApi
            override fun close() = client.close()
        }
    }
}

/**
 * 接続を固定して `/v1/hello` で規約と server_id を確認する(A.4 導入手順 2)。成功すると開いた接続を返す(呼び出し側が閉じる)。
 * 失敗時は接続を閉じてエラーを返す。
 */
internal suspend fun establish(
    connector: ServerConnector,
    serverUrl: String,
    fingerprint: String,
    expectedServerId: String,
): OnboardingResult<ServerConnection> {
    val conn = connector.connect(serverUrl, fingerprint)
    val err: OnboardingError? = when (val r = conn.api.hello()) {
        is ApiResult.Failure -> r.error.toOnboarding(CLIENT_PROTO)
        is ApiResult.Ok -> when (val d = ProtocolNegotiator.decide(CLIENT_PROTO, r.value.proto, r.value.minProto)) {
            is ProtocolNegotiator.Decision.AppUpdateRequired -> OnboardingError.AppUpdateRequired(d.serverProto, d.minProto)
            is ProtocolNegotiator.Decision.ServerUpdateRequired -> OnboardingError.ServerUpdateRequired(d.serverProto, d.minProto)
            ProtocolNegotiator.Decision.Compatible ->
                if (r.value.serverId != expectedServerId) OnboardingError.ServerIdMismatch(expectedServerId, r.value.serverId) else null
        }
    }
    if (err != null) {
        conn.close()
        return fail(err)
    }
    return OnboardingResult.Ok(conn)
}
