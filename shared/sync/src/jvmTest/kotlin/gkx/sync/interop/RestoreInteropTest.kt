package gkx.sync.interop

import gkx.app.admin.AdminError
import gkx.app.admin.AdminResult
import gkx.app.vault.ItemView
import gkx.crypto.SignedMessages
import gkx.crypto.Signer
import gkx.crypto.SystemRandom
import gkx.domain.LoginItem
import gkx.domain.RestoreRejectReason
import gkx.domain.SecureNoteItem
import gkx.sync.ApiError
import gkx.sync.ApiResult
import gkx.sync.HttpResponseData
import gkx.sync.SyncReport
import gkx.sync.SyncStatus
import java.io.File
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue

/**
 * サーバー復元後の再同期の結合検証(T77。Kotlin ↔ Docker の実 gilkaxad)。ARCH 付録 B.3a / `ops/recovery-server.md` §5。
 * 実サーバーで「導入 → 同期 → バックアップ → さらに編集 → サーバーを消して `gilkaxad restore` → 宣言の前は止まる → 宣言 → 再同期」を通し、
 * 攻撃(偽の署名・宣言の再利用・宣言より古い状態・宣言のない巻き戻し)では端末が何も変えずに止まることを確かめる。
 * Docker / イメージが無い環境では理由を出して Skip する(`make restore-interop-test` が Skip を失敗にする)。
 */
@OptIn(ExperimentalEncodingApi::class)
class RestoreInteropTest {
    private fun world(body: (RestoreWorld) -> Unit) {
        val skip = DockerServer.unavailableReason()
        assumeTrue("復元後の再同期の結合を Skip: $skip", skip == null)
        val tmp = File.createTempFile("gkx-restore-interop", "").also { it.delete(); it.mkdirs() }
        val srv = DockerServer.create()
        val w = RestoreWorld(srv, tmp)
        try {
            srv.start()
            println("[restore] gilkaxad 起動: server_id=${srv.serverId} fp=${srv.fingerprint}")
            body(w)
        } finally {
            w.close()
        }
    }

    private fun login(n: String, pw: String = "pw-$n") = LoginItem("サイト$n", "user$n", pw, "https://$n.example/", "メモ$n")

    /** バックアップ前の状態を作り、バックアップし、そのあとに両端末がさらに編集して同期する。 */
    private class Prepared(
        val age: AgeKeys.KeyPair,
        val backupFile: String,
        val adminItems: Map<String, gkx.domain.ItemContent>,
        val memberItems: Map<String, gkx.domain.ItemContent>,
        val adminBeforeBackup: Map<String, gkx.domain.ItemContent>,
        val memberBeforeBackup: Map<String, gkx.domain.ItemContent>,
        val memberPostBackupIds: Set<String>,
    )

    private fun prepareWithBackup(w: RestoreWorld): Prepared {
        w.enrollAdmin()
        w.enrollMember()
        val a = w.admin
        val m = w.member
        // バックアップより前
        val a1 = a.repo.create(login("a1"))
        a.repo.create(SecureNoteItem("管理者のメモ", "本文A"))
        val m1 = m.repo.create(login("m1"))
        val m2 = m.repo.create(SecureNoteItem("家族のメモ", "本文M"))
        assertIs<SyncStatus.Idle>(a.sync().status)
        assertIs<SyncStatus.Idle>(m.sync().status)
        val adminBefore = a.contents()
        val memberBefore = m.contents()
        // バックアップ(日次のジョブを待たず、age 公開鍵を渡して再起動 → 起動直後の 1 回)
        val age = AgeKeys.generate()
        val file = w.srv.backupNow(age.recipient)
        w.srv.startServer()
        println("[restore] バックアップ: $file(復元点より前の A=${adminBefore.size} 件 / M=${memberBefore.size} 件)")
        // 復元点より後(両端末とも編集と作成。M は削除も)
        val vaultA = a.repo.list().first().vaultId
        val vaultM = m.repo.list().first().vaultId
        a.repo.update(vaultA, a1, login("a1", "pw-a1-after"))
        a.repo.create(login("a3"))
        m.repo.update(vaultM, m1, login("m1", "pw-m1-after"))
        val m3 = m.repo.create(login("m3"))
        m.repo.delete(vaultM, m2)
        assertIs<SyncStatus.Idle>(a.sync().status)
        assertIs<SyncStatus.Idle>(m.sync().status)
        assertIs<SyncStatus.Idle>(a.sync().status) // 管理者の端末のカーソルも最新まで進める
        val adminAfter = a.contents()
        val memberAfter = m.contents()
        assertEquals(adminBefore.size + 1, adminAfter.size, "A: 作成 1 件")
        assertEquals(memberBefore.size, memberAfter.size, "M: 作成 1 件 - 削除 1 件")
        return Prepared(age, file, adminAfter, memberAfter, adminBefore, memberBefore, setOf(m1, m2, m3))
    }

