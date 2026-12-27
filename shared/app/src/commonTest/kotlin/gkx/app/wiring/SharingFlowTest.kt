package gkx.app.wiring

import gkx.app.admin.AdminError
import gkx.app.admin.AdminMember
import gkx.app.admin.AdminResult
import gkx.app.admin.MemberInvite
import gkx.app.admin.MemberState
import gkx.app.admin.PendingMember
import gkx.app.onboarding.KitSaveMethod
import gkx.app.onboarding.OnboardingResult
import gkx.app.onboarding.OnboardingState
import gkx.app.vault.SharingError
import gkx.app.vault.SharingResult
import gkx.app.vault.TestDirs
import gkx.app.vault.runSync
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 共有の保管庫(FR-020 / FR-021 / FR-022。ADR-020)を、3 台の端末(管理者 A・メンバー B・メンバー C)と模擬サーバーで通す。
 * 端末は本物の組み立て([AppFactory] → [UnlockedVault])で、鍵・包み・名簿の署名はすべて本物。
 */
class SharingFlowTest {
    private val password = "correct horse battery staple"
    private fun login(name: String, pass: String = "s3cret") = ItemForm.login(name, "haha", pass, "https://bank.example", "")

    private class Family(val server: LoopbackServer, val a: UnlockedVault, val b: UnlockedVault, val c: UnlockedVault, val runtimes: List<AppRuntime>) {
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

    private fun UnlockedVault.sync() = assertEquals(SyncStatusKind.IDLE, runSync { syncNow() }.let { currentSyncStatus.kind }, "同期: $memberId")
    private fun <T> SharingResult<T>.ok(): T = assertIs<SharingResult.Ok<T>>(this, toString()).value
    private fun <T> SharingResult<T>.err(): SharingError = assertIs<SharingResult.Err>(this, toString()).error
    private fun <T> AppResult<T>.ok(): T = assertIs<AppResult.Ok<T>>(this, toString()).value
    private fun UnlockedVault.shared() = vaults().filter { !it.isPersonal }
    private fun UnlockedVault.names() = listItems().mapNotNull { itemForm(it)?.name }.sorted()

    /** 管理者 A が導入し、B と C を招待して、指紋を確かめて承認する(承認のたびに名簿の版が進む)。 */
    private fun family(): Family {
        val server = LoopbackServer()
        val (rtA, a) = onboard(server, server.issueInvite("admin"), "母")
        a.sync() // 個人の保管庫を受け取り、最初の名簿(自分だけ)を登録する
        val admin = assertNotNull(a.admin).members
        val members = ArrayList<Pair<AppRuntime, UnlockedVault>>()
        for (name in listOf("父", "子")) {
            val invite = assertIs<AdminResult.Ok<MemberInvite>>(runSync { admin.inviteMember() }).value
            val m = onboard(server, invite.qr, name)
            runSync { m.second.syncNow() }
            assertEquals(SyncStatusKind.AWAITING_APPROVAL, m.second.currentSyncStatus.kind)
            val pending = assertIs<AdminResult.Ok<List<PendingMember>>>(runSync { admin.pendingMembers() }).value.single()
            assertEquals(m.second.memberId, pending.member.id)
            assertIs<AdminResult.Ok<AdminMember>>(runSync { admin.approve(pending.member.id, pending.fingerprintWords.joinToString(" ")) })
            m.second.sync()
            members += m
        }
        a.sync()
        return Family(server, a, members[0].second, members[1].second, listOf(rtA, members[0].first, members[1].first))
    }

