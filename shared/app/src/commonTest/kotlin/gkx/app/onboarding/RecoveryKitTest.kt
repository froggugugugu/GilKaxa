package gkx.app.onboarding

import gkx.crypto.SecretKeyCodec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RecoveryKitTest {
    private val sk = SecretKeyCodec.encode(ByteArray(16) { (it * 3 + 1).toByte() })
    private val kit = RecoveryKit("https://gk.example.ts.net/", FP, "srv-1", "11111111-2222-4333-8444-555555555555", sk)

    @Test
    fun kitHasConnectionInfoAndSecretKeyButQrOmitsSecretKey() {
        val text = kit.printableText()
        for (part in listOf(kit.serverUrl, kit.spkiFingerprint, kit.accountId, kit.secretKeyDisplay)) assertTrue(text.contains(part), part)
        assertFalse(kit.connectQrPayload().contains(sk))
        assertFalse(kit.toString().contains(sk))
        assertTrue(kit.unrecoverableIfBothLost)
        assertTrue(text.contains("両方をなくすと"))
    }

    @Test
    fun connectQrRoundTripsAndRejectsGarbage() {
        val info = RecoveryKit.parseConnectQr(kit.connectQrPayload())
        assertEquals(KitConnectInfo(kit.serverUrl, FP, "srv-1", kit.accountId), info)
        assertNull(RecoveryKit.parseConnectQr("gkx://connect?v=1&u=http%3A%2F%2Fx&fp=$FP&sid=s&m=${kit.accountId}"))
        assertNull(RecoveryKit.parseConnectQr(kit.connectQrPayload().replace("v=1", "v=9")))
        assertNull(RecoveryKit.parseConnectQr(kit.connectQrPayload().replace("fp=", "xx=")))
        assertNull(RecoveryKit.parseConnectQr("nonsense"))
    }

    @Test
    fun cannotProceedUntilConfirmed() {
        val f = KitSaveFlow(kit)
        assertIs<KitSaveState.Presented>(f.state)
        assertFalse(f.state.canProceed)
        assertFalse(f.proceed(), "提示しただけでは進めない")
        f.confirm(sk) // 保存申告なしの確認は無視
        assertIs<KitSaveState.Presented>(f.state)
        f.markSaved(KitSaveMethod.PRINTED)
        assertIs<KitSaveState.SavedClaimed>(f.state)
        assertFalse(f.proceed(), "申告だけでは進めない")
        f.confirm("WRONG-KEY")
        assertTrue((f.state as KitSaveState.SavedClaimed).mismatch)
        assertFalse(f.proceed())
        f.confirm(sk.lowercase().replace("-", " "))
        assertIs<KitSaveState.Confirmed>(f.state)
        assertTrue(f.state.canProceed)
        assertTrue(f.proceed())
        assertIs<KitSaveState.Completed>(f.state)
    }

    @Test
    fun backAndRestartNeverLeaveAConfirmedStateBehind() {
        val f = KitSaveFlow(kit)
        f.back() // Presented で戻っても壊れない
        assertIs<KitSaveState.Presented>(f.state)
        f.markSaved(KitSaveMethod.FILE)
        f.back()
        assertIs<KitSaveState.Presented>(f.state)
        f.markSaved(KitSaveMethod.FILE)
        f.confirm(sk)
        assertIs<KitSaveState.Confirmed>(f.state)
        f.back() // 確認の取り消し: 再入力が必要
        assertIs<KitSaveState.SavedClaimed>(f.state)
        assertFalse(f.proceed())
        f.confirm(sk)
        f.restart() // やり直し
        assertIs<KitSaveState.Presented>(f.state)
        assertFalse(f.proceed())
        f.markSaved(KitSaveMethod.OTHER)
        f.confirm(sk)
        assertTrue(f.proceed())
        f.back()
        f.restart()
        f.markSaved(KitSaveMethod.PRINTED)
        assertIs<KitSaveState.Completed>(f.state, "完了後のイベントは無視")
        assertTrue(f.state.unrecoverableIfBothLost)
    }
}
