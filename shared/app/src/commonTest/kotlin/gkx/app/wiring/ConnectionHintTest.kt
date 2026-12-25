package gkx.app.wiring

import gkx.sync.SyncStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** つながらないときの「Tailscale を開く」の判定(FR-030。T137)。 */
class ConnectionHintTest {
    private val ts = "https://gilkaxa.tail1234.ts.net:8443"

    @Test
    fun onlyHostsUnderTsNetAreTailscale() {
        for (u in listOf(ts, "https://a.ts.net", "https://A.TS.NET./x", "https://u@host.tailnet.ts.net:443/v1")) assertTrue(isTailscaleServer(u), u)
        for (u in listOf("https://ts.net", "https://evil-ts.net", "https://a.ts.net.example.com", "https://example.com/a.ts.net", "https://example.com?h=a.ts.net", "https://100.64.0.1:8443", "a.ts.net", "")) {
            assertFalse(isTailscaleServer(u), u)
        }
    }

    @Test
    fun hintIsShownOnlyForANetworkFailureToATailscaleServerWhileTheDeviceIsOnline() {
        fun hint(s: SyncStatus, url: String = ts, online: Boolean = true) = SyncStatusInfo.of(s).connectionHint(url, online)
        val network = SyncStatus.Offline("network_error")
        assertEquals(ConnectionHint.OPEN_TAILSCALE, hint(network))
        // 端末そのものがオフライン・Tailscale でない接続先には出さない
        assertEquals(ConnectionHint.NONE, hint(network, online = false))
        assertEquals(ConnectionHint.NONE, hint(network, url = "https://localhost:8443"))
        // サーバーが応答した失敗・ほかの状態には出さない
        val others = listOf(
            SyncStatus.Offline("rate_limited"), SyncStatus.Offline("server_error_503"), SyncStatus.TlsPinMismatch, SyncStatus.NeverSynced,
            SyncStatus.Syncing, SyncStatus.Idle(1), SyncStatus.AuthFailed("device_revoked"), SyncStatus.Failed("x"), SyncStatus.RestorePending,
        )
        for (s in others) assertEquals(ConnectionHint.NONE, hint(s), s.toString())
        assertEquals(ConnectionHint.OPEN_TAILSCALE, connectionHintForNetworkFailure(ts, deviceOnline = true))
    }
}