    @Test
    fun addedMemberCanOpenOthersCannotAndViewerCannotWrite() {
        val f = family()
        val (a, b, c) = Triple(f.a, f.b, f.c)
        assertEquals(listOf(true, true, true), a.family().map { it.active }, "名簿に 3 人(承認のたびに管理者が署名した)")
        b.sync()
        assertEquals(3, b.family().size, "メンバーの端末も名簿を検証して保存する")

        // A が共有の保管庫を作り、アイテムを入れ、B を「見るだけ」で足す
        val shared = runSync { a.createSharedVault("家計") }.ok()
        val item = a.createItemIn(shared, login("銀行")).ok()
        assertEquals(listOf(b.memberId, c.memberId).sorted(), a.shareCandidates(shared).map { it.memberId }.sorted())
        runSync { a.addVaultMember(shared, b.memberId, canEdit = false) }.ok()
        assertEquals(SharingError.AlreadyMember, runSync { a.addVaultMember(shared, b.memberId, canEdit = true) }.err())
        a.sync()
        val own = a.vault(shared)!!
        assertEquals("家計", own.name)
        assertTrue(own.isOwner && own.canEdit)
        assertEquals(setOf(a.memberId, b.memberId), own.members.map { it.memberId }.toSet())
        assertEquals(listOf("母", "父").sorted(), own.members.mapNotNull { it.displayName }.sorted(), "表示名は名簿から")

        // 追加したメンバーは開ける(足される前に書かれたアイテムも届く)
        b.sync()
        val seen = b.shared().single()
        assertEquals(shared to "家計", seen.id to seen.name)
        assertFalse(seen.isOwner || seen.canEdit)
        assertEquals(a.memberId, seen.ownerMemberId)
        assertEquals("s3cret", b.itemForm(assertNotNull(b.item(shared, item)))?.password)

        // 見るだけのメンバーは変更できない(端末が止め、サーバーにも送らない)
        val writes = f.server.itemWriteCount
        assertEquals(AppError.ReadOnly, assertIs<AppResult.Err>(b.updateItem(shared, item, login("銀行", "changed"))).error)
        assertEquals(AppError.ReadOnly, assertIs<AppResult.Err>(b.createItemIn(shared, login("新規"))).error)
        assertEquals(AppError.ReadOnly, assertIs<AppResult.Err>(b.deleteItem(shared, item)).error)
        b.sync()
        assertEquals(writes, f.server.itemWriteCount)
        // 持ち主でなければメンバーを足せない・外せない
        assertEquals(SharingError.NotOwner, runSync { b.addVaultMember(shared, c.memberId, canEdit = false) }.err())
        assertEquals(SharingError.NotOwner, runSync { b.removeVaultMember(shared, a.memberId) }.err())
        assertEquals(SharingError.NotOwner, runSync { b.rotateVaultKey(shared) }.err())

        // 追加していないメンバーには保管庫もアイテムも届かない
        c.sync()
        assertTrue(c.shared().isEmpty())
        assertNull(c.item(shared, item))
        assertNull(c.vault(shared))
        assertEquals(SharingError.VaultNotFound, runSync { c.leaveVault(shared) }.err())

        // 権限を「編集できる」に変えると、B の変更が A に届く
        runSync { a.changeVaultMemberRole(shared, b.memberId, canEdit = true) }.ok()
        b.sync()
        assertTrue(b.vault(shared)!!.canEdit)
        b.updateItem(shared, item, login("銀行", "by-b")).ok()
        b.sync()
        a.sync()
        assertEquals("by-b", a.itemForm(a.item(shared, item)!!)?.password)
        assertEquals(b.memberId, a.item(shared, item)!!.authorMember)
        f.close()
    }