    /** サーバーを止めて消し、空のボリュームへ `gilkaxad restore` して起動する。復元の出力と、起動後の指紋を確かめる。 */
    private fun destroyAndRestore(w: RestoreWorld, p: Prepared): DockerServer.RestoreOutput {
        w.srv.stopServer()
        val out = w.srv.restoreFromBackup(p.backupFile, p.age.identity)
        println("[restore] gilkaxad restore: epoch=${out.restoreEpoch} restore_id=${out.restoreId} head_seq=${out.headSeq} code=${out.confirmCode}")
        w.srv.startServer()
        w.srv.fingerprintInLogs()?.let { assertEquals(w.srv.fingerprint, it, "復元後の SPKI 指紋が変わらない(証明書が戻る)") }
        return out
    }

    private fun SyncReport.str() = "status=$status pulled=$pulled pushed=$pushed rewound=$rewound resent=$resent marked=$marked conflicts=$conflictsResolved"

    private fun assertRollback(r: SyncReport, kind: RestoreRejectReason) {
        val s = r.status
        assertIs<SyncStatus.RollbackSuspected>(s, "RollbackSuspected になるはず: ${r.str()}")
        assertEquals(kind, s.kind, "拒否の理由: ${s.reason}")
        assertEquals(0, r.pulled)
        assertEquals(0, r.pushed)
        assertEquals(0, r.rewound)
    }

    /** 新しい端末(キットで登録)から読んで、サーバーが期待どおりの内容を持つことを確かめる(失われたアイテムが 0 件)。 */
    private fun assertServerHas(w: RestoreWorld, kit: gkx.app.onboarding.RecoveryKit, name: String, expected: Map<String, gkx.domain.ItemContent>) {
        val c = w.newDevice(kit, name)
        val r = c.sync()
        assertIs<SyncStatus.Idle>(r.status, r.str())
        assertEquals(expected, c.contents(), "$name: サーバーに戻った内容")
    }

    // ---------------------------------------------------------------------------------------------------------------

    /** 復元していないサーバーでは宣言できない(クライアントで止まる + サーバーも 409 not_restored)。 */
    @Test
    fun unrestoredServerRejectsDeclaration() = world { w ->
        w.enrollAdmin()
        val a = w.admin
        // 復元していないサーバーでは宣言できない(クライアントで止まる + サーバーも 409 not_restored)
        val unrestored = runBlocking { a.restoreAdmin().prepare() }
        assertEquals(AdminResult.Err(AdminError.NotRestored), unrestored)
        val hello = (runBlocking { a.api.hello() } as ApiResult.Ok).value
        assertEquals(0L, hello.restoreEpoch)
        val notRestored = runBlocking {
            a.adminApi.postRestoreDeclaration(w.srv.serverId, hello.restoreId!!, "0".repeat(32), 0, System.currentTimeMillis() / 1000, ByteArray(64))
        }
        assertEquals(ApiError.BadRequest(409, "not_restored"), (notRestored as ApiResult.Failure).error)
        println("[restore] 未復元のサーバー: prepare=NotRestored / POST=409 not_restored")
    }

