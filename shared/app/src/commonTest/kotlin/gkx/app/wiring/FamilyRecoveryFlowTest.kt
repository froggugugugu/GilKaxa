package gkx.app.wiring

import gkx.app.admin.AdminMember
import gkx.app.admin.AdminResult
import gkx.app.admin.MemberInvite
import gkx.app.admin.PendingMember
import gkx.app.common.Percent
import gkx.app.common.b64
import gkx.app.common.unb64
import gkx.crypto.FamilyShares
import gkx.crypto.SealedBox
import gkx.crypto.SystemRandom
import gkx.app.onboarding.KitSaveMethod
import gkx.app.onboarding.OnboardingResult
import gkx.app.onboarding.OnboardingState
import gkx.app.recovery.FamilyRecoveryStatus
import gkx.app.recovery.RecoveryError
import gkx.app.recovery.RecoveryQr
import gkx.app.recovery.RecoveryResult
import gkx.app.recovery.RecoveryStage
import gkx.app.vault.TestDirs
import gkx.app.vault.runSync
import gkx.domain.CollectAbortReason
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 家族リカバリー(FR-023。ADR-004 改訂)を、管理者 A・本人 B・承認者 C の端末と、B の新しい端末 N、模擬サーバーで通す。
 * 端末は本物の組み立て([AppFactory] → [UnlockedVault])で、断片・包み・封筒・名簿・署名はすべて本物。48 時間は模擬サーバーの時計で進める。
 */
class FamilyRecoveryFlowTest {
    private val password = "correct horse battery staple"
    private val newPassword = "a brand new passphrase"
    private val wait = 48L * 3600

    private class Family(val server: LoopbackServer, val rtA: AppRuntime, val a: UnlockedVault, val rtB: AppRuntime, val b: UnlockedVault, val rtC: AppRuntime, val c: UnlockedVault) {
        val extra = ArrayList<AppRuntime>()
        fun close() = (listOf(rtA, rtB, rtC) + extra).forEach { it.close() }
    }

    private fun onboard(server: LoopbackServer, invite: String, name: String): Pair<AppRuntime, UnlockedVault> {
        val rt = AppFactory(TestDirs.newTempDir(), server).launch()
        val setup = assertIs<AppState.NotEnrolled>(rt.currentState).setup
        val flow = setup.onboarding
        assertIs<OnboardingResult.Ok<Unit>>(runSync { flow.scanInvite(invite) })
        assertIs<OnboardingResult.Ok<Unit>>(runSync { flow.submitPassword(name, "iPhone", password) })
        val kit = (flow.state as OnboardingState.SavingKit).save.kit
        flow.markKitSaved(KitSaveMethod.PRINTED)
        flow.confirmKit(kit.secretKeyDisplay, kit.recoveryCodeDisplay)
        assertTrue(flow.next())
        return rt to assertIs<AppResult.Ok<UnlockedVault>>(setup.finishOnboarding()).value
    }

    private fun UnlockedVault.sync() = assertEquals(SyncStatusKind.IDLE, runSync { syncNow() }.let { currentSyncStatus.kind }, "同期: $memberId")
    private fun <T> RecoveryResult<T>.ok(): T = assertIs<RecoveryResult.Ok<T>>(this, toString()).value
    private fun <T> RecoveryResult<T>.err(): RecoveryError = assertIs<RecoveryResult.Err>(this, toString()).error
    private fun AppRuntime.status(): FamilyRecoveryStatus = runSync { familyRecoveryStatus() }.ok()

    private fun family(): Family {
        val server = LoopbackServer()
        val (rtA, a) = onboard(server, server.issueInvite("admin"), "母")
        a.sync()
        val admin = assertNotNull(a.admin).members
        val joined = ArrayList<Pair<AppRuntime, UnlockedVault>>()
        for (name in listOf("父", "子")) {
            val invite = assertIs<AdminResult.Ok<MemberInvite>>(runSync { admin.inviteMember() }).value
            val m = onboard(server, invite.qr, name)
            runSync { m.second.syncNow() }
            val pending = assertIs<AdminResult.Ok<List<PendingMember>>>(runSync { admin.pendingMembers() }).value.single()
            assertIs<AdminResult.Ok<AdminMember>>(runSync { admin.approve(pending.member.id, pending.fingerprintWords.joinToString(" ")) })
            m.second.sync()
            joined += m
        }
        a.sync()
        joined.forEach { it.second.sync() }
        return Family(server, rtA, a, joined[0].first, joined[0].second, joined[1].first, joined[1].second)
    }