    @Test
    fun removingAMemberRotatesTheKeyResealsItemsAndTheRemovedDeviceForgetsTheVault() {
        val f = family()
        val (a, b, c) = Triple(f.a, f.b, f.c)
        val shared = runSync { a.createSharedVault("家計") }.ok()
        val item = a.createItemIn(shared, login("銀行")).ok()
        runSync { a.addVaultMember(shared, b.memberId, canEdit = true) }.ok()
        a.sync(); b.sync()
        b.updateItem(shared, item, login("銀行", "by-b")).ok()
        b.sync(); a.sync()
        assertEquals(listOf(2L, 1L), a.itemHistory(shared, item).map { it.version })

        // B を外す: 鍵を作り直し(世代 2)、続く同期でアイテムを封じ直す
        assertEquals(SharingError.OwnerCannotLeave, runSync { a.removeVaultMember(shared, a.memberId) }.err())
        runSync { a.removeVaultMember(shared, b.memberId) }.ok()
        assertEquals(2, a.vault(shared)!!.keyGeneration)
        assertEquals("家計", a.vault(shared)!!.name, "保管庫の名前は新しい鍵で封じ直してある")
        a.sync()
        val history = a.itemHistory(shared, item)
        assertEquals(listOf(3L, 2L, 1L), history.map { it.version })
        assertEquals(listOf(true, false, false), history.map { it.resealed }, "封じ直しは編集として数えない")
        val latest = a.item(shared, item)!!
        assertEquals(3, latest.version)
        assertEquals(b.memberId, latest.authorMember, "更新者は最後に内容を変えた人のまま")
        assertEquals("by-b", a.itemForm(latest)?.password)
        a.sync()
        assertEquals(3, a.item(shared, item)!!.version, "封じ直しは 1 度だけ")

        // 外された端末は、その保管庫の鍵と暗号文を消す。未送信の変更は「送れなかった変更」に残る
        b.updateItem(shared, item, login("銀行", "late")).ok()
        runSync { b.syncNow() }
        assertEquals(SyncStatusKind.INCOMPLETE, b.currentSyncStatus.kind)
        assertTrue(b.shared().isEmpty())
        assertNull(b.item(shared, item))
        assertEquals(1, b.currentSyncStatus.rejected)

        // 後から足したメンバーは、今の世代の鍵で開ける
        runSync { a.addVaultMember(shared, c.memberId, canEdit = false) }.ok()
        c.sync()
        assertEquals("by-b", c.itemForm(assertNotNull(c.item(shared, item)))?.password)
        assertEquals(2, c.vault(shared)!!.keyGeneration)

        // 自分から抜ける → 持ち主の端末が次の同期で鍵を作り直す(世代 3)
        runSync { c.leaveVault(shared) }.ok()
        assertTrue(c.shared().isEmpty())
        a.sync()
        val after = a.vault(shared)!!
        assertEquals(3, after.keyGeneration)
        assertFalse(after.rotationPending)
        assertEquals(listOf(a.memberId), after.members.map { it.memberId })
        assertEquals("by-b", a.itemForm(a.item(shared, item)!!)?.password)
        f.close()
    }

    @Test
    fun movingAnItemCreatesItInTheTargetVaultAndDeletesTheSource() {
        val f = family()
        val (a, b) = f.a to f.b
        val shared = runSync { a.createSharedVault("家計") }.ok()
        runSync { a.addVaultMember(shared, b.memberId, canEdit = false) }.ok()
        val personal = assertNotNull(a.personalVaultIdOrNull())
        val item = a.createItem(login("電気")).ok()
        a.updateItem(personal, item, login("電気", "v2")).ok()
        a.sync()

        val moved = a.moveItem(personal, item, shared).ok()
        assertNull(a.item(personal, item))
        assertEquals("v2", a.itemForm(a.item(shared, moved)!!)?.password)
        assertEquals(listOf(1L), a.itemHistory(shared, moved).map { it.version }, "履歴は移動先へ持ち込まない")
        a.sync(); b.sync()
        assertEquals(listOf("電気"), b.names())
        // 見るだけのメンバーは、共有から持ち出せない
        assertEquals(AppError.ReadOnly, assertIs<AppResult.Err>(b.moveItem(shared, moved, assertNotNull(b.personalVaultIdOrNull()))).error)
        f.close()
    }

