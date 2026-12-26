package gkx.sync.interop

import gkx.app.admin.AdminApi
import gkx.app.admin.AdminResult
import gkx.app.admin.MemberAdmin
import gkx.app.admin.RosterPublisher
import gkx.app.admin.ServerIdentity
import gkx.app.device.DeviceKeyVault
import gkx.app.device.DeviceRequestSigner
import gkx.app.device.RandomNonceSource
import gkx.app.device.restoreGuard
import gkx.app.onboarding.DeviceEnrollUseCase
import gkx.app.onboarding.EnrollRegistration
import gkx.app.onboarding.EnrollUseCase
import gkx.app.onboarding.EnrolledAccount
import gkx.app.onboarding.OnboardingResult
import gkx.app.onboarding.PinnedServerConnector
import gkx.app.onboarding.RecoveryKit
import gkx.app.vault.ItemPayloadRebaser
import gkx.app.vault.ItemRepository
import gkx.app.vault.LocalSyncStore
import gkx.app.vault.RestoreResyncPlanner
import gkx.app.vault.SharingError
import gkx.app.vault.SharingResult
import gkx.app.vault.UnlockedSession
import gkx.app.vault.VaultSharing
import gkx.domain.MemberRole
import gkx.domain.VaultRole
import gkx.sync.ApiError
import gkx.sync.ApiResult
import gkx.sync.ResealPlanner
import gkx.sync.RosterSync
import gkx.sync.RosterVerifier
import gkx.crypto.Hashes
import gkx.crypto.KdfParams
import gkx.crypto.Signer
import gkx.domain.KeyHierarchy
import gkx.domain.LoginItem
import gkx.domain.PersonalKeys
import gkx.domain.SecureNoteItem
import gkx.platform.HttpEngineOptions
import gkx.platform.PinnedTls
import gkx.platform.Sha256
import gkx.platform.SystemClock
import gkx.platform.createHttpClient
import gkx.storage.LocalDb
import gkx.storage.createSqlDriver
import gkx.sync.ApiClient
import gkx.sync.CLIENT_PROTO
import gkx.sync.KtorTransport
import gkx.sync.SyncEngine
import gkx.sync.SyncReport
import gkx.sync.SyncStatus
import io.ktor.client.HttpClient
import java.io.File
import java.net.URLEncoder
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue

/**
 * Docker の実サーバー(gilkaxad)に対する Kotlin クライアントの結合シナリオ(T39)。
 * `PinnedTls` で SPKI 指紋を固定した本物の HTTPS で、導入(admin)→ アイテム作成 → 同期 → 別端末として新端末登録 → 同期で同じ内容 →
 * 競合(409)→ 履歴 → 削除 を順に通す。Docker / イメージが無い環境(CI の macOS ジョブなど)では理由を出して Skip する。
 * `make interop-test` が GKX_INTEROP_IMAGE(サーバーのイメージ)を渡す。
 */
class RealServerInteropTest {
    /** 方針上の下限(`KdfParams.isAcceptable` を通る最小)。既定の 256 MiB より速い。 */
    private val kdf = KdfParams(KdfParams.MIN_OPS_LIMIT, KdfParams.MIN_MEM_LIMIT_BYTES)
    private val password = "interop-テスト-パスワード"
    private var server: DockerServer? = null
    private val closers = ArrayList<() -> Unit>()
    private val tmp = File.createTempFile("gkx-interop", "").also { it.delete(); it.mkdirs() }

    @AfterTest
    fun cleanup() {
        closers.reversed().forEach { runCatching { it() } }
        server?.close()
        tmp.deleteRecursively()
    }

    /** 端末鍵の保管(メモリ。本番は Secure Enclave)。署名は [DeviceRequestSigner] 経由で実際のリクエスト署名に使われる。 */
    private class MemVault : DeviceKeyVault {
        private val keys = HashMap<String, gkx.crypto.SignKeyPair>()
        override fun createKey(deviceId: String): ByteArray = Signer.generate().also { keys[deviceId] = it }.publicKey
        override fun contains(deviceId: String) = deviceId in keys
        override fun sign(deviceId: String, message: ByteArray): ByteArray = Signer.sign(message, checkNotNull(keys[deviceId]).secretKey)
        override fun remove(deviceId: String) { keys.remove(deviceId) }
    }

