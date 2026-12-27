package gkx.app.onboarding

import gkx.app.device.RandomNonceSource
import gkx.crypto.Hashes
import gkx.platform.Clock
import gkx.platform.HttpEngineOptions
import gkx.platform.PinnedTls
import gkx.platform.Sha256
import gkx.platform.SystemClock
import gkx.platform.createHttpClient
import gkx.storage.LocalDb
import gkx.sync.ApiResult
import gkx.sync.HelloInfo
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
): OnboardingResult<ServerConnection> = when (val r = establishWithHello(connector, serverUrl, fingerprint, expectedServerId)) {
    is OnboardingResult.Err -> r
    is OnboardingResult.Ok -> OnboardingResult.Ok(r.value.first)
}

/** [establish] と同じ。確認に使った hello の応答(系統の識別子 `restore_id` を含む)も返す。 */
internal suspend fun establishWithHello(
    connector: ServerConnector,
    serverUrl: String,
    fingerprint: String,
    expectedServerId: String,
): OnboardingResult<Pair<ServerConnection, HelloInfo>> {
    val conn = connector.connect(serverUrl, fingerprint)
    var hello: HelloInfo? = null
    val err: OnboardingError? = when (val r = conn.api.hello()) {
        is ApiResult.Failure -> r.error.toOnboarding(CLIENT_PROTO)
        is ApiResult.Ok -> when (val d = ProtocolNegotiator.decide(CLIENT_PROTO, r.value.proto, r.value.minProto)) {
            is ProtocolNegotiator.Decision.AppUpdateRequired -> OnboardingError.AppUpdateRequired(d.serverProto, d.minProto)
            is ProtocolNegotiator.Decision.ServerUpdateRequired -> OnboardingError.ServerUpdateRequired(d.serverProto, d.minProto)
            ProtocolNegotiator.Decision.Compatible ->
                if (r.value.serverId != expectedServerId) OnboardingError.ServerIdMismatch(expectedServerId, r.value.serverId) else null
        }.also { hello = r.value }
    }
    if (err != null) {
        conn.close()
        return fail(err)
    }
    return OnboardingResult.Ok(conn to hello!!)
}

/**
 * 導入・新端末登録・復旧の直後に端末が採用する系統の保存値(付録 B.3a「端末の受け入れ条件」)。
 * 保存データが無く巻き戻すものが無いので、サーバーの `restore_id` をそのまま採用し、`restore_head_seq` = 0、
 * 下限 `declared_at_floor` = 導入時刻 − 86400 秒【仮定】(ARCH の初期値)にする。
 * 端末の DB を開いたら、同期の前に [applyTo] を呼ぶ(呼ばなくても、最初の同期でサーバーの値を採用する。同じ考え方の下限になる)。
 */
class InitialRestoreLineage(val restoreId: String, val declaredAtFloor: Long) {
    fun applyTo(db: LocalDb) = db.setRestoreLineage(restoreId, 0, declaredAtFloor, null)

    override fun toString(): String = "InitialRestoreLineage(restoreId=$restoreId, declaredAtFloor=$declaredAtFloor)"

    companion object {
        const val FLOOR_OFFSET_SECONDS: Long = 86_400

        internal fun from(hello: HelloInfo, clock: Clock): InitialRestoreLineage? =
            hello.restoreId?.let { InitialRestoreLineage(it, clock.nowEpochMillis() / 1000 - FLOOR_OFFSET_SECONDS) }
    }
}
