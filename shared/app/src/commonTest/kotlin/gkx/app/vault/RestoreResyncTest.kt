package gkx.app.vault

import gkx.app.admin.AdminApi
import gkx.app.admin.AdminError
import gkx.app.admin.AdminResult
import gkx.app.admin.RestoreAdmin
import gkx.app.device.restoreGuard
import gkx.crypto.SignedMessages
import gkx.crypto.Signer
import gkx.domain.ItemContent
import gkx.domain.KeyHierarchy
import gkx.domain.LoginItem
import gkx.domain.MemberRole
import gkx.domain.RestoreRejectReason
import gkx.domain.VaultKey
import gkx.storage.OrphanState
import gkx.sync.ResyncPhase
import gkx.sync.SyncStatus
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * サーバー復元後の送り直し(ARCH 付録 B.3a「巻き戻しと送り直し」の 3、T74)を、模擬サーバー・本物の暗号・本物の宣言の検証
 * ([gkx.app.device.AdminRestoreDeclarationVerifier])・管理者の宣言([RestoreAdmin])で通す。
 */
@OptIn(ExperimentalEncodingApi::class)
class RestoreResyncTest {
    private val r1 = "d98eb576359ef23b8c956ecc2dec0822"

    /** 管理者署名鍵(ベクタ restore_declaration.json の種)。 */
    private val adminSeed = hex("ca172b9a2ea389f57a1b374e151c818ad0a7924854b47f2061532f0b6e3220e3")
    private val adminPk = Signer.keyPairFromSeed(adminSeed).publicKey
    private val guard = restoreGuard(TEST_SERVER_ID, adminPk)

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    private fun login(pw: String) = LoginItem("銀行", "taro", pw)
    private fun pw(c: ItemContent?) = (c as LoginItem).password

    private class Family(val server: MockServer, val vk: VaultKey)

    private fun family(): Family {
        val server = MockServer()
        server.admins += M_ADMIN
        return Family(server, KeyHierarchy().newVaultKey())
    }

    private fun Family.device(member: String) = Device(member, server, vk, restoreGuard = guard)

    private fun Family.restoreAdmin(admin: Device, seed: ByteArray? = adminSeed, role: MemberRole = MemberRole.ADMIN) = RestoreAdmin(
        AdminApi(server, FakeSigner(admin.memberId), CountingNonces(), admin.clock), role, seed, TEST_SERVER_ID, admin.store, admin.clock, admin.engine,
    )

    /** 管理者が確認コードを見比べて宣言する(自分の端末も同期して受け入れる)。 */
    private fun Family.declare(admin: Device) = runSync {
        val ra = restoreAdmin(admin)
        val draft = (ra.prepare() as AdminResult.Ok).value
        val out = ra.declare(draft, draft.confirmCode, checklistAcknowledged = true)
        (out as? AdminResult.Ok ?: error("宣言できない: $out")).value
    }

    /** サーバーの最新版を、新しく登録した端末から読む(サーバーに戻ったことの確認)。 */
    private fun Family.readFromFreshDevice(itemId: String, member: String = M_A): ItemView? {
        val fresh = device(member)
        assertIs<SyncStatus.Idle>(fresh.sync().status)
        return fresh.repo.get(SHARED, itemId)
    }

    // ---- 正当な復元 → 宣言 → 受け入れ → 自分の版が送り直されてサーバーに戻る ----