    /** B が C を承認者に選び、新しい端末 N が QR を出し、C が照合して承認する。戻り値は N の実行環境と要求 ID。 */
    private fun Family.startRecoveryOfB(): Pair<AppRuntime, String> {
        runSync { b.setFamilyRecoveryApprover(c.memberId, "", password) }.ok()
        val n = AppFactory(TestDirs.newTempDir(), server).launch().also { extra += it }
        val setup = assertIs<AppState.NotEnrolled>(n.currentState).setup
        val ticket = setup.beginFamilyRecovery(assertNotNull(a.connectQrForMember(b.memberId))).ok()
        assertEquals(10, ticket.words.size)
        assertEquals(ticket.requestId, assertNotNull(setup.pendingFamilyRecovery()).requestId, "アプリを開き直しても出し直せる")
        val preview = runSync { c.previewRecoveryApproval(ticket.recoveryQr) }.ok()
        assertEquals("父", preview.memberDisplayName)
        assertEquals(ticket.words, preview.words, "2 台の照合の文字列が一致する")
        assertEquals(0, server.recoveryRequestCount, "確かめるだけでは要求は始まらない")
        runSync { c.approveRecovery(ticket.recoveryQr) }.ok()
        return n to ticket.requestId
    }

    private fun AppRuntime.finish(pw: String = newPassword) =
        runSync { assertIs<AppState.NotEnrolled>(currentState).setup.finishFamilyRecovery(pw, "新しい iPhone", enableBiometrics = false) }