    @Test
    fun removedFamilyMemberLosesAccessAndOwnersRotate() {
        val f = family()
        val (a, b, c) = Triple(f.a, f.b, f.c)
        val shared = runSync { a.createSharedVault("家計") }.ok()
        val item = a.createItemIn(shared, login("銀行")).ok()
        runSync { a.addVaultMember(shared, b.memberId, canEdit = true) }.ok()
        runSync { a.addVaultMember(shared, c.memberId, canEdit = false) }.ok()
        a.sync(); b.sync(); c.sync()

        val admin = assertNotNull(a.admin).members
        assertEquals(AdminError.CannotDisableAdmin, assertIs<AdminResult.Err>(runSync { admin.removeFromFamily(a.memberId) }).error)
        assertIs<AdminResult.Ok<AdminMember>>(runSync { admin.removeFromFamily(b.memberId) })
        runSync { b.syncNow() }
        assertEquals(SyncStatusKind.MEMBER_DISABLED, b.currentSyncStatus.kind)

        // 名簿には無効で残り、持ち主の端末が鍵を作り直す。残ったメンバーは開ける
        a.sync()
        assertEquals(listOf(false), a.family().filter { it.memberId == b.memberId }.map { it.active })
        assertEquals(2, a.vault(shared)!!.keyGeneration)
        assertEquals(setOf(a.memberId, c.memberId), a.vault(shared)!!.members.map { it.memberId }.toSet())
        assertEquals(SharingError.MemberNotActive(b.memberId), runSync { a.addVaultMember(shared, b.memberId, canEdit = false) }.err())
        a.sync(); c.sync()
        assertEquals("s3cret", c.itemForm(assertNotNull(c.item(shared, item)))?.password)
        assertEquals(2, c.vault(shared)!!.keyGeneration)
        f.close()
    }

    @Test
    fun ownerRemovedFromFamilyLeavesTheVaultOwnerlessUntilTheAdminAppointsOne() {
        val f = family()
        val (a, b, c) = Triple(f.a, f.b, f.c)
        // B が持ち主の保管庫に C が入っている(管理者 A は入っていない)
        val shared = runSync { b.createSharedVault("兄弟") }.ok()
        val item = b.createItemIn(shared, login("ゲーム")).ok()
        runSync { b.addVaultMember(shared, c.memberId, canEdit = false) }.ok()
        b.sync(); c.sync()
        assertEquals("s3cret", c.itemForm(assertNotNull(c.item(shared, item)))?.password)
        assertFalse(c.vault(shared)!!.ownerChanged)

        val admin = assertNotNull(a.admin).members
        assertTrue(assertIs<AdminResult.Ok<List<gkx.app.admin.OwnerlessVault>>>(runSync { admin.ownerlessVaults() }).value.isEmpty())
        assertIs<AdminResult.Ok<AdminMember>>(runSync { admin.removeFromFamily(b.memberId) })
        val ownerless = assertIs<AdminResult.Ok<List<gkx.app.admin.OwnerlessVault>>>(runSync { admin.ownerlessVaults() }).value.single()
        assertEquals(shared to listOf(c.memberId), ownerless.vaultId to ownerless.memberIds)

        // 持ち主が居ないあいだも、残ったメンバーは読める(送り主が無効になっても、受け入れ済みの包みは使い続ける)
        c.sync()
        val orphaned = c.vault(shared)!!
        assertNull(orphaned.ownerMemberId)
        assertTrue(orphaned.rotationPending)
        assertEquals("s3cret", c.itemForm(assertNotNull(c.item(shared, item)))?.password)

        // 管理者が C を持ち主に指名する → C の端末は「持ち主が変わった」を知らせ、鍵を作り直す
        assertIs<AdminResult.Ok<Unit>>(runSync { admin.appointVaultOwner(shared, c.memberId) })
        c.sync()
        val owned = c.vault(shared)!!
        assertTrue(owned.isOwner && owned.canEdit)
        assertTrue(owned.ownerChanged, "持ち主が変わったことを利用者に知らせる")
        assertEquals(b.memberId, owned.previousOwnerId)
        assertEquals(2, owned.keyGeneration)
        assertFalse(owned.rotationPending)
        assertEquals("s3cret", c.itemForm(assertNotNull(c.item(shared, item)))?.password)
        c.acknowledgeVaultOwnerChange(shared)
        assertFalse(c.vault(shared)!!.ownerChanged)
        c.sync()
        assertEquals(2, c.item(shared, item)!!.version, "新しい世代で封じ直してある")
        assertFalse(c.vault(shared)!!.ownerChanged, "知らせた後は、同期しても印は戻らない")
        f.close()
    }

