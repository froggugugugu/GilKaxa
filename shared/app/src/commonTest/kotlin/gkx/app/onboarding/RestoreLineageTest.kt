package gkx.app.onboarding

import gkx.app.device.MemoryDeviceKeyVault
import gkx.app.vault.TestDirs
import gkx.platform.ManualClock
import gkx.storage.LocalDb
import gkx.storage.ResyncPhase
import gkx.storage.createSqlDriver
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/**
 * 導入・新端末登録・復旧の直後に、hello の `restore_id` と下限(導入時刻 − 86400 秒)を端末の保存値にする(付録 B.3a、T74)。
 * 復旧と新端末登録は同期を使わないので、サーバーが復元されて宣言が無い(端末から見ると RestorePending)間でも成功する。
 */
class RestoreLineageTest {
    private val clock = ManualClock(1_850_000_000_000)
    private val nowSec = 1_850_000_000L
    private val restoredId = "d98eb576359ef23b8c956ecc2dec0822"

    private fun <T> OnboardingResult<T>.ok(): T = (this as? OnboardingResult.Ok)?.value ?: error("失敗: $this")

    private suspend fun onboard(server: FakeServer, vault: gkx.app.device.DeviceKeyVault): Onboarded {
        server.invites[TOKEN] = "admin"
        val flow = OnboardingFlow(EnrollUseCase(server, vault, kdfParams = FastKdf, clock = clock))
        check(flow.scanInvite(inviteQr("admin", token = TOKEN)) is OnboardingResult.Ok)
        check(flow.submitPassword("母", "iPhone", "pw-1") is OnboardingResult.Ok)
        val kit = (flow.state as OnboardingState.SavingKit).save.kit
        flow.markKitSaved(KitSaveMethod.PRINTED)
        flow.confirmKit(kit.secretKeyDisplay, kit.recoveryCodeDisplay)
        check(flow.next())
        return Onboarded(flow.account()!!, kit)
    }

    private fun freshDb() = LocalDb.open(createSqlDriver(TestDirs.newTempDir(), "gk.db"), { "bak-$it.db" })

    @Test
    fun enrollAdoptsTheServerLineageWithFloorOneDayBeforeEnrollment() = runSync<Unit> {
        val server = FakeServer()
        val e = onboard(server, MemoryDeviceKeyVault())
        val l = e.account.restoreLineage!!
        assertEquals(server.restoreId, l.restoreId)
        assertEquals(nowSec - 86_400, l.declaredAtFloor)

        val db = freshDb()
        assertNull(db.restoreState().restoreId, "保存値は未設定から始まる")
        l.applyTo(db)
        val st = db.restoreState()
        assertEquals(server.restoreId, st.restoreId)
        assertEquals(0L, st.restoreHeadSeq)
        assertEquals(nowSec - 86_400, st.declaredAtFloor)
        assertNull(st.declaredRestoreId)
        assertEquals(ResyncPhase.None, st.phase)
        db.close()
    }

    @Test
    fun deviceEnrollAndRecoverSucceedWhileTheServerIsRestoredButUndeclared() = runSync<Unit> {
        val server = FakeServer()
        val e = onboard(server, MemoryDeviceKeyVault())
        // サーバーを復元した(宣言はまだ無い)
        server.restoreId = restoredId
        server.restoreEpoch = 1
        server.restoreDeclared = false

        val dev = DeviceEnrollUseCase(server, MemoryDeviceKeyVault(), gkx.crypto.SystemRandom, TestKdfPolicy, clock)
            .enroll(e.kit.connectInfo(), e.kit.secretKeyDisplay, "pw-1", "iPad").ok()
        assertEquals(restoredId, dev.restoreLineage!!.restoreId, "新端末は復元後の系統をそのまま採用する")
        assertEquals(nowSec - 86_400, dev.restoreLineage!!.declaredAtFloor)

        clock.advanceBy(60_000)
        val rec = RecoverUseCase(server, MemoryDeviceKeyVault(), kdfParams = FastKdf, clock = clock)
            .recover(e.kit.connectInfo(), e.kit.secretKeyDisplay, e.kit.recoveryCodeDisplay, "pw-2", "新しい iPhone")
        val a = assertIs<OnboardingResult.Ok<EnrolledAccount>>(rec).value
        assertEquals(restoredId, a.restoreLineage!!.restoreId, "復旧は RestorePending の間でも成功し、系統を採用する")
        assertEquals(nowSec + 60 - 86_400, a.restoreLineage!!.declaredAtFloor)
    }

    @Test
    fun helloWithoutRestoreIdIsRejectedAsMalformed() = runSync<Unit> {
        val server = FakeServer()
        server.rewrite = { r, res ->
            if (r.path == "/v1/hello") gkx.sync.HttpResponseData(200, emptyMap(), "{\"proto\":1,\"min_proto\":1,\"server_id\":\"srv-1\",\"server_version\":\"0.1.0\"}".encodeToByteArray())
            else res
        }
        val r = EnrollUseCase(server, MemoryDeviceKeyVault(), kdfParams = FastKdf, clock = clock).connect(inviteQr("admin"))
        val err = (r as OnboardingResult.Err).error
        assertIs<OnboardingError.Api>(err, "契約どおり restore_id は必須")
    }
}