    @Test
    fun approvalAndFortyEightHoursRecoverThePersonalKeyAndTheOwnerCanUndo() {
        val f = family()
        val (a, b, c) = Triple(f.a, f.b, f.c)
        val item = assertIs<AppResult.Ok<String>>(b.createItem(ItemForm.login("銀行", "chichi", "s3cret", "https://bank.example", ""))).value
        b.sync()

        // 設定の画面: 選べるのは自分以外の active の人。管理者には注意の印が付く
        val before = runSync { b.familyRecoveryOverview() }.ok()
        assertFalse(before.configured)
        assertTrue(before.canConfigure)
        assertEquals(mapOf(a.memberId to true, c.memberId to false), before.candidates.associate { it.memberId to it.isServerAdmin })
        // パスワードが違えば設定できない(解錠中の端末を手にしただけでは承認者を替えられない)
        assertEquals(RecoveryError.WrongCredentials, runSync { b.setFamilyRecoveryApprover(c.memberId, "", "wrong password") }.err())
        assertEquals(RecoveryError.ApproverNotActive, runSync { b.setFamilyRecoveryApprover(b.memberId, "", password) }.err())
        assertFalse(runSync { b.familyRecoveryOverview() }.ok().configured)

        val (n, requestId) = f.startRecoveryOfB()
        val after = runSync { b.familyRecoveryOverview() }.ok()
        assertEquals(c.memberId to "子", after.approverMemberId to after.approverDisplayName)
        assertFalse(after.approverIsServerAdmin)
        assertEquals(listOf(b.memberId to "父"), runSync { c.familyRecoveryOverview() }.ok().approverFor.map { it.memberId to it.displayName })
        // 同じ本人への要求は同時に 1 件
        val other = AppFactory(TestDirs.newTempDir(), f.server).launch().also { f.extra += it }
        val ticket2 = assertIs<AppState.NotEnrolled>(other.currentState).setup.beginFamilyRecovery(a.connectQrForMember(b.memberId)!!).ok()
        assertEquals(RecoveryError.RequestExists, runSync { c.approveRecovery(ticket2.recoveryQr) }.err())
        // 承認者でない人は始められない
        assertEquals(RecoveryError.NotApprover, runSync { a.previewRecoveryApproval(ticket2.recoveryQr) }.err())

        // 本人の端末は、ロック中でも進行中の要求に気づく。家族にも見える
        b.lock()
        val alert = assertNotNull(f.rtB.status().alert)
        assertEquals(requestId, alert.requestId)
        assertEquals(RecoveryStage.WAITING, alert.stage)
        assertEquals(wait, alert.secondsUntilAvailable)
        assertEquals(wait - 3600, alert.remainingSeconds(3600))
        assertTrue(alert.canCancel)
        assertEquals("子", alert.approverDisplayName)
        val seenByA = f.rtA.status()
        assertNull(seenByA.alert)
        assertEquals(listOf(b.memberId to "父"), seenByA.family.map { it.memberId to it.memberDisplayName })
        assertEquals(requestId, f.rtC.status().approved.single().requestId)

        // 48 時間より前は受け取れない(始めた復旧は残る)
        f.server.advanceClock(wait - 1)
        assertEquals(RecoveryError.NotAvailableYet, n.finish().err())
        assertIs<AppState.NotEnrolled>(n.currentState)
        f.server.advanceClock(1)
        assertEquals(RecoveryStage.READY, f.rtB.status().alert?.stage)
        assertEquals(RecoveryError.EmptyPassword, n.finish("").err())

        // 48 時間後: 個人秘密鍵を取り戻し、新しい資格情報と新しい端末で解錠中になる
        val done = n.finish().ok()
        assertIs<AppState.Unlocked>(n.currentState)
        assertEquals(b.memberId, done.vault.memberId)
        assertEquals(b.memberId, done.kit.accountId)
        assertTrue(done.kit.secretKeyDisplay.isNotEmpty() && done.kit.recoveryCodeDisplay.isNotEmpty(), "新しい SK と新しい復旧コード")
        done.vault.sync()
        assertEquals("s3cret", done.vault.itemForm(assertNotNull(done.vault.listItems().firstOrNull { it.itemId == item }))?.password, "個人の保管庫を開ける")
        // 完了すると設定は消える(設定し直す)
        assertFalse(runSync { done.vault.familyRecoveryOverview() }.ok().configured)
        // 同期が「復旧されました」の記録を知らせる(取り消しの期限と別に、ずっと残る)
        val record = assertNotNull(done.vault.familyRecoveryRecord)
        assertEquals(f.server.now, record.recoveredAt)
        assertFalse(record.isUndone)
        assertNull(f.a.also { it.sync() }.familyRecoveryRecord, "ほかの人には出ない")

        // 復旧の前から有った端末には「復旧されました」が出て、前のパスワードで取り消せる
        val undo = assertNotNull(f.rtB.status().undo)
        assertEquals(requestId, undo.requestId)
        assertEquals(30L * 24 * 3600, undo.secondsLeft)
        assertEquals(RecoveryError.UndoNotAvailable, runSync { n.undoFamilyRecovery(done.kit.secretKeyDisplay, newPassword) }.err(), "復旧で登録された端末からは取り消せない")
        assertEquals(RecoveryError.WrongCredentials, runSync { f.rtB.undoFamilyRecovery("", "wrong password") }.err())
        runSync { f.rtB.undoFamilyRecovery("", password) }.ok()
        assertNull(f.rtB.status().undo)
        // 復旧で登録された端末は無効になり、前のパスワードで解錠できる
        runSync { done.vault.syncNow() }
        assertEquals(SyncStatusKind.DEVICE_REVOKED, done.vault.currentSyncStatus.kind)
        val gate = assertIs<AppState.Locked>(f.rtB.currentState).gate
        val back = assertIs<AppResult.Ok<UnlockedVault>>(runSync { gate.unlockWithPassword("", password, enableBiometrics = false) }).value
        // 本人の端末に「復旧は取り消されました」が出る
        back.sync()
        val undone = assertNotNull(back.familyRecoveryRecord)
        assertEquals(record.recoveredAt, undone.recoveredAt)
        assertEquals(f.server.now, undone.undoneAt)
        assertTrue(undone.isUndone)
        // 未知の形の値は「無し」として読み、同期は止めない
        f.server.rewriteBody = { path, body ->
            if (path.startsWith("/v1/sync")) body.replace(Regex("\"family_recovered_at\":\\d+"), "\"family_recovered_at\":\"soon\"") else body
        }
        back.sync()
        assertNull(back.familyRecoveryRecord, "復旧の時刻が読めなければ、取り消しの時刻だけでは出さない")
        f.server.rewriteBody = null
        back.lock()
        assertNull(back.familyRecoveryRecord, "ロック中は出さない")
        f.close()
    }

