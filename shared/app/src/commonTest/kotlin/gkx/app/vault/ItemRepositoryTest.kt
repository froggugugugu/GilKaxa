package gkx.app.vault

import gkx.domain.LoginItem
import gkx.domain.SecureNoteItem
import gkx.domain.VaultRole
import gkx.storage.MemberRole
import gkx.sync.PendingKind
import gkx.sync.RebaseResult
import gkx.sync.SyncStatus
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ItemRepositoryTest {
    private val login = LoginItem("銀行", "taro", "pw-1", url = "https://bank.example", notes = "メモ")
    private val note = SecureNoteItem("暗証", "1234")

    private fun setup(role: MemberRole = MemberRole.Editor, server: MockServer = MockServer()): Pair<Device, MockServer> {
        val vk = gkx.domain.KeyHierarchy().newVaultKey()
        return Device(M_A, server, vk, role) to server
    }

    @Test
    fun createsLoginAndNoteInPersonalVaultByDefaultWithAuthorAndTime() {
        val (d, _) = setup()
        val id1 = d.repo.create(login)
        val id2 = d.repo.create(note)
        for (id in listOf(id1, id2)) {
            val v = assertNotNull(d.repo.get(d.personalVault, id), "既定は個人保管庫")
            assertEquals(M_A, v.authorMember, "更新者が付く")
            assertEquals(1_800_000_000L, v.updatedAt, "更新日時(UNIX 秒)が付く")
            assertEquals(1, v.version)
            assertTrue(v.isPending)
        }
        assertEquals(login, d.repo.get(d.personalVault, id1)!!.content)
        assertEquals(note, d.repo.get(d.personalVault, id2)!!.content)
        assertEquals(d.personalVault, d.repo.personalVaultId())
        assertEquals(2, d.repo.list(d.personalVault).size)
        assertEquals(0, d.repo.get(d.personalVault, "nope")?.let { 1 } ?: 0)
    }

    @Test
    fun updateAndDeleteRecordAuthorAndTimeAndHistoryGrowsByOnePerChange() {
        val (d, _) = setup()
        val id = d.repo.create(login)
        d.clock.advanceBy(60_000)
        d.repo.update(d.personalVault, id, LoginItem("銀行", "taro", "pw-2"))
        d.clock.advanceBy(60_000)
        d.repo.update(d.personalVault, id, LoginItem("銀行", "taro", "pw-3"))
        var h = d.repo.history(d.personalVault, id)
        assertEquals(3, h.size, "作成 + 更新 2 回 = 3 件")
        assertEquals(listOf(3L, 2L, 1L), h.map { it.version }, "新しい版が先頭")
        assertEquals(listOf("pw-3", "pw-2", "pw-1"), h.map { (it.content as LoginItem).password })
        assertEquals(listOf(1_800_000_120L, 1_800_000_060L, 1_800_000_000L), h.map { it.updatedAt })

        d.repo.delete(d.personalVault, id)
        h = d.repo.history(d.personalVault, id)
        assertEquals(4, h.size, "削除も 1 件増える")
        assertTrue(h.first().deleted)
        assertNull(h.first().content)
        assertNull(d.repo.get(d.personalVault, id), "削除後は閲覧できない")
        assertTrue(d.repo.list(d.personalVault).isEmpty())
        assertFailsWith<ItemNotFoundException> { d.repo.update(d.personalVault, id, login) }
        assertFailsWith<ItemNotFoundException> { d.repo.delete(d.personalVault, id) }
        assertEquals(4, d.db.outbox.size(), "変更ごとに送信キューへ")
    }

    @Test
    fun invalidContentIsRejectedWithoutWriting() {
        val (d, _) = setup()
        assertFailsWith<IllegalArgumentException> { d.repo.create(SecureNoteItem("", "x")) }
        assertEquals(0, d.db.outbox.size())
        assertTrue(d.repo.list().isEmpty())
    }

    @Test
    fun viewerCannotWriteLocally() {
        val (d, _) = setup(role = MemberRole.Viewer)
        assertFailsWith<VaultPermissionException> { d.repo.create(login, SHARED) }
        // 個人保管庫は所有者なので書ける
        d.repo.create(login)
    }

    @Test
    fun secretsStayEncryptedInStorage() {
        val (d, _) = setup()
        val id = d.repo.create(LoginItem("名前", "user", "SuperSecretPassword"))
        val raw = d.db.itemHistory(d.personalVault, id).single().blob
        val needle = "SuperSecretPassword".encodeToByteArray()
        assertTrue((0..raw.size - needle.size).none { i -> needle.indices.all { raw[i + it] == needle[it] } })
        assertContentEquals(raw, d.db.outbox.all().single().payload)
    }

    @Test
    fun lockWipesDecryptedKeysAndBlocksAccess() {
        val (d, _) = setup()
        val id = d.repo.create(login)
        assertNotNull(d.repo.get(d.personalVault, id))
        val vk = d.session.vaultKey(d.personalVault, d.db.listKeyWraps(d.personalVault, M_A))!!
        val secret = d.personalKeys.secretKey
        assertTrue(vk.bytes.any { it.toInt() != 0 } && secret.any { it.toInt() != 0 })
        var notified = 0
        d.session.onLocked = { notified++ }

        d.session.lock()
        assertTrue(d.session.isLocked)
        assertTrue(vk.bytes.all { it.toInt() == 0 }, "保管庫の鍵がゼロ化される")
        assertTrue(secret.all { it.toInt() == 0 }, "個人秘密鍵がゼロ化される")
        assertEquals(1, notified)
        assertFailsWith<SessionLockedException> { d.repo.get(d.personalVault, id) }
        assertFailsWith<SessionLockedException> { d.repo.history(d.personalVault, id) }
        assertFailsWith<SessionLockedException> { d.repo.list() }
        assertFailsWith<SessionLockedException> { d.repo.create(login) }
        d.session.lock() // 冪等
        assertEquals(1, notified)
    }

    @Test
    fun autoLockByInjectedClock() {
        val (d, _) = setup()
        val id = d.repo.create(login)
        d.clock.advanceBy(d.session.autoLockAfterMillis - 1)
        assertNotNull(d.repo.get(d.personalVault, id), "期限内の操作で延長される")
        d.clock.advanceBy(d.session.autoLockAfterMillis - 1)
        assertFalse(d.session.checkAutoLock())
        assertNotNull(d.repo.get(d.personalVault, id))
        d.clock.advanceBy(d.session.autoLockAfterMillis)
        assertFailsWith<SessionLockedException> { d.repo.get(d.personalVault, id) }
        assertTrue(d.session.isLocked)
    }

    /** 同期のたびの一覧の読み直し(list / restoreMarkedItems)や鍵を開くだけの処理では期限を延ばさない(自動同期で解錠が続かない)。 */
    @Test
    fun backgroundReadsDoNotExtendAutoLock() {
        val (d, _) = setup()
        val id = d.repo.create(login)
        val half = d.session.autoLockAfterMillis / 2
        d.clock.advanceBy(half)
        assertEquals(1, d.repo.list().size)
        d.repo.restoreMarkedItems()
        d.session.vaultKeyFrom(d.db, d.personalVault)
        d.clock.advanceBy(d.session.autoLockAfterMillis - half)
        assertTrue(d.session.isLocked, "利用者の操作が無ければ、読み直しがあっても期限で錠がかかる")
        assertFailsWith<SessionLockedException> { d.repo.list() }
        assertFailsWith<SessionLockedException> { d.repo.restoreMarkedItems() }
        assertFailsWith<SessionLockedException> { d.repo.get(d.personalVault, id) }
    }

    @Test
    fun otherMembersVaultKeyCannotBeOpened() {
        val server = MockServer()
        val vkA = gkx.domain.KeyHierarchy().newVaultKey()
        val a = Device(M_A, server, vkA)
        val b = Device(M_B, server, gkx.domain.KeyHierarchy().newVaultKey()) // 別の VK
        val id = a.repo.create(login, SHARED)
        // B のローカルに A の暗号文を入れても、B の VK では開けない
        for (r in a.db.itemHistory(SHARED, id)) b.db.putItemVersion(gkx.storage.ItemVersionRecord(r.vaultId, r.itemId, r.version, 4, r.blob, r.deleted, r.authorMember, r.createdAt))
        val v = b.repo.get(SHARED, id)!!
        assertNull(v.content)
        assertEquals(ItemReadFailure.AUTHENTICATION_FAILED, v.failure)
        // 封筒が無い保管庫は NO_VAULT_KEY
        val orphan = b.db.itemHistory(SHARED, id).single()
        b.db.putVault(gkx.storage.VaultRecord("00000000-0000-4000-8000-0000000000ff", gkx.storage.VaultKind.Shared, ByteArray(0), 1))
        b.db.putItemVersion(gkx.storage.ItemVersionRecord("00000000-0000-4000-8000-0000000000ff", id, 1, 5, orphan.blob, false, M_A, 1))
        assertEquals(ItemReadFailure.NO_VAULT_KEY, b.repo.get("00000000-0000-4000-8000-0000000000ff", id)!!.failure)
    }

    @Test
    fun viewingWorksWhileServerIsDown() {
        val (d, server) = setup()
        val id = d.repo.create(login, SHARED)
        assertIs<SyncStatus.Idle>(d.sync().status)
        server.online = false
        d.repo.update(SHARED, id, LoginItem("銀行", "taro", "offline-edit"))
        val r = d.sync()
        assertIs<SyncStatus.Offline>(r.status, "サーバー停止中は同期できない")
        assertEquals("offline-edit", (d.repo.get(SHARED, id)!!.content as LoginItem).password, "ローカル DB から閲覧・編集できる")
        assertEquals(2, d.repo.history(SHARED, id).size)
        assertEquals(1, d.db.outbox.size(), "編集はキューに残る")
        server.online = true
        assertEquals(1, d.sync().pushed, "復帰後に送信される")
        assertEquals(0, d.db.outbox.size())
        assertFalse(d.repo.get(SHARED, id)!!.isPending)
    }

    @Test
    fun twoDevicesConvergeByLwwAndOverwrittenVersionIsDecryptableFromHistory() {
        val server = MockServer()
        val vk = gkx.domain.KeyHierarchy().newVaultKey()
        val a = Device(M_A, server, vk)
        val b = Device(M_B, server, vk)
        val id = a.repo.create(LoginItem("共有", "u", "base"), SHARED)
        a.sync(); b.sync()
        assertEquals("base", (b.repo.get(SHARED, id)!!.content as LoginItem).password)

        // 同時編集: A が先に送り、B は A の更新を取り込んだ後に古い土台の編集を送る → 409 → 復号 → 再暗号化 → 再投稿
        a.repo.update(SHARED, id, LoginItem("共有", "u", "from-A"))
        b.repo.update(SHARED, id, LoginItem("共有", "u", "from-B"))
        a.sync()
        val rb = b.sync()
        assertEquals(1, rb.conflictsResolved)
        assertIs<SyncStatus.Idle>(rb.status)
        a.sync()

        for (d in listOf(a, b)) {
            val h = d.repo.history(SHARED, id)
            assertEquals(listOf("from-B", "from-A", "base"), h.map { (it.content as LoginItem).password }, "上書きされた版も履歴から復号できる")
            assertEquals(listOf(3L, 2L, 1L), h.map { it.version })
            assertEquals(listOf(M_B, M_A, M_A), h.map { it.authorMember })
            assertTrue(h.none { it.isPending })
            assertEquals("from-B", (d.repo.get(SHARED, id)!!.content as LoginItem).password, "LWW で同じ内容に収束")
            assertEquals(0, d.db.outbox.size() - d.repo.rejectedChanges().size)
        }
        assertEquals(listOf(3L, 2L, 1L), server.ledger.history(id).map { it.version })
    }

    @Test
    fun queuedMultipleEditsAreAllRebasedOnConflict() {
        val server = MockServer()
        val vk = gkx.domain.KeyHierarchy().newVaultKey()
        val a = Device(M_A, server, vk)
        val b = Device(M_B, server, vk)
        val id = a.repo.create(LoginItem("共有", "u", "base"), SHARED)
        a.sync(); b.sync()
        a.repo.update(SHARED, id, LoginItem("共有", "u", "from-A"))
        b.repo.update(SHARED, id, LoginItem("共有", "u", "B1"))
        b.repo.update(SHARED, id, LoginItem("共有", "u", "B2"))
        a.sync()
        assertEquals(2, b.sync().pushed)
        a.sync()
        for (d in listOf(a, b)) {
            assertEquals(listOf("B2", "B1", "from-A", "base"), d.repo.history(SHARED, id).map { (it.content as LoginItem).password })
        }
    }

    @Test
    fun conflictAbsorbingLatestFarAheadStillKeepsIntermediateVersionsOnNextPull() {
        val server = MockServer()
        val vk = gkx.domain.KeyHierarchy().newVaultKey()
        val a = Device(M_A, server, vk)
        val b = Device(M_B, server, vk)
        val id = a.repo.create(LoginItem("共有", "u", "base"), SHARED)
        a.sync(); b.sync()
        b.repo.update(SHARED, id, LoginItem("共有", "u", "from-B"))
        // B が pull を終えて送信に入る直前に、A が 4 回更新して送る(サーバーは v5)
        server.beforeNextPut = {
            for (p in listOf("a2", "a3", "a4", "a5")) a.repo.update(SHARED, id, LoginItem("共有", "u", p))
            a.sync()
        }
        val rb = b.sync() // 409 で v5 だけ取り込む。v2..v4 は次の pull で届く
        assertEquals(1, rb.conflictsResolved)
        val r2 = b.sync()
        assertIs<SyncStatus.Idle>(r2.status, "偽の RollbackSuspected が出ない")
        assertTrue(rb.warnings.isEmpty() && r2.warnings.isEmpty(), "逆行の警告が出ない: ${rb.warnings} ${r2.warnings}")
        a.sync()
        for (d in listOf(a, b)) {
            assertEquals(
                listOf("from-B", "a5", "a4", "a3", "a2", "base"),
                d.repo.history(SHARED, id).map { (it.content as LoginItem).password },
                "中間版も欠けない",
            )
        }
    }

    @Test
    fun rebasedPendingSurvivesRestartWithoutSecondConflict() {
        val server = MockServer()
        val vk = gkx.domain.KeyHierarchy().newVaultKey()
        val a = Device(M_A, server, vk)
        val b = Device(M_B, server, vk)
        val id = a.repo.create(LoginItem("共有", "u", "base"), SHARED)
        a.sync(); b.sync()
        b.repo.update(SHARED, id, LoginItem("共有", "u", "from-B"))
        server.beforeNextPut = { a.repo.update(SHARED, id, LoginItem("共有", "u", "from-A")); a.sync() }
        // 409 で付け替えた直後に通信が切れ、再投稿は届かないまま再起動する
        server.failPutsAfterConflict = true
        val r1 = b.sync()
        assertEquals(1, r1.conflictsResolved)
        assertIs<SyncStatus.Offline>(r1.status)
        assertEquals(2L, b.db.outbox.all().single().baseVersion, "outbox の行も新しい土台に書き換わる")

        val b2 = b.restart(server)
        server.failPutsAfterConflict = false
        val r2 = b2.sync()
        assertEquals(0, r2.conflictsResolved, "再び 409 にならない")
        assertEquals(1, r2.pushed, "1 回の送信で通る")
        assertEquals(0, b2.db.outbox.size())
        val got = b2.repo.get(SHARED, id)!!
        assertEquals("from-B", (got.content as? LoginItem)?.password, "failure=${got.failure} v=${got.version}")
        assertEquals(listOf(3L, 2L, 1L), server.ledger.history(id).map { it.version })
    }

    @Test
    fun rejectedChangeStaysInQueueAndIsListed() {
        val server = MockServer()
        val vk = gkx.domain.KeyHierarchy().newVaultKey()
        val a = Device(M_A, server, vk)
        val id = a.repo.create(login, SHARED)
        a.sync()
        server.roles[M_A] = VaultRole.VIEWER // サーバー側で権限が変わった
        a.repo.update(SHARED, id, LoginItem("銀行", "taro", "rejected"))
        val r = a.sync()
        assertEquals(1, r.rejected)
        assertEquals(SyncStatus.Incomplete(a.clock.nowEpochMillis(), rejected = 1, deferred = 0), r.status, "拒否された変更が残る間は Idle にしない")
        val rej = a.repo.rejectedChanges().single()
        assertEquals("viewer_cannot_write", rej.reason)
        assertEquals(PendingKind.PUT, rej.kind)
        assertEquals(SHARED, rej.vaultId)
        assertEquals(id, rej.itemId)
        assertEquals(1L, rej.baseVersion)
        assertEquals(1, a.db.outbox.size(), "キューに残る")
        assertEquals(0, a.sync().rejected, "拒否済みは再送しない")
        assertTrue(a.repo.history(SHARED, id).first().isPending, "ローカル版は残り、未送信と分かる")
    }

    @Test
    fun rebaserReportsLockedInsteadOfThrowing() {
        val (d, _) = setup()
        d.repo.create(login)
        val change = d.store.pendingChanges().single()
        val rebaser = ItemPayloadRebaser(d.db, d.session, d.keys)
        val blob = assertIs<RebaseResult.Rebased>(rebaser.rebase(change, 5)).payload
        val opened = d.keys.openItem(
            d.session.vaultKeyFrom(d.db, change.vaultId)!!, change.vaultId, change.itemId, 5, gkx.domain.ItemSchema.CURRENT, blob,
        )
        assertIs<gkx.domain.ItemOpenResult.Opened>(opened)
        assertIs<gkx.domain.ItemOpenResult.Failed>(
            d.keys.openItem(d.session.vaultKeyFrom(d.db, change.vaultId)!!, change.vaultId, change.itemId, 2, gkx.domain.ItemSchema.CURRENT, blob),
            "新しい版番号が AD に入る",
        )
        // 自分の暗号文として開けない(版が合わない)変更は、例外ではなく Failed
        val wrong = gkx.sync.PendingChange(change.id, change.kind, change.vaultId, change.itemId, change.baseVersion + 3, change.payload)
        assertIs<RebaseResult.Failed>(rebaser.rebase(wrong, 9))
        d.session.lock()
        assertEquals(RebaseResult.Locked, rebaser.rebase(change, 6), "ロック中は例外を投げない")
    }

    // ---- MUST-4: ロック中でも同期は維持できる(ARCH §6.3) ----

    @Test
    fun conflictWhileLockedKeepsEditQueuedAndIsResolvedAfterUnlock() {
        val server = MockServer()
        val vk = gkx.domain.KeyHierarchy().newVaultKey()
        val a = Device(M_A, server, vk)
        val b = Device(M_B, server, vk)
        val id = a.repo.create(LoginItem("共有", "u", "base"), SHARED)
        a.sync(); b.sync()
        b.repo.update(SHARED, id, LoginItem("共有", "u", "from-B"))
        val other = b.repo.create(LoginItem("別", "u", "other"), SHARED)
        a.repo.update(SHARED, id, LoginItem("共有", "u", "from-A")); a.sync()
        b.session.lock() // 画面を閉じてロックされたまま、裏で同期が走る

        val r = b.sync()
        assertEquals(SyncStatus.Incomplete(b.clock.nowEpochMillis(), rejected = 0, deferred = 1), r.status, "例外にならず、状態も Syncing で止まらない")
        assertEquals(r.status, b.engine.status.value)
        assertEquals(1, r.pushed, "競合していない変更は送られる")
        assertEquals(1, server.ledger.history(other).size)
        assertEquals(1, b.db.outbox.size(), "競合した変更はキューに残る")
        assertTrue(b.repo.rejectedChanges().isEmpty(), "恒久退避にしない")

        val b2 = b.restart(server) // 解除(鍵を持ち直す)
        val r2 = b2.sync()
        assertIs<SyncStatus.Idle>(r2.status, "rejected=${b2.repo.rejectedChanges().map { it.reason }} deferred=${r2.deferred} warn=${r2.warnings}")
        assertEquals(1, r2.pushed)
        a.sync()
        for (d in listOf(a, b2)) {
            assertEquals(listOf("from-B", "from-A", "base"), d.repo.history(SHARED, id).map { (it.content as LoginItem).password })
        }
    }

    // ---- MUST-3: 承認待ちの間の編集は承認後に届く / 拒否された変更の再送と破棄 ----

    @Test
    fun itemsCreatedWhilePendingAreSentAfterApproval() {
        val (d, server) = setup()
        server.memberStatus[M_A] = "pending"
        val id = d.repo.create(login, SHARED)
        d.repo.update(SHARED, id, LoginItem("銀行", "taro", "pw-2"))
        val r1 = d.sync()
        assertEquals(SyncStatus.AwaitingApproval, r1.status)
        assertTrue(d.repo.rejectedChanges().isEmpty(), "承認待ちは「送れなかった変更」にしない")
        assertEquals(2, d.db.outbox.size())
        assertEquals(SyncStatus.AwaitingApproval, d.sync().status)
        assertEquals("pw-2", (d.repo.get(SHARED, id)!!.content as LoginItem).password, "手元では見える")

        val d2 = d.restart(server) // 承認を待つ間にアプリを再起動しても残る
        server.memberStatus.remove(M_A) // 管理者が承認した
        val r2 = d2.sync()
        assertIs<SyncStatus.Idle>(r2.status)
        assertEquals(2, r2.pushed, "承認後の次の同期で自動的に送られる")
        assertEquals(0, d2.db.outbox.size())
        assertEquals(listOf(2L, 1L), server.ledger.history(id).map { it.version })
        assertFalse(d2.repo.get(SHARED, id)!!.isPending)
    }

    private fun rejectedSetup(): Triple<Device, MockServer, String> {
        val (a, server) = setup()
        val id = a.repo.create(login, SHARED)
        a.sync()
        server.roles[M_A] = VaultRole.VIEWER // サーバー側で権限が変わった
        a.repo.update(SHARED, id, LoginItem("銀行", "taro", "rejected-1"))
        a.repo.update(SHARED, id, LoginItem("銀行", "taro", "rejected-2"))
        assertEquals(2, a.sync().rejected)
        return Triple(a, server, id)
    }

    @Test
    fun retryRejectedSendsTheChangeAgainInOrder() {
        val (a, server, id) = rejectedSetup()
        val rej = a.repo.rejectedChanges()
        assertEquals(listOf(1L, 2L), rej.map { it.baseVersion })
        assertFalse(a.repo.retryRejected(9_999), "無い id は何もしない")
        server.roles[M_A] = VaultRole.EDITOR // 権限が戻った
        assertIs<SyncStatus.Incomplete>(a.sync().status, "再送を選ぶまでは送らない")
        assertEquals(1, server.ledger.history(id).size)

        assertTrue(a.repo.retryRejected(rej[0].id))
        assertEquals(listOf("viewer_cannot_write"), a.repo.rejectedChanges().map { it.reason }, "後続の拒否は拒否のまま")
        assertEquals(listOf(1L, 2L), a.db.outbox.all().map { it.baseVersion }, "アイテム内の送信順は保たれる")
        val r = a.sync()
        assertEquals(1, r.pushed)
        assertTrue(a.repo.retryRejected(a.repo.rejectedChanges().single().id))
        val r2 = a.sync()
        assertEquals(1, r2.pushed)
        assertIs<SyncStatus.Idle>(r2.status)
        assertEquals(listOf("rejected-2", "rejected-1", "pw-1"), a.repo.history(SHARED, id).map { (it.content as LoginItem).password })
        assertEquals(3, server.ledger.history(id).size)
    }

    @Test
    fun discardRejectedDropsTheChangeAndShowsConfirmedVersionAgain() {
        val (a, server, id) = rejectedSetup()
        assertEquals("rejected-2", (a.repo.get(SHARED, id)!!.content as LoginItem).password)
        val pendingId = run {
            // 送信待ち(拒否されていない)変更は破棄できない
            server.online = false
            val other = a.repo.create(note)
            a.db.outbox.all().single { it.itemId == other }.id
        }
        assertFalse(a.repo.discardRejected(pendingId))
        server.online = true

        for (rej in a.repo.rejectedChanges().asReversed()) assertTrue(a.repo.discardRejected(rej.id))
        assertTrue(a.repo.rejectedChanges().isEmpty())
        val v = a.repo.get(SHARED, id)!!
        assertEquals("pw-1", (v.content as LoginItem).password, "確定済みの最新版の表示に戻る")
        assertFalse(v.isPending)
        assertEquals(1, a.repo.history(SHARED, id).size, "破棄した版は履歴にも出ない")
        assertEquals(1, a.db.outbox.size(), "ほかの変更は残る")
        assertEquals(1, server.ledger.history(id).size, "サーバーには送られていない")
        // 破棄後の編集は確定版の続きの版番号になる
        server.roles[M_A] = VaultRole.EDITOR
        a.repo.update(SHARED, id, LoginItem("銀行", "taro", "after"))
        assertIs<SyncStatus.Idle>(a.sync().status)
        assertEquals(listOf(2L, 1L), server.ledger.history(id).map { it.version })
        assertEquals("after", (a.repo.get(SHARED, id)!!.content as LoginItem).password)
    }

    // ---- T142: 削除したアイテムが、新規作成の 409 で復活しない ----

    /**
     * サーバーに 版 1(作成)・版 2(削除)があるアイテム ID に、別の端末(取り込み前のバックアップから戻した端末の模擬)が
     * 新規作成(土台 0)を積んで同期した状態。[extraEdit] なら作成の後に編集も 1 つ積む。
     */
    private fun createOnDeletedSetup(extraEdit: Boolean = false): Triple<Device, MockServer, String> {
        val server = MockServer()
        val vk = gkx.domain.KeyHierarchy().newVaultKey()
        val a = Device(M_A, server, vk)
        val id = a.repo.create(login, SHARED)
        a.sync()
        a.repo.delete(SHARED, id)
        a.sync()
        assertEquals(listOf(2L, 1L), server.history(id).map { it.version })

        val restored = Device(M_A, server, vk)
        assertTrue(restored.repo.createWithId(SHARED, id, LoginItem("銀行", "taro", "from-backup")))
        if (extraEdit) restored.repo.update(SHARED, id, LoginItem("銀行", "taro", "from-backup-2"))
        return Triple(restored, server, id)
    }

    @Test
    fun createOnDeletedItemIsNotResurrectedButListedAsRejected() {
        val (d, server, id) = createOnDeletedSetup()
        val r = d.sync()
        assertEquals(1, r.rejected)
        assertEquals(0, r.conflictsResolved, "削除の上に封じ直さない")
        assertIs<SyncStatus.Incomplete>(r.status)
        assertEquals(listOf(2L, 1L), server.history(id).map { it.version }, "サーバーに版 3 はできない")
        assertTrue(server.history(id).first().deleted)
        assertNull(d.repo.get(SHARED, id), "一覧に戻らない")
        val rej = d.repo.rejectedChanges().single()
        assertEquals("deleted_on_server", rej.reason)
        assertEquals(PendingKind.PUT, rej.kind)

        // 選ぶまでは送らない(同期のたびに 409 を繰り返さない)
        val before = server.requests.count { it.method == "PUT" }
        assertIs<SyncStatus.Incomplete>(d.sync().status)
        assertEquals(before, server.requests.count { it.method == "PUT" })
    }

    @Test
    fun retryOfCreateOnDeletedItemRevivesItOnTopOfTheTombstoneAndDoesNotStall() {
        val (d, server, id) = createOnDeletedSetup()
        d.sync()
        assertTrue(d.repo.retryRejected(d.repo.rejectedChanges().single().id))
        assertTrue(d.repo.rejectedChanges().isEmpty())
        assertEquals(listOf(2L), d.db.outbox.all().map { it.baseVersion }, "削除(版 2)の次の版として積み直す")
        assertEquals("from-backup", (d.repo.get(SHARED, id)!!.content as LoginItem).password)

        val r = d.sync()
        assertIs<SyncStatus.Idle>(r.status, "再送を選んだら止まり続けない")
        assertEquals(1, r.pushed)
        assertEquals(0, r.rejected)
        assertEquals(listOf(3L, 2L, 1L), server.history(id).map { it.version })
        val v = d.repo.get(SHARED, id)!!
        assertEquals("from-backup", (v.content as LoginItem).password)
        assertFalse(v.isPending)
        assertEquals(0, d.db.outbox.size())
    }

    @Test
    fun discardOfCreateOnDeletedItemKeepsItDeleted() {
        val (d, server, id) = createOnDeletedSetup()
        d.sync()
        assertTrue(d.repo.discardRejected(d.repo.rejectedChanges().single().id))
        assertIs<SyncStatus.Idle>(d.sync().status)
        assertNull(d.repo.get(SHARED, id))
        assertEquals(2, server.history(id).size)
    }

    @Test
    fun followingEditsOfCreateOnDeletedItemAreRejectedTogetherAndRetriedInOrder() {
        val (d, server, id) = createOnDeletedSetup(extraEdit = true)
        val r = d.sync()
        assertEquals(2, r.rejected, "後続の編集も削除の上に送らない")
        assertEquals(2, server.history(id).size)
        val rej = d.repo.rejectedChanges()
        assertEquals(listOf("deleted_on_server", "deleted_on_server"), rej.map { it.reason })

        assertTrue(d.repo.retryRejected(rej.first().id))
        assertEquals(listOf(2L, 3L), d.db.outbox.all().map { it.baseVersion })
        val r2 = d.sync()
        assertIs<SyncStatus.Idle>(r2.status)
        assertEquals(2, r2.pushed)
        assertEquals(listOf(4L, 3L, 2L, 1L), server.history(id).map { it.version })
        assertEquals(
            listOf("from-backup-2", "from-backup"),
            d.repo.history(SHARED, id).filter { it.version >= 3 }.map { (it.content as LoginItem).password },
        )
    }

    @Test
    fun retryOfCreateOnDeletedItemNeedsUnlockedSession() {
        val (d, _, _) = createOnDeletedSetup()
        d.sync()
        val rejId = d.repo.rejectedChanges().single().id
        d.session.lock()
        assertFailsWith<SessionLockedException> { d.repo.retryRejected(rejId) }
        assertEquals(listOf("deleted_on_server"), d.db.outbox.all().map { it.lastError }, "ロック中は何も書き換えない")
    }

    // ---- 段 2 ----

    @Test
    fun rebaseToLowerVersionDoesNotLeaveOrphanShownAsLatest() {
        // 先行の変更が拒否され、後続の変更が 409 で「より小さい版番号」へ付け替わる場合
        val (a, server) = setup()
        val id = a.repo.create(login, SHARED)
        a.sync()
        server.roles[M_A] = VaultRole.VIEWER
        a.repo.update(SHARED, id, LoginItem("銀行", "taro", "edit-1")) // v2(拒否される)
        assertEquals(1, a.sync().rejected)
        server.roles[M_A] = VaultRole.EDITOR
        a.repo.update(SHARED, id, LoginItem("銀行", "taro", "edit-2")) // v3(土台 2)→ 409(サーバーは v1)→ 土台 1 = v2 に付け替え
        val r = a.sync()
        assertEquals(1, r.conflictsResolved)
        assertEquals(1, r.pushed)
        assertEquals(listOf(2L, 1L), server.ledger.history(id).map { it.version })
        val v = a.repo.get(SHARED, id)!!
        assertEquals(2L, v.version, "旧版番号(v3)の未送信の行が最新として残らない")
        assertEquals("edit-2", (v.content as LoginItem).password)
        assertFalse(v.isPending)
        assertEquals(listOf(2L, 1L), a.repo.history(SHARED, id).map { it.version })
        // 次の編集は確定版の続き(v3)になり、サーバーと食い違わない
        assertTrue(a.repo.discardRejected(a.repo.rejectedChanges().single().id))
        a.repo.update(SHARED, id, LoginItem("銀行", "taro", "edit-3"))
        val r2 = a.sync()
        assertEquals(0, r2.conflictsResolved)
        assertIs<SyncStatus.Idle>(r2.status)
        assertEquals("edit-3", (a.repo.get(SHARED, id)!!.content as LoginItem).password)
    }

    @Test
    fun versionFailingAeadIsNotShownAsLatest() {
        val server = MockServer()
        val vk = gkx.domain.KeyHierarchy().newVaultKey()
        val a = Device(M_A, server, vk)
        val b = Device(M_B, server, vk)
        val id = a.repo.create(LoginItem("共有", "u", "v1"), SHARED)
        a.sync()
        a.repo.update(SHARED, id, LoginItem("共有", "u", "v2")); a.sync()
        b.sync()
        // サーバーが「版 3」として、版 1 の暗号文を配る(AD の版が違うので AEAD の検証に失敗する)
        val old = b.db.itemHistory(SHARED, id).first { it.version == 1L }
        b.db.putItemVersion(gkx.storage.ItemVersionRecord(SHARED, id, 3, 99, old.blob, false, M_A, 5))

        val v = b.repo.get(SHARED, id)!!
        assertEquals(2L, v.version, "検証に通る直近の版を表示する")
        assertEquals("v2", (v.content as LoginItem).password)
        assertTrue(v.integrityWarning, "警告フラグが付く")
        assertNull(v.failure)
        assertTrue(b.repo.list(SHARED).single { it.itemId == id }.integrityWarning)
        // 履歴には失敗した版も(失敗として)出る
        val h = b.repo.history(SHARED, id)
        assertEquals(listOf(3L, 2L, 1L), h.map { it.version })
        assertEquals(ItemReadFailure.AUTHENTICATION_FAILED, h.first().failure)
        // 問題が無いアイテムには警告が付かない
        assertFalse(a.repo.get(SHARED, id)!!.integrityWarning)
    }

    @Test
    fun whenNoVersionVerifiesTheFailureIsReportedWithWarning() {
        val server = MockServer()
        val a = Device(M_A, server, gkx.domain.KeyHierarchy().newVaultKey())
        val b = Device(M_B, server, gkx.domain.KeyHierarchy().newVaultKey())
        val id = a.repo.create(login, SHARED)
        for (r in a.db.itemHistory(SHARED, id)) b.db.putItemVersion(gkx.storage.ItemVersionRecord(r.vaultId, r.itemId, r.version, 7, r.blob, false, M_A, 1))
        val v = b.repo.get(SHARED, id)!!
        assertNull(v.content)
        assertEquals(ItemReadFailure.AUTHENTICATION_FAILED, v.failure)
        assertTrue(v.integrityWarning)
    }

    @Test
    fun receivedVersionReusingAnotherVersionsSeqIsNotAppliedAndNothingIsLost() {
        val server = MockServer()
        val vk = gkx.domain.KeyHierarchy().newVaultKey()
        val a = Device(M_A, server, vk)
        val b = Device(M_B, server, vk)
        val first = a.repo.create(LoginItem("一つ目", "u", "p1"), SHARED); a.sync() // seq 1
        val second = a.repo.create(LoginItem("二つ目", "u", "p2"), SHARED); a.sync() // seq 2
        // B の手元では seq 2 は別のアイテムの版として記録済み(サーバーが seq を使い回して別の版を配る状況)
        val known = "00000000-0000-4000-8000-00000000abcd"
        b.db.putItemVersion(gkx.storage.ItemVersionRecord(SHARED, known, 1, 2, byteArrayOf(9, 9), false, M_A, 1))

        val r = b.sync()
        assertEquals(1, r.warnings.size, "seq の使い回しは警告: ${r.warnings}")
        assertEquals(1, r.pulled, "衝突していない版は適用される(ページ全体は巻き戻らない)")
        assertNotNull(b.repo.get(SHARED, first))
        assertNull(b.repo.get(SHARED, second), "衝突した版は適用しない")
        assertContentEquals(byteArrayOf(9, 9), b.db.itemHistory(SHARED, known).single().blob, "既存の行は消えない・変わらない")
        assertEquals(2L, b.db.seqOwner(2)?.let { 2L }, "seq 2 の持ち主は元のまま")
        assertEquals(known, b.db.seqOwner(2)!!.itemId)
    }
}