    /** シナリオ 1: 正当な復元。宣言の前は止まり、宣言のあとに各端末が自分の版を送り直す。データは失われない。 */
    @Test
    fun legitimateRestoreThenDeclarationResyncsWithoutLoss() = world { w ->
        val p = prepareWithBackup(w)
        val a = w.admin
        val m = w.member
        val out = destroyAndRestore(w, p)

        // 宣言の前: 両端末とも RestorePending。端末の保存値と閲覧は変わらない(変更は端末に溜まる)
        val offlineId = m.repo.create(login("m-offline")) // 宣言の前に家族が書いた変更は Outbox に溜まる
        val mBefore = m.snapshot()
        val rp = m.sync()
        assertEquals(SyncStatus.RestorePending, rp.status, rp.str())
        assertEquals(mBefore, m.snapshot(), "RestorePending の同期は端末を何も変えない")
        val aBefore = a.snapshot()
        assertEquals(SyncStatus.RestorePending, a.sync().status)
        assertEquals(aBefore, a.snapshot())
        println("[restore] 宣言の前: M=RestorePending(端末は不変) A=RestorePending")

        // 管理者: 確認コードを復元の出力と見比べて宣言する(間違った確認コードでは署名しない)
        val ra = a.restoreAdmin()
        val draft = (runBlocking { ra.prepare() } as AdminResult.Ok).value
        assertEquals(out.confirmCode, draft.confirmCode, "端末が計算した確認コード = gilkaxad restore の出力")
        assertEquals(out.restoreId, draft.restoreId)
        assertEquals(out.headSeq, draft.headSeq)
        assertEquals(true, draft.loss.sameLineage)
        assertTrue((draft.loss.changesAfterRestorePoint ?: 0) > 0, "失われる範囲(復元点より後に管理者の端末が見ていた変更)が出る")
        assertEquals(AdminResult.Err(AdminError.ConfirmCodeMismatch), runBlocking { ra.declare(draft, "AAAA-AAAA-AAAA-AAAA", true) })
        assertEquals(AdminResult.Err(AdminError.InvalidInput("checklist")), runBlocking { ra.declare(draft, out.confirmCode, false) })
        assertEquals(SyncStatus.RestorePending, m.sync().status, "署名されていないので家族は待ったまま")
        // 画面の確認コードの揺れ(小文字・区切りなし)は同じとみなされる
        val declared = (runBlocking { ra.declare(draft, out.confirmCode.lowercase().replace("-", " "), true) } as? AdminResult.Ok)?.value
            ?: error("宣言に失敗")
        assertEquals(out.restoreId, declared.declaration.restoreId)
        val selfSync = assertNotNull(declared.sync)
        println("[restore] 宣言(管理者の端末が登録直後に同期): ${selfSync.str()}")
        assertIs<SyncStatus.Idle>(selfSync.status)
        assertTrue(selfSync.rewound > 0, "管理者の端末も復元点より後の確定版を退避した")
        assertEquals(0, selfSync.marked)

        // 家族: 次の同期で自動的に受け入れ、復元点より後の自分の版を送り直す。家族は何も押さない
        val rm = m.sync()
        println("[restore] 家族の再同期: ${rm.str()}")
        assertIs<SyncStatus.Idle>(rm.status)
        assertTrue(rm.rewound > 0)
        assertTrue(rm.resent > 0)
        assertEquals(0, rm.marked, "復元後に誰も先に書いていないので印は付かない")
        assertTrue(m.repo.restoreMarkedItems().isEmpty())
        // 宣言の前に書いた変更(m-offline)も含め、送り直しのあとにサーバーへ届く
        assertIs<SyncStatus.Idle>(m.sync().status)
        assertEquals(p.memberItems.keys + offlineId, m.contents().keys, "家族: 失われたアイテムが 0 件")
        assertEquals(p.memberItems, m.contents().filterKeys { it != offlineId }, "家族: 復元点より後の編集・削除も残る")
        assertTrue(m.repo.list().none(ItemView::isPending), "送り直したものは確定版")
        // 管理者も同じ
        assertIs<SyncStatus.Idle>(a.sync().status)
        assertEquals(p.adminItems, a.contents(), "管理者: 復元点より後の編集と作成も残る")

        // サーバーに戻っている: 新しい端末(キットで登録)から読むと、復元点より後の内容が揃っている
        assertServerHas(w, w.memberKit, "M2", m.contents())
        assertServerHas(w, w.adminKit, "A2", p.adminItems)
        println("[restore] 復元点より後の内容が、新端末からも読める(M=${m.contents().size} 件, A=${p.adminItems.size} 件)")

        // 2 回目以降は通常の同期(保存値は新しい系統)
        assertEquals(0, m.sync().pushed)
        assertIs<SyncStatus.Idle>(m.sync().status)
        // 宣言は取得できる(管理者が登録したもの)
        val got = (runBlocking { m.api.getRestoreDeclaration() } as ApiResult.Ok).value
        assertEquals(out.restoreId, got?.restoreId)
        // 同じ復元に対する宣言の再登録は置き換え(確認コード・値が同じなら成功する)
        val again = runBlocking { a.restoreAdmin().prepare() } as AdminResult.Ok
        assertTrue(again.value.alreadyDeclared)
        // 値の食い違う宣言は 409 restore_mismatch(サーバーは保存しない)
        val mismatch = runBlocking {
            a.adminApi.postRestoreDeclaration(
                w.srv.serverId, out.restoreId, draft.baseRestoreId, draft.headSeq + 1, System.currentTimeMillis() / 1000, ByteArray(64),
            )
        }
        assertEquals(ApiError.BadRequest(409, "restore_mismatch"), (mismatch as ApiResult.Failure).error)
        assertEquals(draft.headSeq, (runBlocking { m.api.getRestoreDeclaration() } as ApiResult.Ok).value?.headSeq, "保存された宣言は変わらない")
        println("[restore] 409 restore_mismatch: 保存されない")
    }