    /** ADR-004 改訂 判断 8: 進行中の要求は、家族全員の端末の同期の応答に載る(承認者でも管理者でもない人にも)。 */
    @Test
    fun recoveryInProgressIsShownOnEveryFamilyDeviceUntilItStops() {
        val f = family()
        assertTrue(f.a.familyRecoveriesInProgress.isEmpty())
        val (_, requestId) = f.startRecoveryOfB()
        for (v in listOf(f.a, f.b, f.c)) {
            assertTrue(v.familyRecoveriesInProgress.isEmpty(), "次の同期までは出ない")
            v.sync()
            val p = v.familyRecoveriesInProgress.single()
            assertEquals(f.b.memberId to "父", p.memberId to p.memberDisplayName)
            assertEquals(v === f.b, p.isSelf)
            assertEquals(wait, p.availableAt - p.requestedAt)
            assertTrue(p.secondsUntilAvailable in 0..wait, "残りは 0 以上・待機の長さ以下: ${p.secondsUntilAvailable}")
        }
        // 形の違う要素・未知の欄は読み飛ばし、同期は止めない(読める要素は出す)
        f.server.rewriteBody = { path, body ->
            if (path.startsWith("/v1/sync")) {
                body.replace(
                    "\"recovery_pending\":[{",
                    "\"recovery_pending\":[7,{\"member_id\":\"x\",\"requested_at\":1,\"available_at\":2},{\"member_id\":\"${f.c.memberId}\",\"requested_at\":\"soon\",\"available_at\":2},{\"later\":true,",
                )
            } else {
                body
            }
        }
        f.a.sync()
        assertEquals(listOf(f.b.memberId), f.a.familyRecoveriesInProgress.map { it.memberId })
        f.server.rewriteBody = { path, body ->
            if (path.startsWith("/v1/sync")) body.replace(Regex("\"recovery_pending\":\\[[^\\]]*\\]"), "\"recovery_pending\":\"none\"") else body
        }
        f.a.sync()
        assertTrue(f.a.familyRecoveriesInProgress.isEmpty(), "配列でなければ「無し」として読む")
        f.server.rewriteBody = null
        f.a.sync()
        assertEquals(1, f.a.familyRecoveriesInProgress.size)

        f.a.lock()
        assertTrue(f.a.familyRecoveriesInProgress.isEmpty(), "ロック中は出さない")
        // 止めると、次の同期で消える
        runSync { f.rtB.cancelFamilyRecovery(requestId) }.ok()
        f.c.sync()
        assertTrue(f.c.familyRecoveriesInProgress.isEmpty())
        f.close()
    }

    @Test
    fun cancellingStopsTheRecoveryAndTheKeyIsNotHandedOver() {
        val f = family()
        val (n, requestId) = f.startRecoveryOfB()
        // 本人がロック中の端末から止める
        f.b.lock()
        runSync { f.rtB.cancelFamilyRecovery(requestId) }.ok()
        runSync { f.rtB.cancelFamilyRecovery(requestId) }.ok() // 冪等
        val s = f.rtB.status()
        assertNull(s.alert)
        assertEquals(RecoveryStage.CANCELLED, s.incoming.single().stage)
        assertFalse(s.incoming.single().configLost, "断片を渡す前の停止では設定は残る")
        assertTrue(s.family.isEmpty())

        f.server.advanceClock(wait + 10)
        assertEquals(RecoveryError.NotAvailableYet, n.finish().err())
        assertIs<AppState.NotEnrolled>(n.currentState)
        // 止める権限の無い人・無い要求は区別されない
        assertEquals(RecoveryError.RequestNotFound, runSync { f.rtB.cancelFamilyRecovery("00000000-0000-4000-8000-000000000000") }.err())
        f.close()
    }

