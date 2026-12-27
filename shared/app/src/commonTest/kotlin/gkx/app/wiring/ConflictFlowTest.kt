package gkx.app.wiring

import gkx.app.admin.AdminMember
import gkx.app.admin.AdminResult
import gkx.app.admin.MemberInvite
import gkx.app.admin.PendingMember
import gkx.app.onboarding.KitSaveMethod
import gkx.app.onboarding.OnboardingResult
import gkx.app.onboarding.OnboardingState
import gkx.app.vault.ConflictChoice
import gkx.app.vault.SharingResult
import gkx.app.vault.TestDirs
import gkx.app.vault.runSync
import gkx.sync.PendingKind
import gkx.sync.RejectReason
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 衝突の両方保持(FR-024。ADR-008 改訂)を、2 台の端末(管理者 A とメンバー B。同じ共有の保管庫の編集者)と模擬サーバーで通す。
 * 端末は本物の組み立て([AppFactory] → [UnlockedVault])。衝突になるのは「同じ版からの別々の編集」だけ。
 */
class ConflictFlowTest {
    private val password = "correct horse battery staple"
    private fun login(pass: String, name: String = "銀行") = ItemForm.login(name, "haha", pass, "https://bank.example", "")

    private class Pair2(val server: LoopbackServer, val a: UnlockedVault, val b: UnlockedVault, val vault: String, val item: String, val runtimes: List<AppRuntime>) {
        fun close() = runtimes.forEach { it.close() }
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

    private fun UnlockedVault.sync(expect: SyncStatusKind = SyncStatusKind.IDLE) =
        assertEquals(expect, runSync { syncNow() }.let { currentSyncStatus.kind }, "同期: $memberId")
    private fun <T> AppResult<T>.ok(): T = assertIs<AppResult.Ok<T>>(this, toString()).value
    private fun UnlockedVault.pass(vaultId: String, itemId: String): String? = item(vaultId, itemId)?.let { itemForm(it)?.password }
    private fun UnlockedVault.passwords(vaultId: String): List<String> = listItems().filter { it.vaultId == vaultId }.mapNotNull { itemForm(it)?.password }.sorted()

    /** A と B が同じ共有の保管庫の編集者で、アイテム 1 件(パスワード `v1`)を両方が持っている状態。 */
    private fun pair(): Pair2 {
        val server = LoopbackServer()
        val (rtA, a) = onboard(server, server.issueInvite("admin"), "母")
        a.sync()
        val admin = assertNotNull(a.admin).members
        val invite = assertIs<AdminResult.Ok<MemberInvite>>(runSync { admin.inviteMember() }).value
        val (rtB, b) = onboard(server, invite.qr, "父")
        runSync { b.syncNow() }
        val pending = assertIs<AdminResult.Ok<List<PendingMember>>>(runSync { admin.pendingMembers() }).value.single()
        assertIs<AdminResult.Ok<AdminMember>>(runSync { admin.approve(pending.member.id, pending.fingerprintWords.joinToString(" ")) })
        b.sync()
        a.sync()
        val vault = assertIs<SharingResult.Ok<String>>(runSync { a.createSharedVault("家計") }).value
        val item = a.createItemIn(vault, login("v1")).ok()
        assertIs<SharingResult.Ok<Unit>>(runSync { a.addVaultMember(vault, b.memberId, canEdit = true) })
        a.sync()
        b.sync()
        assertEquals("v1", b.pass(vault, item))
        return Pair2(server, a, b, vault, item, listOf(rtA, rtB))
    }