    /** 管理者が見比べたあとにサーバーの値が変わったら(DB の差し替え)署名せずに止まる。 */
    @Test
    fun declareStopsWhenServerChangedAfterConfirmation() = world { w ->
        val p = prepareWithBackup(w)
        val out = destroyAndRestore(w, p)
        val ra = w.admin.restoreAdmin()
        val draft = (runBlocking { ra.prepare() } as AdminResult.Ok).value
        assertEquals(out.confirmCode, draft.confirmCode)
        // 見比べたあと、もう一度復元された(同じバックアップ)ことにする
        w.srv.stopServer()
        val out2 = w.srv.restoreFromBackup(p.backupFile, p.age.identity)
        assertTrue(out2.restoreId != out.restoreId, "同じバックアップでも restore_id は毎回違う")
        assertEquals(out.headSeq, out2.headSeq)
        w.srv.startServer()
        assertEquals(AdminResult.Err(AdminError.RestoreMismatch), runBlocking { ra.declare(draft, out.confirmCode, true) })
        // 古い確認コードを返す(控えが 1 回目のまま)と、新しい下書きとは確認コードが一致しない
        val draft2 = (runBlocking { ra.prepare() } as AdminResult.Ok).value
        assertEquals(out2.confirmCode, draft2.confirmCode)
        assertTrue(draft2.confirmCode != draft.confirmCode)
        assertEquals(AdminResult.Err(AdminError.ConfirmCodeMismatch), runBlocking { ra.declare(draft2, out.confirmCode, true) })
        println("[restore] 見比べたあとの差し替え: RestoreMismatch / 古い確認コード: ConfirmCodeMismatch")
    }

