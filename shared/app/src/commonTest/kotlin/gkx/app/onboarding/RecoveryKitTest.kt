package gkx.app.onboarding

import gkx.crypto.RecoveryCodeCodec
import gkx.crypto.SecretKeyCodec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RecoveryKitTest {
    private val sk = SecretKeyCodec.encode(ByteArray(16) { (it * 3 + 1).toByte() })
    private val rc = RecoveryCodeCodec.encode(ByteArray(16) { (it * 5 + 9).toByte() })
    private val ak = ByteArray(32) { (it + 40).toByte() }
    private val kit = RecoveryKit("https://gk.example.ts.net/", FP, "srv-1", "11111111-2222-4333-8444-555555555555", sk, rc, ak)

    @Test
    fun kitHasConnectionInfoAndSecretKeyButQrOmitsSecretKey() {
        val text = kit.printableText()
        for (part in listOf(kit.serverUrl, kit.spkiFingerprint, kit.accountId, kit.secretKeyDisplay, kit.recoveryCodeDisplay)) assertTrue(text.contains(part), part)
        assertTrue(text.contains("復旧コード"))
        assertTrue(text.contains("金庫"), "厳重保管の注意(T-13)")
        assertFalse(kit.connectQrPayload().contains(sk))
        assertFalse(kit.connectQrPayload().contains(rc), "QR に RC は載せない")
        assertFalse(kit.toString().contains(sk))
        assertFalse(kit.toString().contains(rc))
        assertTrue(kit.unrecoverableIfBothLost)
        assertTrue(text.contains("両方をなくすと"))
    }

    @Test
    fun connectQrRoundTripsAndRejectsGarbage() {
        val info = RecoveryKit.parseConnectQr(kit.connectQrPayload())
        assertEquals(KitConnectInfo(kit.serverUrl, FP, "srv-1", kit.accountId, ak), info)
        assertTrue(info!!.adminSignPk.contentEquals(ak), "信頼の起点 ak が接続情報に載る")
        assertTrue(kit.printableText().contains(gkx.app.common.b64(ak)), "印字面にも載る")
        // ak の無い古い形式・壊れた ak・正規形でないアカウント ID は読めない
        val noAk = kit.connectQrPayload().substringBefore("&ak=")
        assertNull(RecoveryKit.parseConnectQr(noAk))
        assertNull(RecoveryKit.parseConnectQr("$noAk&ak=AAAA"))
        assertNull(RecoveryKit.parseConnectQr(kit.connectQrPayload().replace("11111111-2222", "1111111A-2222")))
        assertNull(RecoveryKit.parseConnectQr("gkx://connect?v=1&u=http%3A%2F%2Fx&fp=$FP&sid=s&m=${kit.accountId}&ak=${urlEnc(gkx.app.common.b64(ak))}"))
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
        f.confirm(sk, rc) // 保存申告なしの確認は無視
        assertIs<KitSaveState.Presented>(f.state)
        f.markSaved(KitSaveMethod.PRINTED)
        assertIs<KitSaveState.SavedClaimed>(f.state)
        assertFalse(f.proceed(), "申告だけでは進めない")
        f.confirm("WRONG-KEY", "WRONG-CODE")
        assertTrue((f.state as KitSaveState.SavedClaimed).mismatch)
        assertFalse(f.proceed())
        f.confirm(sk, "WRONG-CODE")
        assertEquals(false, (f.state as KitSaveState.SavedClaimed).secretKeyMismatch)
        assertEquals(true, (f.state as KitSaveState.SavedClaimed).recoveryCodeMismatch, "SK だけ合っていても確認済みにならない")
        f.confirm("WRONG-KEY", rc)
        assertEquals(true, (f.state as KitSaveState.SavedClaimed).secretKeyMismatch, "RC だけ合っていても確認済みにならない")
        f.confirm(rc, sk) // 取り違えて入力しても通らない(SK 欄に RC は入れられない)
        assertTrue((f.state as KitSaveState.SavedClaimed).mismatch)
        assertFalse(f.proceed())
        f.confirm(sk.lowercase().replace("-", " "), rc.lowercase().replace("-", ""))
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
        f.confirm(sk, rc)
        assertIs<KitSaveState.Confirmed>(f.state)
        f.back() // 確認の取り消し: 再入力が必要
        assertIs<KitSaveState.SavedClaimed>(f.state)
        assertFalse(f.proceed())
        f.confirm(sk, rc)
        f.restart() // やり直し
        assertIs<KitSaveState.Presented>(f.state)
        assertFalse(f.proceed())
        f.markSaved(KitSaveMethod.OTHER)
        f.confirm(sk, rc)
        assertTrue(f.proceed())
        f.back()
        f.restart()
        f.markSaved(KitSaveMethod.PRINTED)
        assertIs<KitSaveState.Completed>(f.state, "完了後のイベントは無視")
        assertTrue(f.state.unrecoverableIfBothLost)
    }

    /** 決まった値を返す乱数(区切りの選び方を固定する)。 */
    private class FixedRandom(private vararg val values: Long) : gkx.platform.RandomSource {
        private var i = 0
        override fun nextBytes(size: Int): ByteArray = ByteArray(size)
        override fun nextLong(): Long = values[i++ % values.size]
    }

    private fun group(display: String, n: Int) = display.split('-')[n - 1]

    @Test
    fun printedOrFileAsksForOneGroupOfEach() {
        for (method in listOf(KitSaveMethod.PRINTED, KitSaveMethod.FILE, KitSaveMethod.PASSWORD_MANAGER)) {
            val f = KitSaveFlow(kit, FixedRandom(4, 8)) // (4 ushr 1) % 5 + 1 = 3、(8 ushr 1) % 5 + 1 = 5
            f.markSaved(method)
            val s = assertIs<KitSaveState.SavedClaimed>(f.state)
            assertEquals(KitCheck.Groups(3, 5), s.check, "$method")
            f.confirm(group(sk, 2), group(rc, 5)) // 違う区切り
            assertEquals(true, (f.state as KitSaveState.SavedClaimed).secretKeyMismatch)
            assertEquals(false, (f.state as KitSaveState.SavedClaimed).recoveryCodeMismatch)
            f.confirm(group(sk, 3), "")
            assertEquals(true, (f.state as KitSaveState.SavedClaimed).recoveryCodeMismatch, "片方だけでは確認済みにならない")
            assertIs<KitSaveState.SavedClaimed>(f.state)
            f.confirm(" " + group(sk, 3).lowercase() + " ", group(rc, 5))
            val c = assertIs<KitSaveState.Confirmed>(f.state, "$method")
            assertEquals(KitCheck.Groups(3, 5), c.check)
        }
    }

    @Test
    fun groupCheckAcceptsFullTextAndCrockfordLookalikes() {
        val f = KitSaveFlow(kit, FixedRandom(0, 0))
        f.markSaved(KitSaveMethod.PRINTED)
        f.confirm(sk, rc) // 全文でも確認できる
        assertIs<KitSaveState.Confirmed>(f.state)

        val g = KitSaveFlow(kit, FixedRandom(0, 0))
        g.markSaved(KitSaveMethod.FILE)
        val loose = { x: String -> x.replace('1', 'l').replace('0', 'o') } // I / L は 1、O は 0 と読む
        g.confirm(loose(group(sk, 1)), loose(group(rc, 1)))
        assertIs<KitSaveState.Confirmed>(g.state)

        val h = KitSaveFlow(kit, FixedRandom(0, 0))
        h.markSaved(KitSaveMethod.PRINTED)
        h.confirm(group(sk, 1).dropLast(1), group(rc, 1) + "X") // 4 文字・6 文字は通さない
        assertIs<KitSaveState.SavedClaimed>(h.state)
        h.confirm(group(rc, 1), group(sk, 1)) // SK と RC の取り違え
        assertIs<KitSaveState.SavedClaimed>(h.state)
    }

    @Test
    fun handCopiedKitStillNeedsFullText() {
        val f = KitSaveFlow(kit, FixedRandom(0, 0))
        f.markSaved(KitSaveMethod.OTHER)
        assertEquals(KitCheck.Full, (f.state as KitSaveState.SavedClaimed).check)
        f.confirm(group(sk, 1), group(rc, 1)) // 区切りだけでは通さない(写し間違いを見つけるため)
        assertIs<KitSaveState.SavedClaimed>(f.state)
        f.confirm(sk, rc)
        assertIs<KitSaveState.Confirmed>(f.state)
    }

    @Test
    fun groupsStayInRangeAndAreKeptUntilRestart() {
        val values = longArrayOf(Long.MIN_VALUE, Long.MAX_VALUE, -1, 0, 7, -12345)
        val f = KitSaveFlow(kit, FixedRandom(*values))
        repeat(values.size) {
            f.markSaved(KitSaveMethod.PRINTED)
            val g = (f.state as KitSaveState.SavedClaimed).check as KitCheck.Groups
            assertTrue(g.secretKeyGroup in 1..KitSaveFlow.CHECK_GROUPS && g.recoveryCodeGroup in 1..KitSaveFlow.CHECK_GROUPS, "$g")
            f.confirm("WRONG", "WRONG")
            assertEquals(g, (f.state as KitSaveState.SavedClaimed).check, "不一致でも区切りは変えない")
            f.confirm(group(sk, g.secretKeyGroup), group(rc, g.recoveryCodeGroup))
            f.back() // 確認の取り消しでも同じ区切り
            assertEquals(g, (f.state as KitSaveState.SavedClaimed).check)
            f.restart()
        }
    }
}