    @Test
    fun ownLaterVersionsAreResentAndNothingIsLost() {
        val f = family()
        val admin = f.device(M_ADMIN)
        val a = f.device(M_A)
        val x = a.repo.create(login("x1"), SHARED)
        val y = a.repo.create(login("y1"), SHARED)
        val del = a.repo.create(login("d1"), SHARED)
        assertIs<SyncStatus.Idle>(a.sync().status)
        admin.sync()
        val backupSeq = f.server.ledger.seq // バックアップの時点(seq 3)

        // バックアップより後: x を 2 回編集、新しいアイテム n、del を削除、y を編集
        a.repo.update(SHARED, x, login("x2"))
        a.repo.update(SHARED, x, login("x3"))
        val n = a.repo.create(login("n1"), SHARED)
        a.repo.delete(SHARED, del)
        a.repo.update(SHARED, y, login("y2"))
        assertIs<SyncStatus.Idle>(a.sync().status)
        admin.sync()

        f.server.restoreFromBackup(backupSeq, r1)

        // 宣言の前は止まる(pull も push もしない)。ローカルの編集は続けられる
        assertEquals(SyncStatus.RestorePending, a.sync().status)
        a.repo.update(SHARED, y, login("y3-offline"))
        assertEquals(SyncStatus.RestorePending, a.sync().status)
        assertEquals(1, a.db.outbox.size())

        // 管理者が宣言 → 管理者の端末も受け入れる
        val declared = f.declare(admin)
        assertIs<SyncStatus.Idle>(declared.sync!!.status, "warnings=${declared.sync!!.warnings}")
        assertEquals(r1, admin.store.restoreState().restoreId)

        // 家族の端末が受け入れて、送り直す
        val r = a.sync()
        assertIs<SyncStatus.Idle>(r.status, "warnings=${r.warnings}")
        assertEquals(ResyncPhase.NONE, a.store.restoreState().phase)
        assertEquals(3, r.resent, "x・n・del の 3 件を送り直した(y は未送信の編集を作り直した)")
        assertEquals(0, r.marked)
        assertTrue(a.db.outbox.size() == 0L, "すべて送れた")

        // 復元点より後に自分が編集したアイテムがサーバーの最新版(途中の版 x2 は送らない)
        assertEquals(listOf(2L, 1L), f.server.history(x).map { it.version })
        assertEquals("x3", pw(f.readFromFreshDevice(x)!!.content))
        // 復元点より後に作ったアイテムが版 1 として作り直される
        assertEquals(listOf(1L), f.server.history(n).map { it.version })
        assertEquals("n1", pw(f.readFromFreshDevice(n)!!.content))
        // 復元点より後に削除したアイテムは削除のまま
        assertTrue(f.server.history(del).first().deleted)
        assertNull(f.readFromFreshDevice(del))
        // 未送信の編集は、サーバーの最新版(v1)を土台に作り直して送った(退避した y2 は送らない)
        assertEquals(listOf(2L, 1L), f.server.history(y).map { it.version })
        assertEquals("y3-offline", pw(f.readFromFreshDevice(y)!!.content))

        // データは失われない: 復元前の版はすべて退避に残り、印は付かない
        val kept = a.db.restoreOrphans()
        assertEquals(5, kept.size, "x v2・v3、n v1、del v2、y v2")
        assertTrue(kept.all { it.state == OrphanState.Resent })
        assertEquals(listOf("x3", "x2"), a.repo.preRestoreVersions(SHARED, x).map { pw(it.view.content) })
        assertEquals(listOf("y2"), a.repo.preRestoreVersions(SHARED, y).map { pw(it.view.content) })
        assertTrue(a.repo.restoreMarkedItems().isEmpty())
        assertFalse(a.repo.get(SHARED, x)!!.restoreMarked)
        assertEquals("x3", pw(a.repo.get(SHARED, x)!!.content))
        assertEquals("n1", pw(a.repo.get(SHARED, n)!!.content))
        assertNull(a.repo.get(SHARED, del))

        // 次の同期は通常どおり(計画は繰り返さない)
        val again = a.sync()
        assertIs<SyncStatus.Idle>(again.status)
        assertEquals(0, again.resent)
        assertEquals(0, again.pushed)
    }

    // ---- 誰かが先に書いていた / 作成者が他人 → 印。印の解消 ----

    @Test
    fun itemsWrittenAfterTheRestoreOrByOthersAreMarkedAndCanBeResolved() {
        val f = family()
        val admin = f.device(M_ADMIN)
        val a = f.device(M_A)
        val bob = f.device(M_B)
        val x = a.repo.create(login("x1"), SHARED)
        val z = a.repo.create(login("z1"), SHARED)
        val w = a.repo.create(login("w1"), SHARED)
        a.sync(); bob.sync(); admin.sync()
        val backupSeq = f.server.ledger.seq

        a.repo.update(SHARED, x, login("x2-mine"))
        a.repo.update(SHARED, w, login("w2-mine"))
        a.sync()
        bob.sync()
        bob.repo.update(SHARED, z, login("z2-bob")) // 作成者が他人の版(M1 は送り直さない)
        bob.sync()
        a.sync()
        admin.sync()

        f.server.restoreFromBackup(backupSeq, r1)
        f.declare(admin)

        // 復元後、宣言を受け入れた別の端末(同じメンバーの新しい端末)が先に x を書いた
        val a2 = f.device(M_A)
        assertIs<SyncStatus.Idle>(a2.sync().status)
        a2.repo.update(SHARED, x, login("x2-after-restore"))
        assertIs<SyncStatus.Idle>(a2.sync().status)

        val r = a.sync()
        assertIs<SyncStatus.Idle>(r.status, "warnings=${r.warnings}")
        assertEquals(1, r.resent, "w だけ送り直した")
        assertEquals(2, r.marked, "x(先に書かれた)と z(作成者が他人)は印")

        // 先に書かれた x は上書きしない。現在の版はサーバーの版で、印が付く
        assertEquals(listOf(2L, 1L), f.server.history(x).map { it.version })
        val xv = a.repo.get(SHARED, x)!!
        assertEquals("x2-after-restore", pw(xv.content))
        assertTrue(xv.restoreMarked)
        val pre = a.repo.preRestoreVersions(SHARED, x)
        assertEquals(listOf("x2-mine"), pre.map { pw(it.view.content) })
        assertTrue(pre.single().marked)
        // 作成者が他人の z も送らずに印
        assertEquals(listOf(1L), f.server.history(z).map { it.version })
        assertTrue(a.repo.get(SHARED, z)!!.restoreMarked)
        assertEquals(setOf(x, z), a.repo.restoreMarkedItems().map { it.itemId }.toSet())
        assertEquals("w2-mine", pw(f.readFromFreshDevice(w)!!.content))

        // 解消 1: 「復元前の版を新しい版として送る」
        a.repo.restorePreRestoreVersion(pre.single().orphanId)
        assertIs<SyncStatus.Idle>(a.sync().status)
        assertEquals(listOf(3L, 2L, 1L), f.server.history(x).map { it.version })
        assertEquals("x2-mine", pw(f.readFromFreshDevice(x)!!.content))
        assertFalse(a.repo.get(SHARED, x)!!.restoreMarked)
        assertEquals("x2-after-restore", pw(a.repo.history(SHARED, x)[1].content), "先に書かれた版は履歴に残る")

        // 解消 2: 「現在の版のままにする」
        assertEquals(1, a.repo.keepCurrentVersion(SHARED, z))
        assertFalse(a.repo.get(SHARED, z)!!.restoreMarked)
        assertTrue(a.repo.restoreMarkedItems().isEmpty())
        assertEquals(0, a.db.outbox.size())
    }