    /**
     * FR-022 の 3 つ目: メンバーが外れた後・鍵を作り直した後に、そのとき保管庫にあったログインを「変更を促す一覧」に出す。
     * パスワードを変えたものは外れ、切り替えの後に作ったものは出ない。封じ直しの進み具合には依らない。
     */
    @Test
    fun sharedVaultListsTheLoginsThatExistedWhenTheKeyWasSwitchedUntilTheirPasswordsChange() {
        val f = family()
        val (a, b, c) = Triple(f.a, f.b, f.c)
        val shared = runSync { a.createSharedVault("家計") }.ok()
        val bank = a.createItemIn(shared, login("銀行")).ok()
        val power = a.createItemIn(shared, login("電気")).ok()
        a.createItemIn(shared, ItemForm.secureNote("メモ", "ログインでないものは出さない")).ok()
        runSync { a.addVaultMember(shared, b.memberId, canEdit = true) }.ok()
        runSync { a.addVaultMember(shared, c.memberId, canEdit = false) }.ok()
        a.sync(); b.sync(); c.sync()
        assertEquals("家計", c.vault(shared)!!.name)
        fun UnlockedVault.review() = sharedVaultPasswordReview(shared)?.items?.map { it.name }

        // 切り替えが 1 度も無いあいだは対象でない。個人の保管庫も対象でない
        assertNull(a.review())
        assertNull(a.sharedVaultPasswordReview(assertNotNull(a.personalVaultIdOrNull())))
        assertTrue(a.sharedVaultPasswordReviews().isEmpty())

        // B を外す(鍵が作り直される)→ そのときあったログインが出る。封じ直しの前でも後でも同じ
        runSync { a.removeVaultMember(shared, b.memberId) }.ok()
        assertEquals(listOf("銀行", "電気"), a.review(), "封じ直しの前")
        a.sync()
        assertEquals(2, a.vault(shared)!!.keyGeneration)
        val first = assertNotNull(a.sharedVaultPasswordReview(shared))
        assertEquals(listOf("銀行", "電気"), first.items.map { it.name }, "封じ直しの後")
        assertEquals(Triple("家計", false, true), Triple(first.vaultName, first.rotationPending, first.canEdit))
        val row = first.items.first()
        assertEquals(listOf(shared, bank, "haha", "https://bank.example"), listOf(row.vaultId, row.itemId, row.username, row.site))
        assertFalse(row.isPasskey)
        assertEquals(listOf(shared), a.sharedVaultPasswordReviews().map { it.vaultId })

        // 切り替えの後に作ったものは出ない。名前だけの編集では消えず、パスワードを変えると消える
        a.createItemIn(shared, login("新規")).ok()
        assertIs<AppResult.Ok<Unit>>(a.updateItem(shared, bank, login("銀行(本店)")))
        assertEquals(listOf("銀行(本店)", "電気"), a.review())
        assertIs<AppResult.Ok<Unit>>(a.updateItem(shared, bank, login("銀行(本店)", "n3w-pass")))
        assertEquals(listOf("電気"), a.review())
        a.sync()
        assertEquals(listOf("電気"), a.review())

        // 見るだけの人の端末にも出る(書けないことは canEdit で分かる)
        c.sync()
        val seen = assertNotNull(c.sharedVaultPasswordReview(shared))
        assertEquals(listOf("電気") to false, seen.items.map { it.name } to seen.canEdit)

        // 自分から抜けた後、持ち主が作り直すまでは「作り直し待ち」: いまあるログインをすべて出す
        runSync { a.addVaultMember(shared, b.memberId, canEdit = true) }.ok()
        b.sync()
        runSync { c.leaveVault(shared) }.ok()
        b.sync()
        val pending = assertNotNull(b.sharedVaultPasswordReview(shared))
        assertTrue(pending.rotationPending)
        assertEquals(listOf("新規", "銀行(本店)", "電気"), pending.items.map { it.name })
        // 持ち主が作り直すと、3 件ともその切り替えの時点にあったものとして残る(前に変えたパスワードも、抜けた人は見ていた)
        a.sync()
        assertEquals(3, a.vault(shared)!!.keyGeneration)
        assertEquals(listOf("新規", "銀行(本店)", "電気"), a.review())
        b.sync()
        assertEquals(false to listOf("新規", "銀行(本店)", "電気"), b.sharedVaultPasswordReview(shared)!!.let { it.rotationPending to it.items.map { i -> i.name } })
        // すべて変えると空になり、入口の一覧からも消える
        for (name in listOf("新規", "銀行(本店)", "電気")) {
            val id = a.listItems().single { a.itemForm(it)?.name == name && it.vaultId == shared }.itemId
            assertIs<AppResult.Ok<Unit>>(a.updateItem(shared, id, login(name, "changed-$name")))
        }
        assertEquals(emptyList(), a.review())
        assertTrue(a.sharedVaultPasswordReviews().isEmpty())
        assertEquals(power, a.item(shared, power)!!.itemId)

        a.lock()
        assertNull(a.sharedVaultPasswordReview(shared), "ロック中は出さない")
        f.close()
    }