    /**
     * シナリオ 2-a/b: 偽の署名(別の鍵)→ 宣言より小さい head_seq(応答を書き換える模擬)。どちらも家族の端末は何も変えずに止まり、
     * 攻撃が終われば(正しい宣言が見えれば)受け入れて再同期できる。
     */
    @Test
    fun forgedSignatureAndOlderThanDeclaredStopWithoutChange() = world { w ->
        val p = prepareWithBackup(w)
        val a = w.admin
        val m = w.member
        val out = destroyAndRestore(w, p)
        val draft = (runBlocking { a.restoreAdmin().prepare() } as AdminResult.Ok).value
        val declaredAt = System.currentTimeMillis() / 1000
        assertEquals(SyncStatus.RestorePending, m.sync().status)
        val before = m.snapshot()

        // (1) 偽の署名: 管理者の端末の認証で、別の鍵の署名を登録する(サーバーは署名を検証しない)
        val fake = SystemRandom.nextBytes(32)
        val forged = Signer.signWithSeed(SignedMessages.restoreDeclaration(draft.serverId, draft.restoreId, draft.baseRestoreId, draft.headSeq, declaredAt), fake)
        assertIs<ApiResult.Ok<*>>(runBlocking { a.adminApi.postRestoreDeclaration(draft.serverId, draft.restoreId, draft.baseRestoreId, draft.headSeq, declaredAt, forged) })
        val r1 = m.sync()
        println("[restore] 偽の署名: ${r1.str()}")
        assertRollback(r1, RestoreRejectReason.BAD_SIGNATURE)
        assertEquals(before, m.snapshot(), "偽の署名では何も変えない")
        assertEquals(before, m.also { it.sync() }.snapshot(), "再試行しても同じ(自動の再試行では解消しない)")

        // (2) 正しい宣言に置き換える。ただし応答を書き換え、サーバーの head_seq を宣言の復元点より小さく見せる
        val declared = (runBlocking { a.restoreAdmin().declare(draft, out.confirmCode, true) } as? AdminResult.Ok)?.value ?: error("宣言に失敗")
        assertEquals(draft.headSeq, declared.declaration.headSeq)
        assertTrue(draft.headSeq >= 1)
        m.transport.rewrite = { req, res ->
            if (req.pathAndQuery.startsWith("/v1/sync")) {
                HttpResponseData(res.status, res.headers, String(res.body).replace(Regex("\"head_seq\":\\s*\\d+"), "\"head_seq\":${draft.headSeq - 1}").toByteArray())
            } else {
                res
            }
        }
        val r2 = m.sync()
        println("[restore] 宣言より小さい head_seq: ${r2.str()}")
        assertRollback(r2, RestoreRejectReason.OLDER_THAN_DECLARED)
        assertEquals(before, m.snapshot(), "宣言より古い状態では何も変えない")

        // (3) 攻撃が終われば、同じ端末が正しい宣言を受け入れて再同期する(止まったことで壊れていない)
        m.transport.rewrite = null
        val r3 = m.sync()
        println("[restore] 攻撃のあと: ${r3.str()}")
        assertIs<SyncStatus.Idle>(r3.status)
        assertTrue(r3.rewound > 0)
        assertEquals(p.memberItems, m.contents(), "家族: 失われたアイテムが 0 件")
    }

    /**
     * シナリオ 2-c: 宣言の再利用。同じバックアップをもう一度復元して(restore_id が変わる)、前の restore_id の宣言を返す。
     * 実サーバーは新しい restore_id の宣言を 404 で返す(確認待ち)。応答を書き換える模擬が前の宣言を添える。
     */
    @Test
    fun replayedDeclarationOnNewRestoreIdIsRejected() = world { w ->
        val p = prepareWithBackup(w)
        val a = w.admin
        val m = w.member
        val out1 = destroyAndRestore(w, p)
        val draft1 = (runBlocking { a.restoreAdmin().prepare() } as AdminResult.Ok).value
        (runBlocking { a.restoreAdmin().declare(draft1, out1.confirmCode, true) } as? AdminResult.Ok) ?: error("宣言に失敗")
        assertIs<SyncStatus.Idle>(m.sync().status)
        assertIs<SyncStatus.Idle>(m.sync().status)
        val d1 = assertNotNull((runBlocking { m.api.getRestoreDeclaration() } as ApiResult.Ok).value)
        assertEquals(out1.restoreId, d1.restoreId)

        // 同じバックアップをもう一度復元する(別のボリューム。restore_id は変わる)
        w.srv.stopServer()
        val out2 = w.srv.restoreFromBackup(p.backupFile, p.age.identity)
        w.srv.startServer()
        assertTrue(out2.restoreId != out1.restoreId)
        // 実サーバーは新しい restore_id の宣言を持たない: 404 → 確認待ち
        assertNull((runBlocking { m.api.getRestoreDeclaration() } as ApiResult.Ok).value, "新しい restore_id に宣言は無い(404)")
        val rp = m.sync()
        assertEquals(SyncStatus.RestorePending, rp.status, rp.str())
        val before = m.snapshot()

        fun json(restoreId: String) =
            "{\"server_id\":\"${d1.serverId}\",\"restore_id\":\"$restoreId\",\"base_restore_id\":\"${d1.baseRestoreId}\",\"head_seq\":${d1.headSeq}," +
                "\"declared_at\":${d1.declaredAt},\"sig\":\"${Base64.encode(d1.sig)}\"}"
        fun serveDeclaration(body: String) = { req: gkx.sync.HttpRequestData, res: HttpResponseData ->
            if (req.pathAndQuery.startsWith("/v1/restore-declaration")) {
                HttpResponseData(200, mapOf("content-type" to "application/json"), body.toByteArray())
            } else {
                res
            }
        }

        // (a) 前の宣言をそのまま添える → 別の復元のもの
        m.transport.rewrite = serveDeclaration(json(out1.restoreId))
        val ra = m.sync()
        println("[restore] 前の宣言をそのまま添える: ${ra.str()}")
        assertRollback(ra, RestoreRejectReason.RESTORE_ID_MISMATCH)
        assertEquals(before, m.snapshot())

        // (b) 前の宣言の restore_id だけを新しいものに書き換えて添える → 署名が合わない
        m.transport.rewrite = serveDeclaration(json(out2.restoreId))
        val rb = m.sync()
        println("[restore] restore_id を書き換えて添える: ${rb.str()}")
        assertRollback(rb, RestoreRejectReason.BAD_SIGNATURE)
        assertEquals(before, m.snapshot())

        // (c) 攻撃が終われば確認待ちに戻る(宣言が無いのだから)。管理者が新しい宣言をすれば受け入れる
        m.transport.rewrite = null
        assertEquals(SyncStatus.RestorePending, m.sync().status)
        val draft2 = (runBlocking { a.restoreAdmin().prepare() } as AdminResult.Ok).value
        (runBlocking { a.restoreAdmin().declare(draft2, out2.confirmCode, true) } as? AdminResult.Ok) ?: error("2 回目の宣言に失敗")
        val rc = m.sync()
        println("[restore] 2 回目の復元の宣言のあと: ${rc.str()} marked=${m.repo.restoreMarkedItems().size}")
        assertIs<SyncStatus.Idle>(rc.status)
        // 系統が違う(base_restore_id が家族の restore_id ではない)ので、全部を取り直す。データは消えず、現在の版か復元前の版に残る
        for ((id, content) in p.memberItems) {
            val cur = m.repo.list().firstOrNull { it.itemId == id }
            val kept = cur?.content == content ||
                m.repo.restoreMarkedItems().any { it.itemId == id && m.repo.preRestoreVersions(it.vaultId, id).any { v -> v.view.content == content } }
            assertTrue(kept, "アイテム $id の内容がどこにも残っていない")
        }
    }