    // ---- ロック中は計画も push もせず、解除後に続きから ----

    @Test
    fun lockedDeviceKeepsReplanUntilUnlocked() {
        val f = family()
        val admin = f.device(M_ADMIN)
        val a = f.device(M_A)
        val x = a.repo.create(login("x1"), SHARED)
        a.sync(); admin.sync()
        val backupSeq = f.server.ledger.seq
        a.repo.update(SHARED, x, login("x2"))
        a.sync(); admin.sync()
        f.server.restoreFromBackup(backupSeq, r1)
        f.declare(admin)

        a.session.lock()
        val r = a.sync()
        assertIs<SyncStatus.Incomplete>(r.status)
        assertEquals(ResyncPhase.REPLAN, a.store.restoreState().phase)
        assertEquals(listOf(1L), f.server.history(x).map { it.version }, "何も送らない")

        val unlocked = a.restart(f.server)
        val r2 = unlocked.sync()
        assertIs<SyncStatus.Idle>(r2.status, "warnings=${r2.warnings}")
        assertEquals(1, r2.resent)
        assertEquals("x2", pw(f.readFromFreshDevice(x)!!.content))
    }

    // ---- 本物の検証で偽の宣言を拒否する ----

    private fun MockServer.signedDeclaration(seed: ByteArray, headSeqSigned: Long, headSeqSent: Long = headSeqSigned, declaredAt: Long = 1_800_000_000L): String {
        val base = restoreBaseId!!
        val sig = Signer.signWithSeed(SignedMessages.restoreDeclaration(TEST_SERVER_ID, restoreId, base, headSeqSigned, declaredAt), seed)
        return """{"server_id":"$TEST_SERVER_ID","restore_id":"$restoreId","base_restore_id":"$base","head_seq":$headSeqSent,"declared_at":$declaredAt,"sig":"${Base64.encode(sig)}"}"""
    }

    @Test
    fun forgedDeclarationsAreRejectedByTheRealVerifier() {
        val f = family()
        val a = f.device(M_A)
        val x = a.repo.create(login("x1"), SHARED)
        a.sync()
        val backupSeq = f.server.ledger.seq
        a.repo.update(SHARED, x, login("x2"))
        a.sync()
        f.server.restoreFromBackup(backupSeq, r1)

        // 別の鍵(管理者署名鍵ではない)で署名した宣言
        f.server.declaration = f.server.signedDeclaration(ByteArray(32) { 9 }, backupSeq)
        val r = a.sync()
        assertEquals(RestoreRejectReason.BAD_SIGNATURE, assertIs<SyncStatus.RollbackSuspected>(r.status).kind)
        // 署名はそのまま、head_seq を書き換えた宣言
        f.server.declaration = f.server.signedDeclaration(adminSeed, backupSeq, headSeqSent = backupSeq - 1)
        assertEquals(RestoreRejectReason.BAD_SIGNATURE, assertIs<SyncStatus.RollbackSuspected>(a.sync().status).kind)
        // どちらも何も変えていない
        assertEquals(TEST_RESTORE_ID, a.store.restoreState().restoreId)
        assertTrue(a.db.restoreOrphans().isEmpty())
        assertEquals("x2", pw(a.repo.get(SHARED, x)!!.content))

        // 正しい署名なら受け入れる
        f.server.declaration = f.server.signedDeclaration(adminSeed, backupSeq)
        assertIs<SyncStatus.Idle>(a.sync().status)
        assertEquals(r1, a.store.restoreState().restoreId)
        assertEquals("x2", pw(f.readFromFreshDevice(x)!!.content))
    }