    /** FR-021 の 1 つ目: 持ち主が作成のときに選んだ色とアイコンが、メンバーの端末でも同じに見え、鍵の作り直しの後も残る。 */
    @Test
    fun colorAndIconChosenAtCreationAreSeenByMembersAndSurviveRekeying() {
        val f = family()
        val (a, b, c) = Triple(f.a, f.b, f.c)
        assertTrue("green" in a.vaultColorChoices() && "money" in a.vaultIconChoices())
        // 一覧に無い値では作れない(サーバーへ送る前に断る)
        assertEquals(SharingError.InvalidInput("color"), runSync { a.createSharedVault("家計", "ultraviolet", "money") }.err())
        assertEquals(SharingError.InvalidInput("icon"), runSync { a.createSharedVault("家計", "green", "rocket") }.err())
        assertTrue(a.shared().isEmpty())

        val styled = runSync { a.createSharedVault("家計", "green", "money") }.ok()
        val half = runSync { a.createSharedVault("旅行", null, "travel") }.ok()
        val plain = runSync { a.createSharedVault("そのほか") }.ok()
        for (v in listOf(styled, half, plain)) {
            runSync { a.addVaultMember(v, b.memberId, canEdit = true) }.ok()
            runSync { a.addVaultMember(v, c.memberId, canEdit = false) }.ok()
        }
        a.sync(); b.sync(); c.sync()
        fun UnlockedVault.look(id: String) = vault(id)!!.let { Triple(it.name, it.color, it.icon) }
        for (m in listOf(a, b, c)) {
            assertEquals(Triple("家計", "green", "money"), m.look(styled), m.memberId)
            assertEquals(Triple("旅行", null, "travel"), m.look(half))
            assertEquals(Triple("そのほか", null, null), m.look(plain))
        }
        val personal = a.vault(assertNotNull(a.personalVaultIdOrNull()))!!
        assertEquals(null to null, personal.color to personal.icon)

        // B を外して鍵を作り直しても、色とアイコンは残る
        runSync { a.removeVaultMember(styled, b.memberId) }.ok()
        a.sync(); c.sync()
        assertEquals(2, c.vault(styled)!!.keyGeneration)
        assertEquals(Triple("家計", "green", "money"), a.look(styled))
        assertEquals(Triple("家計", "green", "money"), c.look(styled))
        f.close()
    }