    /** 1 台ぶんの部品(ローカル DB・解除済みセッション・リポジトリ・同期エンジン)。接続は指紋固定の HTTPS。 */
    private inner class Client(val name: String, val account: EnrolledAccount, vault: DeviceKeyVault, adminPk: ByteArray) {
        val db: LocalDb
        val repo: ItemRepository
        val engine: SyncEngine
        val http: HttpClient
        val api: ApiClient
        val sharing: VaultSharing
        val admin: MemberAdmin?

        init {
            val dir = File(tmp, name).path
            db = LocalDb.open(createSqlDriver(dir, "gk.db"), { v -> "$dir/bak-$v.db" })
            closers += { db.close() }
            account.restoreLineage?.applyTo(db)
            val keys = KeyHierarchy()
            val session = UnlockedSession(account.memberId, PersonalKeys(account.personalPublicKey.copyOf(), account.personalSecretKey.copyOf()), SystemClock, keys = keys)
            repo = ItemRepository(db, session, SystemClock, keys)
            val pin = PinnedTls(account.fingerprint, Sha256 { Hashes.sha256(it) })
            http = createHttpClient(HttpEngineOptions(tlsHook = pin.hook))
            closers += { http.close() }
            val transport = KtorTransport(http, account.serverUrl)
            val signer = DeviceRequestSigner(account.deviceId, vault)
            api = ApiClient(transport, signer, RandomNonceSource(), SystemClock, CLIENT_PROTO, pin::isPinFailure)
            val store = LocalSyncStore(db, account.memberId, SystemClock, onVaultDropped = { session.forgetVault(it) })
            val rosterVerifier = RosterVerifier { it.verify(account.serverId, adminPk) }
            engine = SyncEngine(
                api, store, SystemClock, ItemPayloadRebaser(db, session, keys),
                restoreGuard(account.serverId, adminPk), planner = RestoreResyncPlanner(db, session, SystemClock, keys),
                rosterVerifier = rosterVerifier, resealPlanner = ResealPlanner { repo.planReseals() },
            )
            val rosterSync = RosterSync(api, store, account.serverId, rosterVerifier)
            sharing = VaultSharing(db, session, api, rosterSync, keys)
            admin = account.adminSignSeed?.let { seed ->
                val adminApi = AdminApi(transport, signer, RandomNonceSource(), SystemClock, CLIENT_PROTO, pin::isPinFailure)
                val publisher = RosterPublisher(adminApi, db, rosterSync, account.memberId, account.personalPublicKey.copyOf(), seed, adminPk, account.serverId)
                MemberAdmin(adminApi, MemberRole.ADMIN, seed, ServerIdentity(account.serverUrl, account.fingerprint, account.serverId), publisher)
            }
        }

        fun sync(): SyncReport = runBlocking { engine.syncOnce() }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    @Test
    fun enrollSyncNewDeviceConflictHistoryAgainstRealGilkaxad() {
        val skip = DockerServer.unavailableReason()
        assumeTrue("実サーバーとの結合を Skip: $skip", skip == null)
        val srv = DockerServer.create().also { server = it }
        srv.start()
        println("[interop] gilkaxad 起動: url=${srv.url} server_id=${srv.serverId} fp=${srv.fingerprint}")

        // ---- 1. 導入(初代管理者)。QR は招待トークンの差し替え後の値で組み立てる ----
        val vaultA = MemVault()
        val qr = "gkx://invite?v=1&u=${enc(srv.url)}&fp=${enc(srv.fingerprint)}&sid=${srv.serverId}&t=${srv.inviteToken}&r=admin"
        val enroll = EnrollUseCase(PinnedServerConnector(), vaultA, kdfParams = kdf)
        val session = (runBlocking { enroll.connect(qr) } as OnboardingResult.Ok).value
        val reg: EnrollRegistration = try {
            val r = runBlocking { enroll.register(session, "管理者", "端末A", password) }
            (r as? OnboardingResult.Ok)?.value ?: error("導入に失敗: $r")
        } finally {
            session.close()
        }
        assertEquals("active", reg.account.status)
        val adminPk = checkNotNull(reg.account.trustedAdminSignPk)
        val vaultId = checkNotNull(reg.account.personalVaultId)
        println("[interop] 導入: member=${reg.account.memberId} role=${reg.account.role} personal_vault=$vaultId")
        val a = Client("A", reg.account, vaultA, adminPk)

        // ---- 2. 初回同期で個人保管庫・鍵の封筒を取り込む → アイテムの作成 → 同期(push) ----
        val r0 = a.sync()
        println("[interop] A 初回の取り込み: status=${r0.status} pulled=${r0.pulled}")
        assertIs<SyncStatus.Idle>(r0.status)
        assertEquals(listOf(vaultId), a.db.listVaults().map { it.id })
        val login = a.repo.create(LoginItem("銀行", "taro", "pw-1", "https://bank.example/", "メモ"))
        val note = a.repo.create(SecureNoteItem("暗証メモ", "本文"))
        val r1 = a.sync()
        println("[interop] A 初回同期: status=${r1.status} pulled=${r1.pulled} pushed=${r1.pushed}")
        assertIs<SyncStatus.Idle>(r1.status)
        assertEquals(2, r1.pushed)
        assertTrue(a.repo.list().all { it.isPending.not() }, "送信後は確定版")

        // ---- 3. 別端末として新端末登録 → 同期で同じ内容 ----
        val kit: RecoveryKit = reg.kit
        val info = checkNotNull(RecoveryKit.parseConnectQr(kit.connectQrPayload()))
        val vaultB = MemVault()
        val enrolledB = (runBlocking { DeviceEnrollUseCase(PinnedServerConnector(), vaultB).enroll(info, kit.secretKeyDisplay, password, "端末B") }
            as? OnboardingResult.Ok)?.value ?: error("新端末登録に失敗")
        assertEquals(reg.account.memberId, enrolledB.memberId)
        assertTrue(enrolledB.deviceId != reg.account.deviceId, "別の端末 ID")
        assertContentEquals(reg.account.personalPublicKey, enrolledB.personalPublicKey, "E_wrap から同じ個人鍵を復元")
        val b = Client("B", enrolledB, vaultB, adminPk)
        val rb = b.sync()
        println("[interop] B 同期: status=${rb.status} pulled=${rb.pulled}")
        assertIs<SyncStatus.Idle>(rb.status)
        val listB = b.repo.list(vaultId).associateBy { it.itemId }
        assertEquals(setOf(login, note), listB.keys)
        assertEquals(LoginItem("銀行", "taro", "pw-1", "https://bank.example/", "メモ"), listB.getValue(login).content)
        assertEquals(SecureNoteItem("暗証メモ", "本文"), listB.getValue(note).content)

        // ---- 4. 競合(409): 両端末が同じ版から別々に編集。B が先に送り、A の送信は 409 → LWW で再投稿 ----
        a.repo.update(vaultId, login, LoginItem("銀行", "taro", "pw-from-A", "https://bank.example/", "A の編集"))
        b.repo.update(vaultId, login, LoginItem("銀行", "taro", "pw-from-B", "https://bank.example/", "B の編集"))
        val rbPush = b.sync()
        assertEquals(1, rbPush.pushed)
        assertEquals(0, rbPush.conflictsResolved, "先に送った B は競合しない")
        val raPush = a.sync()
        println("[interop] A 競合同期: status=${raPush.status} pushed=${raPush.pushed} conflictsResolved=${raPush.conflictsResolved}")
        assertEquals(1, raPush.conflictsResolved, "実サーバーが 409 を返し、A は最新を取り込んで再投稿した")
        assertEquals(1, raPush.pushed)
        assertIs<SyncStatus.Idle>(raPush.status)
        b.sync()
        val finalB = assertNotNull(b.repo.get(vaultId, login))
        assertEquals(3L, finalB.version)
        assertEquals("pw-from-A", (finalB.content as LoginItem).password, "最後に書いた A が勝つ(LWW)")

        // ---- 5. 履歴(新しい版が先頭)。両端末で同じ ----
        for (c in listOf(a, b)) {
            val h = c.repo.history(vaultId, login)
            assertEquals(listOf(3L, 2L, 1L), h.map { it.version }, "${c.name}: 版の並び")
            assertEquals(listOf("pw-from-A", "pw-from-B", "pw-1"), h.map { (it.content as LoginItem).password }, "${c.name}: 各版の内容")
            assertTrue(h.none { it.isPending || it.failure != null })
        }

        // ---- 6. 削除(tombstone)が他端末に届き、履歴には残る ----
        b.repo.delete(vaultId, note)
        assertEquals(1, b.sync().pushed)
        a.sync()
        assertEquals(setOf(login), a.repo.list(vaultId).map { it.itemId }.toSet())
        assertTrue(a.repo.history(vaultId, note).first().deleted)
        println("[interop] シナリオ完了")
    }

    private fun <T> SharingResult<T>.ok(): T = (this as? SharingResult.Ok)?.value ?: error("共有の操作に失敗: $this")
    private fun <T> AdminResult<T>.ok(): T = (this as? AdminResult.Ok)?.value ?: error("管理の操作に失敗: $this")
    private fun <T> ApiResult<T>.error(): ApiError = (this as? ApiResult.Failure)?.error ?: error("失敗するはずの要求が通った: $this")

    /**
     * 共有の保管庫(ADR-020。規約バージョン 2)を実サーバーで通す: 名簿の登録 → 招待と承認(名簿つき)→ 共有の保管庫の作成 →
     * メンバーの追加(見るだけ)→ 追加した人は開ける・追加していない人は開けない・見るだけは変更できない → 除外と鍵の作り直し →
     * 封じ直し → 古い世代の書き込みは 409 → 自分から抜ける → 持ち主が作り直す。
     */
    @Test
    fun sharedVaultRosterRotationAgainstRealGilkaxad() {
        val skip = DockerServer.unavailableReason()
        assumeTrue("実サーバーとの結合を Skip: $skip", skip == null)
        val srv = DockerServer.create().also { server = it }
        srv.start()

        // ---- 1. 管理者 A の導入と、最初の名簿(自分だけ)の登録 ----
        val vaultA = MemVault()
        val adminQr = "gkx://invite?v=1&u=${enc(srv.url)}&fp=${enc(srv.fingerprint)}&sid=${srv.serverId}&t=${srv.inviteToken}&r=admin"
        fun enroll(qr: String, vault: DeviceKeyVault, name: String): EnrolledAccount {
            val uc = EnrollUseCase(PinnedServerConnector(), vault, kdfParams = kdf)
            val session = (runBlocking { uc.connect(qr) } as? OnboardingResult.Ok)?.value ?: error("接続に失敗: $name")
            try {
                val r = runBlocking { uc.register(session, name, "端末-$name", password) }
                return (r as? OnboardingResult.Ok)?.value?.account ?: error("導入に失敗: $r")
            } finally {
                session.close()
            }
        }
        val accountA = enroll(adminQr, vaultA, "管理者")
        val adminPk = checkNotNull(accountA.trustedAdminSignPk)
        val a = Client("SA", accountA, vaultA, adminPk)
        val admin = checkNotNull(a.admin)
        assertIs<SyncStatus.Idle>(a.sync().status)
        assertEquals(true, runBlocking { admin.publishRosterIfNeeded() }.ok(), "管理者 1 人の名簿を登録する")
        assertEquals(false, runBlocking { admin.publishRosterIfNeeded() }.ok(), "変わっていなければ登録しない")
        assertEquals(1, a.db.roster().version)

        // ---- 2. メンバー B・C の招待と承認(承認のたびに名簿の版が進む) ----
        fun join(name: String): Client {
            val invite = runBlocking { admin.inviteMember() }.ok()
            val vault = MemVault()
            val account = enroll(invite.qr, vault, name)
            assertEquals("pending", account.status)
            val pending = runBlocking { admin.pendingMembers() }.ok().single()
            assertEquals(account.memberId, pending.member.id)
            runBlocking { admin.approve(pending.member.id, pending.fingerprintWords.joinToString(" ")) }.ok()
            return Client("S$name", account, vault, adminPk).also { assertIs<SyncStatus.Idle>(it.sync().status, "$name の初回同期") }
        }
        val b = join("B")
        val c = join("C")
        assertIs<SyncStatus.Idle>(b.sync().status)
        for (x in listOf(a, b, c)) {
            assertEquals(3, x.db.roster().version, "${x.name}: 名簿の版")
            assertEquals(3, x.db.roster().members.count { it.status == "active" }, "${x.name}: 名簿の人数")
        }
        println("[interop] 名簿 v3(3 人)を全端末が検証して保存")

        // ---- 3. 共有の保管庫の作成 → アイテム → B を「見るだけ」で追加 ----
        val shared = runBlocking { a.sharing.createSharedVault("家計") }.ok()
        val item = a.repo.create(LoginItem("銀行", "taro", "pw-1", "https://bank.example/", ""), shared)
        assertIs<SyncStatus.Idle>(a.sync().status)
        runBlocking { a.sharing.addMember(shared, b.account.memberId, VaultRole.VIEWER) }.ok()
        assertIs<SyncStatus.Idle>(a.sync().status)

        // 追加した B は開ける(足される前のアイテムも届く)
        assertIs<SyncStatus.Idle>(b.sync().status)
        val seenByB = b.sharing.vault(shared) ?: error("B に保管庫が届いていない")
        assertEquals("家計", seenByB.name)
        assertEquals(false, seenByB.canEdit)
        assertEquals("pw-1", (assertNotNull(b.repo.get(shared, item)).content as LoginItem).password)

        // 見るだけの B は変更できない(端末の検査を通さず、サーバーに直接送っても 403)
        val blob = a.db.latestItemVersion(shared, item)!!.blob
        assertEquals(ApiError.Forbidden("viewer_cannot_write"), runBlocking { b.api.putItem(shared, item, 1, blob, 1) }.error())
        assertEquals(ApiError.Forbidden("not_owner"), runBlocking { b.api.putVaultMember(shared, c.account.memberId, "viewer", emptyList()) }.error())

        // 追加していない C には届かず、サーバーも渡さない
        assertIs<SyncStatus.Idle>(c.sync().status)
        assertTrue(c.db.listVaults().none { it.id == shared }, "C には保管庫が届かない")
        assertTrue(c.db.listKeyWraps(shared, c.account.memberId).isEmpty())
        assertEquals(ApiError.Forbidden("not_member"), runBlocking { c.api.listVaultItems(shared, null, 10) }.error())
        assertEquals(ApiError.Forbidden("not_member"), runBlocking { c.api.putItem(shared, item, 1, blob, 1) }.error())
        println("[interop] 追加した B は開ける / 追加していない C は開けない / 見るだけの B は変更できない")

        // ---- 4. B を外す: 鍵の作り直し(世代 2)→ 封じ直し。外れた端末は保管庫を消す ----
        runBlocking { a.sharing.removeMember(shared, b.account.memberId) }.ok()
        assertEquals(2, a.db.getVault(shared)!!.keyGeneration)
        val reseal = a.sync()
        assertIs<SyncStatus.Idle>(reseal.status)
        assertEquals(1, reseal.pushed, "封じ直しを 1 件送る")
        val history = a.repo.history(shared, item)
        assertEquals(listOf(2L, 1L), history.map { it.version })
        assertEquals(listOf(true, false), history.map { it.resealed })
        assertEquals(2, a.db.latestItemVersion(shared, item)!!.keyGeneration)
        // 古い世代の鍵での書き込みは 409(世代を添えて返る)
        val stale = runBlocking { a.api.putItem(shared, "0aaaaaaa-0000-4000-8000-000000000001", 0, blob, 1) }.error()
        assertEquals(ApiError.StaleKeyGeneration(2), stale)
        b.sync()
        assertTrue(b.db.listVaults().none { it.id == shared }, "外れた B の端末は保管庫を消す")
        assertEquals(SharingError.VaultNotFound, (runBlocking { b.sharing.addMember(shared, c.account.memberId, VaultRole.VIEWER) } as SharingResult.Err).error)

        // ---- 5. C を「編集できる」で追加: 今の世代で開けて、編集が A に届く ----
        runBlocking { a.sharing.addMember(shared, c.account.memberId, VaultRole.EDITOR) }.ok()
        assertIs<SyncStatus.Idle>(c.sync().status)
        assertEquals("pw-1", (assertNotNull(c.repo.get(shared, item)).content as LoginItem).password)
        c.repo.update(shared, item, LoginItem("銀行", "taro", "pw-from-C", "https://bank.example/", ""))
        assertIs<SyncStatus.Idle>(c.sync().status)
        assertIs<SyncStatus.Idle>(a.sync().status)
        assertEquals("pw-from-C", (assertNotNull(a.repo.get(shared, item)).content as LoginItem).password)

        // ---- 6. C が自分から抜ける → 持ち主の端末が作り直す(世代 3) ----
        runBlocking { c.sharing.leave(shared) }.ok()
        assertIs<SyncStatus.Idle>(a.sync().status)
        assertTrue(a.db.getVault(shared)!!.rotationPending, "作り直し待ちが持ち主に届く")
        assertEquals(1, runBlocking { a.sharing.rotatePending() })
        assertIs<SyncStatus.Idle>(a.sync().status)
        val last = a.db.getVault(shared)!!
        assertEquals(3L to false, last.keyGeneration to last.rotationPending)
        assertEquals("pw-from-C", (assertNotNull(a.repo.get(shared, item)).content as LoginItem).password)
        assertEquals(3, a.db.latestItemVersion(shared, item)!!.keyGeneration)
        println("[interop] 共有のシナリオ完了(世代 3)")
    }
}