    // ---- 管理者の宣言: 承認していない宣言は署名されない・管理者以外は使えない ----

    @Test
    fun declarationIsNotSignedWithoutTheConfirmCodeAndOnlyAdminsCanDeclare() = runSync {
        val f = family()
        val admin = f.device(M_ADMIN)
        val a = f.device(M_A)
        a.repo.create(login("x1"), SHARED)
        a.sync(); admin.sync()
        f.server.restoreFromBackup(f.server.ledger.seq, r1)
        fun posts() = f.server.requests.count { it.method == "POST" && it.pathAndQuery == "/v1/admin/restore-declaration" }

        val ra = f.restoreAdmin(admin)
        val draft = (ra.prepare() as AdminResult.Ok).value
        assertEquals(SignedMessages.restoreConfirmCode(TEST_SERVER_ID, r1, TEST_RESTORE_ID, 1), draft.confirmCode)
        assertEquals(Regex("^[0-9A-Z]{4}(-[0-9A-Z]{4}){3}$").matches(draft.confirmCode), true, "4 文字 × 4")
        assertEquals(true, draft.loss.sameLineage)
        assertEquals(0L, draft.loss.changesAfterRestorePoint)

        assertEquals(AdminError.ConfirmCodeMismatch, (ra.declare(draft, "AAAA-AAAA-AAAA-AAAA", true) as AdminResult.Err).error)
        assertEquals(AdminError.InvalidInput("checklist"), (ra.declare(draft, draft.confirmCode, false) as AdminResult.Err).error)
        assertEquals(0, posts(), "照合を通していない宣言は送らない")
        assertNull(f.server.declaration)

        // 管理者以外: クライアントで止まる / サーバーも 403
        val member = f.restoreAdmin(a, seed = null, role = MemberRole.MEMBER)
        val before = f.server.requests.size
        assertEquals(AdminError.NotAdmin, (member.prepare() as AdminResult.Err).error)
        assertEquals(AdminError.NotAdmin, (member.declare(draft, draft.confirmCode, true) as AdminResult.Err).error)
        assertEquals(before, f.server.requests.size, "サーバーへは出ない")
        val bypass = f.restoreAdmin(a, seed = adminSeed, role = MemberRole.ADMIN) // クライアントの判定を偽っても
        assertEquals(AdminError.NotAdmin, (bypass.declare(draft, draft.confirmCode, true) as AdminResult.Err).error)
        assertEquals(0, posts())
        // 管理者署名鍵が無い端末
        assertEquals(AdminError.AdminKeyUnavailable, (f.restoreAdmin(admin, seed = null).prepare() as AdminResult.Err).error)
        assertEquals(AdminError.AdminKeyUnavailable, (f.restoreAdmin(admin, seed = null).declare(draft, draft.confirmCode, true) as AdminResult.Err).error)

        // 確認コードの後にサーバーが別の復元に変わった → 署名しない
        f.server.restoreFromBackup(f.server.ledger.seq, "d02603ed9d6af6e75fe32e0db5185cd3")
        assertEquals(AdminError.RestoreMismatch, (ra.declare(draft, draft.confirmCode, true) as AdminResult.Err).error)
        assertEquals(0, posts())

        // 照合を通した宣言は登録され、宣言の時刻は受け入れ済みの下限より大きい
        val fresh = (ra.prepare() as AdminResult.Ok).value
        val ok = (ra.declare(fresh, fresh.confirmCode.lowercase().replace("-", " "), true) as AdminResult.Ok).value
        assertEquals(1, posts())
        assertNotNull(f.server.declaration)
        assertEquals(admin.clock.nowEpochMillis() / 1000, ok.declaration.declaredAt, "declared_at = max(端末の時計, 下限 + 1)")
        assertIs<SyncStatus.Idle>(ok.sync!!.status)
        assertEquals("d02603ed9d6af6e75fe32e0db5185cd3", admin.store.restoreState().restoreId)
    }

    @Test
    fun serverThatWasNeverRestoredHasNothingToDeclare() = runSync {
        val f = family()
        val admin = f.device(M_ADMIN)
        admin.sync()
        assertEquals(AdminError.NotRestored, (f.restoreAdmin(admin).prepare() as AdminResult.Err).error)
    }
}