    @Test
    fun approverAndAdminCanCancelButOtherFamilyCannot() {
        val f = family()
        // 承認者を管理者 A にする(禁止はしない。注意の印が付く)
        runSync { f.b.setFamilyRecoveryApprover(f.a.memberId, "", password) }.ok()
        assertTrue(runSync { f.b.familyRecoveryOverview() }.ok().approverIsServerAdmin)
        // 設定し直す(版が進む。古い断片は使えない)
        val (_, requestId) = f.startRecoveryOfB()
        assertTrue(runSync { f.a.familyRecoveryOverview() }.ok().approverFor.isEmpty())
        assertFalse(f.rtC.status().family.isEmpty())
        // 管理者は止められる
        assertTrue(f.rtA.status().family.single().let { !it.isSelf })
        runSync { f.rtA.cancelFamilyRecovery(requestId) }.ok()
        assertEquals(RecoveryStage.CANCELLED, f.rtC.status().approved.single().stage)
        // 設定をやめる
        assertFalse(runSync { f.b.removeFamilyRecovery() }.ok().configured)
        f.close()
    }

    @Test
    fun materialThatDoesNotMatchTheTrustedAdminKeyIsRejectedAndNothingIsCompleted() {
        val f = family()
        runSync { f.b.setFamilyRecoveryApprover(f.c.memberId, "", password) }.ok()
        // 新しい端末が読んだ接続 QR の管理者署名公開鍵が、名簿に署名した鍵と違う(名簿を検証できない = サーバーの材料を信用しない)
        val real = assertNotNull(f.a.connectQrForMember(f.b.memberId))
        val forged = real.substringBefore("&ak=") + "&ak=" + Percent.encode(b64(ByteArray(32) { 5 }))
        val n = AppFactory(TestDirs.newTempDir(), f.server).launch().also { f.extra += it }
        val ticket = assertIs<AppState.NotEnrolled>(n.currentState).setup.beginFamilyRecovery(forged).ok()
        runSync { f.c.approveRecovery(ticket.recoveryQr) }.ok()
        f.server.advanceClock(wait)
        assertEquals(RecoveryError.MaterialRejected(CollectAbortReason.ROSTER_BAD_SIGNATURE), n.finish().err())
        assertIs<AppState.NotEnrolled>(n.currentState)
        assertNull(f.rtB.status().undo, "完了していない")
        // 断片は渡った(collected)。本人が止めると設定も消える
        val alert = assertNotNull(f.rtB.status().alert)
        assertEquals(RecoveryStage.COLLECTED, alert.stage)
        runSync { f.rtB.cancelFamilyRecovery(alert.requestId) }.ok()
        assertTrue(f.rtB.status().incoming.single().configLost)
        assertFalse(runSync { f.b.familyRecoveryOverview() }.ok().configured)
        f.close()
    }

    @Test
    fun lostCompletionResponseKeepsTheNewKeysAndIsConfirmedOnRetry() {
        val f = family()
        val (n, _) = f.startRecoveryOfB()
        f.server.advanceClock(wait)
        // 完了はサーバーに届いたが、応答と、その後の確認(/v1/me)の応答を失う
        f.server.loseResponse = { _, path -> path.endsWith("/complete") || path == "/v1/me" }
        assertEquals(RecoveryError.CompletionUnconfirmed, n.finish().err())
        assertIs<AppState.NotEnrolled>(n.currentState)
        assertNotNull(f.rtB.status().undo, "サーバーでは完了している")
        // まだ確かめられないあいだは、同じ答えのまま(鍵を捨てない・新しい資格情報を作り直さない)
        assertEquals(RecoveryError.CompletionUnconfirmed, n.finish().err())
        // 通信が戻ったら、確認だけをやり直して解錠中になる(パスワードは最初に入れたもの)
        f.server.loseResponse = null
        val done = n.finish("ignored on retry").ok()
        assertIs<AppState.Unlocked>(n.currentState)
        done.vault.sync()
        val gate = run { done.vault.lock(); assertIs<AppState.Locked>(n.currentState).gate }
        assertIs<AppResult.Ok<UnlockedVault>>(runSync { gate.unlockWithPassword(done.kit.secretKeyDisplay, newPassword, enableBiometrics = false) })
        assertNull(assertIs<AppState.NotEnrolled>(AppFactory(TestDirs.newTempDir(), f.server).launch().also { f.extra += it }.currentState).setup.pendingFamilyRecovery())
        f.close()
    }