    /** 管理者の画面の入口(FR-022 / FR-023): 削除できる相手かの判定・確認に出す数・削除・持ち主の居ない保管庫・指名。 */
    @Test
    fun adminRemovesAFamilyMemberAndAppointsOwnersThroughTheScreenEntryPoints() {
        val f = family()
        val (a, b, c) = Triple(f.a, f.b, f.c)
        // A が持ち主の「家計」(B・C が入る)と、B が持ち主の「兄弟」(C が入る。管理者 A は入っていない)
        val kakei = runSync { a.createSharedVault("家計") }.ok()
        val item = a.createItemIn(kakei, login("銀行")).ok()
        runSync { a.addVaultMember(kakei, b.memberId, canEdit = true) }.ok()
        runSync { a.addVaultMember(kakei, c.memberId, canEdit = false) }.ok()
        val kyodai = runSync { b.createSharedVault("兄弟") }.ok()
        runSync { b.addVaultMember(kyodai, c.memberId, canEdit = false) }.ok()
        a.sync(); b.sync(); c.sync()
        // C は、持ち主が居るうちに「兄弟」を 1 度開いている(送り主が無効になった後に初めて届いた包みは受け入れないので、
        // 1 度も開いていない人は、指名されても鍵を作り直せない)
        assertEquals("兄弟", c.vault(kyodai)!!.name)

        // 管理者でない人には入口が無い
        assertEquals(AdminError.NotAdmin, assertIs<AdminResult.Err>(runSync { b.familyRemovalPreviews() }).error)
        assertEquals(AdminError.NotAdmin, assertIs<AdminResult.Err>(runSync { b.removeFromFamily(c.memberId) }).error)
        assertEquals(AdminError.NotAdmin, assertIs<AdminResult.Err>(runSync { b.ownerlessVaults() }).error)
        assertEquals(AdminError.NotAdmin, assertIs<AdminResult.Err>(runSync { b.appointVaultOwner(kyodai, c.memberId) }).error)

        val previews = assertIs<AdminResult.Ok<List<FamilyRemovalPreview>>>(runSync { a.familyRemovalPreviews() }).value.associateBy { it.memberId }
        assertEquals(setOf(a.memberId, b.memberId, c.memberId), previews.keys)
        val self = previews.getValue(a.memberId)
        assertEquals(false to FamilyRemovalBlock.ADMIN, self.canRemove to self.blocked)
        val pb = previews.getValue(b.memberId)
        assertEquals("父", pb.displayName)
        assertTrue(pb.canRemove)
        assertNull(pb.blocked)
        assertEquals(1, pb.activeDeviceCount)
        assertEquals(1 to 0, pb.knownSharedVaultCount to pb.knownOwnedVaultCount, "管理者が入っていない「兄弟」は数えられない")
        assertEquals(AdminError.NotFound, assertIs<AdminResult.Err>(runSync { a.familyRemovalPreview("00000000-0000-4000-8000-000000000000") }).error)
        assertTrue(assertIs<AdminResult.Ok<List<OwnerlessVaultView>>>(runSync { a.ownerlessVaults() }).value.isEmpty())

        // 管理者は削除できない。B を削除すると、続けて同期して自分の保管庫の鍵を作り直し、持ち主の居ない保管庫を返す
        assertEquals(AdminError.CannotDisableAdmin, assertIs<AdminResult.Err>(runSync { a.removeFromFamily(a.memberId) }).error)
        val done = assertIs<AdminResult.Ok<FamilyRemovalDone>>(runSync { a.removeFromFamily(b.memberId) }).value
        assertEquals(b.memberId to MemberState.DISABLED, done.member.id to done.member.state)
        assertFalse(done.ownerlessUnknown)
        val orphan = done.ownerlessVaults.single()
        assertEquals(kyodai, orphan.vaultId)
        assertNull(orphan.name, "管理者が入っていない保管庫の名前は開けない")
        val candidate = orphan.candidates.single()
        assertEquals(Triple(c.memberId, "子", false), Triple(candidate.memberId, candidate.displayName, candidate.isSelf))
        assertEquals(SyncStatusKind.IDLE, a.currentSyncStatus.kind)
        assertEquals(2, a.vault(kakei)!!.keyGeneration, "削除の入口が、自分の保管庫の鍵の作り直しまで通す")
        assertEquals(setOf(a.memberId, c.memberId), a.vault(kakei)!!.members.map { it.memberId }.toSet())
        assertEquals(listOf(false), a.family().filter { it.memberId == b.memberId }.map { it.active })
        runSync { b.syncNow() }
        assertEquals(SyncStatusKind.MEMBER_DISABLED, b.currentSyncStatus.kind)

        // 削除した後は、もう削除できない相手として出る(端末も使えない)
        val after = assertIs<AdminResult.Ok<FamilyRemovalPreview>>(runSync { a.familyRemovalPreview(b.memberId) }).value
        assertEquals(false to FamilyRemovalBlock.ALREADY_REMOVED, after.canRemove to after.blocked)
        assertEquals(0, after.knownSharedVaultCount)

        // 指名: 候補でない人は断られ、C を指名すると C の端末が鍵を作り直す
        assertIs<AdminResult.Err>(runSync { a.appointVaultOwner(kyodai, a.memberId) })
        assertIs<AdminResult.Ok<Unit>>(runSync { a.appointVaultOwner(kyodai, c.memberId) })
        assertTrue(assertIs<AdminResult.Ok<List<OwnerlessVaultView>>>(runSync { a.ownerlessVaults() }).value.isEmpty())
        c.sync()
        assertTrue(c.vault(kyodai)!!.isOwner)
        assertEquals(2, c.vault(kyodai)!!.keyGeneration)
        assertEquals("s3cret", c.itemForm(assertNotNull(c.item(kakei, item)))?.password)
        f.close()
    }