    /**
     * シナリオ 2-d: 宣言なしの同じ系統での巻き戻し。スナップショットで DB を古いものに差し替え、`mark-restored` をしない。
     * 端末は RollbackSuspected(HEAD_SEQ_REGRESS)で止まり、未送信の変更も送らない。手順書 §5.5 の手当て(mark-restored → 宣言)で復帰できる。
     */
    @Test
    fun rollbackWithoutDeclarationIsRejectedAndMarkRestoredRecovers() = world { w ->
        w.enrollAdmin()
        w.enrollMember()
        val a = w.admin
        val m = w.member
        val a1 = a.repo.create(login("a1"))
        val m1 = m.repo.create(login("m1"))
        assertIs<SyncStatus.Idle>(a.sync().status)
        assertIs<SyncStatus.Idle>(m.sync().status)
        // 古い状態のスナップショット
        w.srv.stopServer()
        w.srv.snapshotDb("snap.db")
        w.srv.startServer()
        // そのあとの変更(両端末が見る)
        val vaultM = m.repo.list().first().vaultId
        m.repo.update(vaultM, m1, login("m1", "pw-m1-after"))
        m.repo.create(login("m2"))
        a.repo.create(login("a2"))
        assertIs<SyncStatus.Idle>(m.sync().status)
        assertIs<SyncStatus.Idle>(a.sync().status)
        assertIs<SyncStatus.Idle>(m.sync().status)
        assertIs<SyncStatus.Idle>(a.sync().status) // 自分の送った変更を取り込んでカーソルを進める(カーソルは自分に見える変更までしか進まない)
        assertTrue(a1.isNotEmpty())
        val mAfter = m.contents()
        // DB を古いものに差し替える(mark-restored しない)
        w.srv.stopServer()
        w.srv.swapDbWithSnapshot("snap.db")
        w.srv.startServer()
        // 家族に未送信の変更がある状態で同期する
        val pendingId = m.repo.create(login("m-pending"))
        val before = m.snapshot()
        val r = m.sync()
        println("[restore] 宣言なしの巻き戻し: ${r.str()} (${(r.status as? SyncStatus.RollbackSuspected)?.reason})")
        assertRollback(r, RestoreRejectReason.HEAD_SEQ_REGRESS)
        assertEquals(before, m.snapshot(), "何も適用・送信しない")
        assertTrue(m.repo.list().any { it.itemId == pendingId && it.isPending })
        val aBefore = a.snapshot()
        assertRollback(a.sync(), RestoreRejectReason.HEAD_SEQ_REGRESS)
        assertEquals(aBefore, a.snapshot())

        // 手当て(ops/recovery-server.md §5.5): サーバーを止めて mark-restored → 管理者が確認コードを見比べて宣言
        w.srv.stopServer()
        val out = w.srv.markRestored()
        w.srv.startServer()
        assertEquals(SyncStatus.RestorePending, m.sync().status)
        val draft = (runBlocking { a.restoreAdmin().prepare() } as AdminResult.Ok).value
        assertEquals(out.confirmCode, draft.confirmCode)
        val declared = (runBlocking { a.restoreAdmin().declare(draft, out.confirmCode, true) } as? AdminResult.Ok)?.value ?: error("宣言に失敗")
        println("[restore] mark-restored → 宣言: A=${declared.sync?.str()}")
        val rm = m.sync()
        println("[restore] 家族の再同期: ${rm.str()}")
        assertIs<SyncStatus.Idle>(rm.status)
        assertEquals(mAfter + m.contents().filterKeys { it !in mAfter }, m.contents(), "家族: 巻き戻しの前に見ていた内容と未送信の変更が残る")
        assertTrue(m.contents().containsKey(pendingId))
        assertServerHas(w, w.memberKit, "M2", m.contents())
    }