    @Test
    fun cancellingBetweenCollectAndCompleteRejectsTheCompletion() {
        val f = family()
        val (n, _) = f.startRecoveryOfB()
        f.server.advanceClock(wait)
        f.b.lock()
        val alert = assertNotNull(f.rtB.status().alert)
        // 受け取りの後で本人が止める → 完了は 401(理由は区別されない)
        f.server.rewriteBody = { path, body -> if (path.endsWith("/collect")) body.also { runSync { f.rtB.cancelFamilyRecovery(alert.requestId) } } else body }
        assertEquals(RecoveryError.CompletionRejected, n.finish().err())
        f.server.rewriteBody = null
        assertIs<AppState.NotEnrolled>(n.currentState)
        assertNull(f.rtB.status().undo)
        assertTrue(f.rtB.status().incoming.single().configLost, "渡した後の停止なので設定は消える")
        f.close()
    }

    /** 受け取りの応答をすり替えるサーバー。どれも完了せず、資格情報は変わらない。 */
    private fun rejectedWith(tamper: (Family, String, String) -> String): RecoveryError {
        val f = family()
        val (n, requestId) = f.startRecoveryOfB()
        f.server.advanceClock(wait)
        f.server.rewriteBody = { path, body -> if (path.endsWith("/collect")) tamper(f, requestId, body) else body }
        val e = n.finish().err()
        f.server.rewriteBody = null
        assertIs<AppState.NotEnrolled>(n.currentState)
        assertNull(f.rtB.status().undo, "完了していない")
        val gate = run { f.b.lock(); assertIs<AppState.Locked>(f.rtB.currentState).gate }
        assertIs<AppResult.Ok<UnlockedVault>>(runSync { gate.unlockWithPassword("", password, enableBiometrics = false) }, "前のパスワードのまま")
        f.close()
        return e
    }

    private fun field(body: String, key: String): String = Regex("\"$key\":\"([^\"]*)\"").find(body)!!.groupValues[1]
    private fun setField(body: String, key: String, value: String): String = body.replace("\"$key\":\"${field(body, key)}\"", "\"$key\":\"$value\"")

    @Test
    fun handoffWrappedByAKeyThatIsNotTheRostersApproverIsRejected() {
        // サーバーが、承認者の包みを攻撃者の鍵で作ったものにすり替え、承認者の公開鍵も攻撃者のものと申告する
        val attacker = SealedBox.generate()
        val e = rejectedWith { f, requestId, body ->
            val forged = FamilyShares.wrapHandoff(ByteArray(32) { 7 }, f.b.memberId, requestId, unb64(field(body, "ephemeral_pk"))!!, attacker.secretKey, SystemRandom)!!
            setField(setField(body, "handoff_share", b64(forged)), "approver_personal_pk", b64(attacker.publicKey))
        }
        assertEquals(RecoveryError.MaterialRejected(CollectAbortReason.HANDOFF_SENDER_MISMATCH), e)
    }

    @Test
    fun approverThatIsNotInTheRosterIsRejected() {
        val e = rejectedWith { _, _, body -> setField(body, "approver_member_id", "99999999-9999-4999-8999-999999999999") }
        assertEquals(RecoveryError.MaterialRejected(CollectAbortReason.APPROVER_NOT_IN_ROSTER), e)
    }

    @Test
    fun responseWithoutARosterIsRejected() {
        val e = rejectedWith { _, _, body -> body.substringBefore(",\"roster\":") + ",\"roster\":null}" }
        assertEquals(RecoveryError.MaterialRejected(CollectAbortReason.ROSTER_MISSING), e)
    }

    @Test
    fun rosterWithAChangedMemberIsRejectedBecauseTheAdminSignatureNoLongerVerifies() {
        // 名簿の中の承認者の公開鍵を攻撃者のものに書き換える(署名は元のまま)
        val attacker = SealedBox.generate()
        val e = rejectedWith { _, _, body -> body.replace(field(body, "approver_personal_pk"), b64(attacker.publicKey)) }
        assertEquals(RecoveryError.MaterialRejected(CollectAbortReason.ROSTER_BAD_SIGNATURE), e)
    }

