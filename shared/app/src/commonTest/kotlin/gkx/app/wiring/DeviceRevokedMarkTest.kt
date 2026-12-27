package gkx.app.wiring

import gkx.app.admin.AdminResult
import gkx.app.onboarding.KitSaveMethod
import gkx.app.onboarding.OnboardingResult
import gkx.app.onboarding.OnboardingState
import gkx.app.onboarding.RecoveryKit
import gkx.app.recovery.RecoveryError
import gkx.app.recovery.RecoveryResult
import gkx.app.vault.TestDirs
import gkx.app.vault.runSync
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** 端末の無効化の印(ADR-018 (g)): 無効化された端末では、自動入力の入口が手元の写しを開かない。 */
class DeviceRevokedMarkTest {
    private fun onboardAdmin(setup: AppSetup, invite: String): Pair<UnlockedVault, RecoveryKit> {
        val flow = setup.onboarding
        assertIs<OnboardingResult.Ok<Unit>>(runSync { flow.scanInvite(invite) })
        assertIs<OnboardingResult.Ok<Unit>>(runSync { flow.submitPassword("母", "iPhone", "correct horse battery staple") })
        val kit = (flow.state as OnboardingState.SavingKit).save.kit
        flow.markKitSaved(KitSaveMethod.PRINTED)
        flow.confirmKit(kit.secretKeyDisplay, kit.recoveryCodeDisplay)
        assertTrue(flow.next())
        return assertIs<AppResult.Ok<UnlockedVault>>(setup.finishOnboarding()).value to kit
    }

    private fun openReason(dir: String): AutoFillUnavailable? = when (val r = AutoFillReader.open(dir)) {
        is AutoFillOpenResult.Ready -> null.also { r.reader.close() }
        is AutoFillOpenResult.Unavailable -> r.reason
    }

    @Test
    fun revokedDeviceCannotOpenAutoFillUntilItEnrollsAgain() {
        val server = LoopbackServer()
        val adminRt = AppFactory(TestDirs.newTempDir(), server).launch()
        val (admin, _) = onboardAdmin(assertIs<AppState.NotEnrolled>(adminRt.currentState).setup, server.issueInvite("admin"))
        val dir = TestDirs.newTempDir()
        val memberRt = AppFactory(dir, server).launch()
        val (member, _) = onboardAdmin(assertIs<AppState.NotEnrolled>(memberRt.currentState).setup, server.issueInvite("member"))
        server.approveMember(member.memberId)
        runSync { member.syncNow() }
        assertEquals(null, openReason(dir), "無効化の前は開ける")
        assertFalse(DeviceRevokedMark.exists(dir))

        assertIs<AdminResult.Ok<*>>(runSync { assertNotNull(admin.admin).devices.revoke(member.deviceId) })
        assertEquals(null, openReason(dir), "本体が無効化を知るまでは、拡張には分からない")
        runSync { member.syncNow() }
        assertEquals(SyncStatusKind.DEVICE_REVOKED, member.currentSyncStatus.kind)
        assertEquals(AutoFillUnavailable.DEVICE_REVOKED, openReason(dir))

        // 同期をやり直しても、ロックしても、印は残る
        runSync { member.syncNow() }
        member.lock()
        assertEquals(AutoFillUnavailable.DEVICE_REVOKED, openReason(dir))

        // 起動時の見張り(ロック中でも呼ぶ)でも無効化を知って、印を残す
        DeviceRevokedMark.clear(dir)
        assertEquals(RecoveryError.DeviceRevoked, assertIs<RecoveryResult.Err>(runSync { memberRt.familyRecoveryStatus() }).error)
        assertEquals(AutoFillUnavailable.DEVICE_REVOKED, openReason(dir))

        // アプリを終了しても残る(置き場のファイル)
        memberRt.close()
        assertEquals(AutoFillUnavailable.DEVICE_REVOKED, openReason(dir))
        adminRt.close()
    }

    @Test
    fun markIsBoundToTheDeviceIdAndFailsClosed() {
        val server = LoopbackServer()
        val dir = TestDirs.newTempDir()
        val rt = AppFactory(dir, server).launch()
        val (vault, _) = onboardAdmin(assertIs<AppState.NotEnrolled>(rt.currentState).setup, server.issueInvite("admin"))
        runSync { vault.syncNow() }
        val path = "$dir/${DeviceRevokedMark.FILE_NAME}"

        // 前の登録の端末の印(別の ID)は効かない
        writeAppFileAtomically(path, "00000000-0000-4000-8000-0000000003e7")
        assertFalse(DeviceRevokedMark.isSet(dir, vault.deviceId))
        assertEquals(null, openReason(dir))
        // 読めない中身は「無効化されている」に倒す
        for (broken in listOf("", "x", "{\"device_id\":1}")) {
            writeAppFileAtomically(path, broken)
            assertEquals(AutoFillUnavailable.DEVICE_REVOKED, openReason(dir), "中身: $broken")
        }
        // 末尾の改行は許す
        writeAppFileAtomically(path, vault.deviceId + "\n")
        assertTrue(DeviceRevokedMark.isSet(dir, vault.deviceId))

        // 同期が通った(サーバーがこの端末を受け付けている)ら消す
        runSync { vault.syncNow() }
        assertEquals(SyncStatusKind.IDLE, vault.currentSyncStatus.kind)
        assertFalse(DeviceRevokedMark.exists(dir))
        assertEquals(null, openReason(dir))
        rt.close()
    }

    @Test
    fun enrollingAgainClearsTheMarkOfThePreviousDevice() {
        val server = LoopbackServer()
        val dir = TestDirs.newTempDir()
        // 前の端末の印が置き場に残っている(導入し直しの前)
        DeviceRevokedMark.set(dir, "00000000-0000-4000-8000-0000000003e7")
        assertTrue(DeviceRevokedMark.exists(dir))
        assertEquals(AutoFillUnavailable.NOT_ENROLLED, openReason(dir))

        val rt = AppFactory(dir, server).launch()
        val (vault, _) = onboardAdmin(assertIs<AppState.NotEnrolled>(rt.currentState).setup, server.issueInvite("admin"))
        assertFalse(DeviceRevokedMark.exists(dir), "新しい端末として登録したら消す")
        runSync { vault.syncNow() }
        assertEquals(null, openReason(dir))
        rt.close()
    }
}