    /**
     * シナリオ 3: 家全体の被災。管理者の端末も失い、キット(SK + 復旧コード)で復旧した新しい管理者の端末が宣言して、残った家族の端末が再開する。
     */
    @Test
    fun wholeHouseDisasterAdminRecoversWithKitAndDeclares() = world { w ->
        val p = prepareWithBackup(w)
        val m = w.member
        val out = destroyAndRestore(w, p)
        // 管理者の端末を失う(アプリごと)
        w.discard(w.admin)
        assertEquals(SyncStatus.RestorePending, m.sync().status)

        // キットで復旧(新しいパスワード)。復旧は同期を使わず、復元されて宣言が無い間でも成功する
        val a2 = w.recoverWithKit(w.adminKit, "A2", "新しい-マスターパスワード")
        assertEquals(w.adminPk.toList(), a2.account.trustedAdminSignPk!!.toList(), "信頼の起点はキットの ak")
        val first = a2.sync()
        println("[restore] 復旧した管理者の端末の初回: ${first.str()}")
        assertIs<SyncStatus.Idle>(first.status)
        // バックアップの時点の管理者のアイテムは読める(管理者の端末の中だけにあった復元点より後の分は、端末ごと失われた)
        assertEquals(p.adminBeforeBackup, a2.contents())

        val ra = a2.restoreAdmin()
        val draft = (runBlocking { ra.prepare() } as AdminResult.Ok).value
        assertEquals(out.confirmCode, draft.confirmCode)
        assertEquals(false, draft.loss.sameLineage, "新しい端末の系統は復元後のもの(失われる範囲は出ない)")
        val declared = (runBlocking { ra.declare(draft, out.confirmCode, true) } as? AdminResult.Ok)?.value ?: error("宣言に失敗")
        println("[restore] 復旧した管理者が宣言: ${declared.sync?.str()}")
        assertIs<SyncStatus.Idle>(assertNotNull(declared.sync).status)

        // 残った家族の端末が同期を再開し、復元点より後の自分の版を送り直す
        val rm = m.sync()
        println("[restore] 家族の再同期: ${rm.str()}")
        assertIs<SyncStatus.Idle>(rm.status)
        assertTrue(rm.rewound > 0 && rm.resent > 0)
        assertEquals(0, rm.marked)
        assertEquals(p.memberItems, m.contents(), "家族: 失われたアイテムが 0 件")
        assertServerHas(w, w.memberKit, "M2", p.memberItems)
        println("[restore] 家全体の被災: 復旧 → 宣言 → 家族の再開 OK")
    }
}