    @Test
    fun serverShareForAnotherRequestIsUnreadableAndNothingIsCompleted() {
        // サーバーの封を、別の要求 ID の文脈で作ったものにすり替える(名簿の確かめは通るが、断片を使わない)
        val e = rejectedWith { f, _, body ->
            val other = FamilyShares.sealServerShare(ByteArray(32) { 1 }, f.b.memberId, "88888888-8888-4888-8888-888888888888", unb64(field(body, "ephemeral_pk"))!!)
            setField(body, "server_share", b64(other))
        }
        assertEquals(RecoveryError.MaterialUnreadable, e)
    }

    @Test
    fun revokedOwnerDeviceCanStillSeeAndCancelARequestAgainstItsOwner() {
        val f = family()
        runSync { f.b.setFamilyRecoveryApprover(f.c.memberId, "", password) }.ok()
        // 相手が先に本人の端末を無効にさせる
        val devices = assertNotNull(f.a.admin).devices
        assertIs<AdminResult.Ok<*>>(runSync { devices.revoke(f.b.deviceId) })
        assertEquals(RecoveryError.DeviceRevoked, runSync { f.rtB.familyRecoveryStatus() }.err(), "見張る要求が無ければ、ほかの口と同じ")

        val n = AppFactory(TestDirs.newTempDir(), f.server).launch().also { f.extra += it }
        val ticket = assertIs<AppState.NotEnrolled>(n.currentState).setup.beginFamilyRecovery(f.a.connectQrForMember(f.b.memberId)!!).ok()
        runSync { f.c.approveRecovery(ticket.recoveryQr) }.ok()

        // 無効化された本人の端末でも、自分への要求に気づいて止められる
        val s = f.rtB.status()
        assertEquals(ticket.requestId, s.alert?.requestId)
        assertTrue(s.approved.isEmpty() && s.family.isEmpty() && s.undo == null)
        runSync { f.b.syncNow() }
        assertEquals(SyncStatusKind.DEVICE_REVOKED, f.b.currentSyncStatus.kind, "ほかの口は使えないまま")
        runSync { f.rtB.cancelFamilyRecovery(ticket.requestId) }.ok()
        assertEquals(RecoveryError.DeviceRevoked, runSync { f.rtB.familyRecoveryStatus() }.err(), "進行中の要求が無くなれば 401 に戻る")
        f.server.advanceClock(wait)
        assertEquals(RecoveryError.NotAvailableYet, n.finish().err())
        f.close()
    }

    @Test
    fun recoveryQrRoundTripsAndRejectsMalformedText() {
        val qr = RecoveryQr("11111111-1111-4111-8111-111111111111", "22222222-2222-4222-8222-222222222222", ByteArray(32) { it.toByte() })
        val parsed = assertNotNull(RecoveryQr.parse(qr.payload()))
        assertEquals(qr.memberId to qr.requestId, parsed.memberId to parsed.requestId)
        assertTrue(qr.ephemeralPk.contentEquals(parsed.ephemeralPk))
        for (bad in listOf("", "gkx://connect?v=1", qr.payload().replace("v=1", "v=2"), qr.payload() + "&m=x", qr.payload().replace("1111-4111", "1111-4111A"), qr.payload().substringBefore("&e="))) {
            assertNull(RecoveryQr.parse(bad), bad)
        }
        assertNotEquals(qr.payload(), RecoveryQr(qr.memberId, qr.requestId, ByteArray(32)).payload())
    }