    @Test
    fun editsFromTheSameVersionKeepBothAndTheChoiceReachesEveryDevice() {
        val p = pair()
        val (a, b) = p.a to p.b
        // 同じ版(v1)から、A と B が別々に編集する。A が先に届く
        a.updateItem(p.vault, p.item, login("by-a")).ok()
        b.updateItem(p.vault, p.item, login("by-b")).ok()
        a.sync()
        b.sync()
        // B の編集は A の版を上書きしない。写しとして残り、どちらの端末にも届く
        assertEquals("by-a", b.pass(p.vault, p.item))
        val conflict = b.conflicts().single()
        assertEquals(p.vault to p.item, conflict.vaultId to conflict.originalItemId)
        val copy = conflict.copies.single()
        assertEquals("by-b", b.itemForm(copy)?.password)
        assertEquals(p.item, copy.conflictOf)
        assertEquals("by-a", conflict.original?.let { b.itemForm(it)?.password })
        assertTrue(b.rejectedChanges().isEmpty())
        a.sync()
        assertEquals(listOf("by-a", "by-b"), a.passwords(p.vault))
        assertEquals(copy.itemId, a.conflicts().single().copies.single().itemId)

        // 写しを編集しても印は外れない
        b.updateItem(p.vault, copy.itemId, login("by-b2")).ok()
        assertEquals(p.item, b.conflicts().single().copies.single().conflictOf)
        b.sync()
        a.sync()

        // もう一方の端末(A)が「写しを残す」を選ぶ → 全端末で、元のアイテムが写しの内容になり、写しは消える
        a.resolveConflict(p.vault, copy.itemId, ConflictChoice.KEEP_COPY).ok()
        a.sync()
        b.sync()
        for (d in listOf(a, b)) {
            assertEquals(listOf("by-b2"), d.passwords(p.vault))
            assertEquals("by-b2", d.pass(p.vault, p.item))
            assertTrue(d.conflicts().isEmpty())
            assertNull(d.item(p.vault, p.item)?.conflictOf)
            // 選ばれなかった版(A の編集)は履歴に残る
            assertEquals(listOf("by-b2", "by-a", "v1"), d.itemHistory(p.vault, p.item).map { d.itemForm(it)?.password })
        }
        assertEquals(AppError.NotFound, assertIs<AppResult.Err>(a.resolveConflict(p.vault, copy.itemId, ConflictChoice.KEEP_COPY)).error)
        p.close()
    }

    @Test
    fun editsThatAreNotFromTheSameVersionAreNotConflictsEvenWhenClose() {
        val p = pair()
        // A の編集を受け取ってから B が編集する(時刻が近くても、土台が違えば衝突ではない)
        p.a.updateItem(p.vault, p.item, login("by-a")).ok()
        p.a.sync()
        p.b.sync()
        p.b.updateItem(p.vault, p.item, login("by-b")).ok()
        p.b.sync()
        p.a.sync()
        for (d in listOf(p.a, p.b)) {
            assertEquals(listOf("by-b"), d.passwords(p.vault))
            assertTrue(d.conflicts().isEmpty())
        }
        p.close()
    }

    @Test
    fun keepOriginalDeletesTheCopyAndKeepBothClearsTheMark() {
        val p = pair()
        val (a, b) = p.a to p.b
        fun collide(x: String, y: String): String {
            a.updateItem(p.vault, p.item, login(x)).ok()
            b.updateItem(p.vault, p.item, login(y)).ok()
            a.sync()
            b.sync()
            a.sync()
            return a.conflicts().single().copies.single().itemId
        }
        val first = collide("a1", "b1")
        b.resolveConflict(p.vault, first, ConflictChoice.KEEP_ORIGINAL).ok()
        b.sync()
        a.sync()
        for (d in listOf(a, b)) {
            assertEquals(listOf("a1"), d.passwords(p.vault))
            assertTrue(d.conflicts().isEmpty())
        }
        // 写しの履歴には、選ばれなかった編集が残る
        assertEquals(listOf(null, "b1"), a.itemHistory(p.vault, first).map { a.itemForm(it)?.password })

        val second = collide("a2", "b2")
        a.resolveConflict(p.vault, second, ConflictChoice.KEEP_BOTH).ok()
        a.sync()
        b.sync()
        for (d in listOf(a, b)) {
            assertEquals(listOf("a2", "b2"), d.passwords(p.vault))
            assertTrue(d.conflicts().isEmpty())
            assertNull(d.item(p.vault, second)?.conflictOf)
        }
        p.close()
    }