    /**
     * サーバーは古い世代の版を 30 日で消す。後から入った端末は封じ直しの版しか持たないので、サーバーが封じ直しの版に付ける
     * 元の更新者と日時で「最後に内容を変えた人」を出す。申告が読めなければ、今までどおりその版の更新者のまま。
     */
    @Test
    fun deviceThatJoinsAfterOldVersionsArePurgedShowsTheOriginalAuthorOfAResealedVersion() {
        val f = family()
        val (a, b, c) = Triple(f.a, f.b, f.c)
        val shared = runSync { a.createSharedVault("家計") }.ok()
        val item = a.createItemIn(shared, login("銀行")).ok()
        runSync { a.addVaultMember(shared, b.memberId, canEdit = true) }.ok()
        a.sync(); b.sync()
        b.updateItem(shared, item, login("銀行", "by-b")).ok()
        b.sync(); a.sync()
        runSync { a.removeVaultMember(shared, b.memberId) }.ok()
        a.sync() // 封じ直し(版 3。世代 2)
        assertEquals(2, f.server.purgeExpiredVersions(), "古い世代の版 1・2 がサーバーから消える")
        // 手元に前の版がある端末は、今までどおり手元の版から求める(消えた版は同期で流れてこない)
        a.sync()
        assertEquals(listOf(3L, 2L, 1L), a.itemHistory(shared, item).map { it.version })
        assertEquals(b.memberId, a.item(shared, item)!!.authorMember)

        // 元の更新者の申告が読めない(形が違う)とき: 止まらず、その版の更新者(封じ直した人)のまま
        f.server.rewriteBody = { _, body -> body.replace(Regex("\"original_author_member\":\"[^\"]*\""), "\"original_author_member\":\"not-a-uuid\"") }
        runSync { a.addVaultMember(shared, c.memberId, canEdit = false) }.ok()
        c.sync()
        val plain = assertNotNull(c.item(shared, item))
        assertEquals(3L to a.memberId, plain.version to plain.authorMember)
        assertEquals(listOf(false), c.itemHistory(shared, item).map { it.resealed })
        assertEquals("by-b", c.itemForm(plain)?.password)
        f.server.rewriteBody = null

        // C を外して入れ直す(世代 3。封じ直しの封じ直し = 版 4)。元の更新者は、最後に内容を変えた B のまま写されている
        runSync { a.removeVaultMember(shared, c.memberId) }.ok()
        a.sync()
        c.sync()
        assertNull(c.item(shared, item))
        assertEquals(1, f.server.purgeExpiredVersions())
        runSync { a.addVaultMember(shared, c.memberId, canEdit = false) }.ok()
        c.sync()
        val latest = assertNotNull(c.item(shared, item))
        assertEquals(4L, latest.version)
        assertEquals(b.memberId, latest.authorMember, "前の版が端末に無くても、最後に内容を変えた人が出る")
        assertEquals("by-b", c.itemForm(latest)?.password)
        val history = c.itemHistory(shared, item)
        assertEquals(listOf(4L to true), history.map { it.version to it.resealed }, "封じ直しは編集として数えない")
        assertEquals(a.memberId, history.single().authorMember, "履歴の行は、封じ直した人と日時のまま")
        f.close()
    }
}