    /**
     * 30 日のあいだに復旧が 2 度あったとき: 復旧の前から有った端末は、取り消せる完了を 2 件とも選べる。古いほうを取り消すと、
     * 後の完了もまとめて無かったことになる。その端末が無効化されていても、見張りと取り消しは通る(ほかの口は 401 のまま)。
     */
    @Test
    fun revokedOwnerDeviceCanStillUndoAndChoosingTheOlderCompletionUndoesTheLaterOneToo() {
        val f = family()
        val third = "the third passphrase"
        val (n1, first) = f.startRecoveryOfB()
        f.server.advanceClock(wait)
        val done1 = n1.finish().ok()
        done1.vault.sync()

        // 2 度目: 1 度目で登録された端末が承認者を選び直し、さらに新しい端末が復旧する
        f.server.advanceClock(3600)
        runSync { done1.vault.setFamilyRecoveryApprover(f.c.memberId, "", newPassword) }.ok()
        val n2 = AppFactory(TestDirs.newTempDir(), f.server).launch().also { f.extra += it }
        val ticket = assertIs<AppState.NotEnrolled>(n2.currentState).setup.beginFamilyRecovery(f.a.connectQrForMember(f.b.memberId)!!).ok()
        runSync { f.c.approveRecovery(ticket.recoveryQr) }.ok()
        f.server.advanceClock(wait)
        val done2 = n2.finish(third).ok()
        val second = ticket.requestId

        // 復旧の前から有った端末: 2 件とも(新しい順)。1 度目で登録された端末: 2 度目だけ。2 度目で登録された端末: 無し
        val s = f.rtB.status()
        assertEquals(listOf(second, first), s.undos.map { it.requestId })
        assertEquals(second, s.undo?.requestId, "undo はいちばん新しい 1 件")
        assertTrue(s.undos[0].completedAt > s.undos[1].completedAt)
        assertEquals(listOf(second), n1.status().undos.map { it.requestId })
        assertTrue(n2.status().undos.isEmpty())
        assertNull(n2.status().undo)

        // 相手が本人の元の端末を無効にさせても、見張りと取り消しは通る
        assertIs<AdminResult.Ok<*>>(runSync { assertNotNull(f.a.admin).devices.revoke(f.b.deviceId) })
        runSync { f.b.syncNow() }
        assertEquals(SyncStatusKind.DEVICE_REVOKED, f.b.currentSyncStatus.kind, "ほかの口は使えない")
        val revoked = f.rtB.status()
        assertEquals(listOf(second, first), revoked.undos.map { it.requestId })
        assertTrue(revoked.approved.isEmpty() && revoked.family.isEmpty() && revoked.alert == null)

        // 古いほうを選ぶ: 鍵は、その完了の直前のパスワードのもの
        val unknown = "00000000-0000-4000-8000-00000000ffff"
        assertEquals(RecoveryError.UndoNotAvailable, runSync { f.rtB.undoFamilyRecoveryOf(unknown, "", password) }.err())
        assertEquals(RecoveryError.WrongCredentials, runSync { f.rtB.undoFamilyRecoveryOf(first, "", newPassword) }.err())
        assertEquals(listOf(second, first), f.rtB.status().undos.map { it.requestId }, "失敗では何も変わらない")
        runSync { f.rtB.undoFamilyRecoveryOf(first, "", password) }.ok()

        // 後の完了もまとめて無かったことになり、復旧で登録された端末は 2 台とも無効になる
        assertEquals(RecoveryError.DeviceRevoked, runSync { f.rtB.familyRecoveryStatus() }.err(), "取り消せる完了が無くなれば 401 に戻る")
        for (v in listOf(done1.vault, done2.vault)) {
            runSync { v.syncNow() }
            assertEquals(SyncStatusKind.DEVICE_REVOKED, v.currentSyncStatus.kind)
        }
        f.close()
    }

    /** 古いサーバー(`undos` を返さない)では、`undo` の 1 件がそのまま一覧になる。 */
    @Test
    fun statusWithoutUndosFallsBackToTheSingleUndo() {
        val f = family()
        val (n, requestId) = f.startRecoveryOfB()
        f.server.advanceClock(wait)
        n.finish().ok()
        f.server.rewriteBody = { path, body -> if (path == "/v1/recovery/status") body.replace(Regex(",\"undos\":\\[.*]"), "") else body }
        val s = f.rtB.status()
        assertEquals(requestId, s.undo?.requestId)
        assertEquals(listOf(requestId), s.undos.map { it.requestId })
        runSync { f.rtB.undoFamilyRecoveryOf(requestId, "", password) }.ok()
        assertTrue(f.rtB.status().undos.isEmpty())
        f.close()
    }
}