    @Test
    fun severalOfflineEditsBecomeOneCopyAndIdenticalEditsAreNotAConflict() {
        val p = pair()
        val (a, b) = p.a to p.b
        // B がオフラインで 2 回編集する → 写しは 1 つで、最後の内容
        a.updateItem(p.vault, p.item, login("by-a")).ok()
        b.updateItem(p.vault, p.item, login("b-1")).ok()
        b.updateItem(p.vault, p.item, login("b-2")).ok()
        a.sync()
        b.sync()
        val copy = b.conflicts().single().copies.single()
        assertEquals("b-2", b.itemForm(copy)?.password)
        assertEquals(listOf("b-2", "b-1"), b.itemHistory(p.vault, copy.itemId).map { b.itemForm(it)?.password })
        a.sync()
        // 2 台が同じ選択(写しを残す)を別々に行っても、写しは増えない
        a.resolveConflict(p.vault, copy.itemId, ConflictChoice.KEEP_COPY).ok()
        b.resolveConflict(p.vault, copy.itemId, ConflictChoice.KEEP_COPY).ok()
        a.sync()
        b.sync()
        a.sync()
        for (d in listOf(a, b)) {
            assertEquals(listOf("b-2"), d.passwords(p.vault))
            assertTrue(d.conflicts().isEmpty())
            assertTrue(d.rejectedChanges().isEmpty())
        }
        // 同じ内容への編集は衝突にしない
        a.updateItem(p.vault, p.item, login("same")).ok()
        b.updateItem(p.vault, p.item, login("same")).ok()
        a.sync()
        b.sync()
        a.sync()
        for (d in listOf(a, b)) {
            assertEquals(listOf("same"), d.passwords(p.vault))
            assertTrue(d.conflicts().isEmpty())
        }
        p.close()
    }

    @Test
    fun deleteThatMeetsAnEditIsHeldBackUntilTheUserChooses() {
        val p = pair()
        val (a, b) = p.a to p.b
        a.updateItem(p.vault, p.item, login("by-a")).ok()
        b.deleteItem(p.vault, p.item).ok()
        a.sync()
        b.sync(SyncStatusKind.INCOMPLETE)
        // 相手の編集を黙って消さない: アイテムは A の内容で残り、削除は「送れなかった変更」に回る
        assertEquals("by-a", b.pass(p.vault, p.item))
        val rejected = b.rejectedChanges().single()
        assertEquals(PendingKind.DELETE to RejectReason.EDITED_ON_SERVER, rejected.kind to rejected.reason)
        a.sync()
        assertEquals("by-a", a.pass(p.vault, p.item))
        // 利用者が再送を選ぶと、最新版の次の版として削除する(相手の版は履歴に残る)
        assertEquals(true, b.retryRejected(rejected.id).ok())
        b.sync()
        a.sync()
        for (d in listOf(a, b)) {
            assertNull(d.item(p.vault, p.item))
            assertEquals(listOf(null, "by-a", "v1"), d.itemHistory(p.vault, p.item).map { d.itemForm(it)?.password })
        }
        p.close()
    }

    @Test
    fun editThatMeetsADeleteDoesNotReviveTheItemUntilTheUserChooses() {
        val p = pair()
        val (a, b) = p.a to p.b
        a.deleteItem(p.vault, p.item).ok()
        b.updateItem(p.vault, p.item, login("by-b")).ok()
        a.sync()
        b.sync(SyncStatusKind.INCOMPLETE)
        assertNull(b.item(p.vault, p.item), "削除したアイテムを黙って復活させない")
        val rejected = b.rejectedChanges().single()
        assertEquals(PendingKind.PUT to RejectReason.DELETED_ON_SERVER, rejected.kind to rejected.reason)
        assertTrue(b.conflicts().isEmpty())
        // 破棄すれば削除のまま
        assertEquals(true, b.discardRejected(rejected.id).ok())
        b.sync()
        a.sync()
        assertNull(a.item(p.vault, p.item))
        p.close()
    }
}
