package gkx.sync.interop

import gkx.app.admin.AdminApi
import gkx.app.admin.AdminResult
import gkx.app.admin.DeviceAdmin
import gkx.app.admin.MemberAdmin
import gkx.app.admin.PublicKeyFingerprint
import gkx.app.admin.RosterPublisher
import gkx.app.admin.ServerIdentity
import gkx.app.device.DeviceRequestSigner
import gkx.app.device.RandomNonceSource
import gkx.app.device.restoreGuard
import gkx.app.onboarding.EnrollUseCase
import gkx.app.onboarding.EnrolledAccount
import gkx.app.onboarding.OnboardingApi
import gkx.app.onboarding.OnboardingResult
import gkx.app.onboarding.RecoveryKit
import gkx.app.onboarding.ServerConnection
import gkx.app.onboarding.ServerConnector
import gkx.app.recovery.FamilyRecoveryCompleted
import gkx.app.recovery.FamilyRecoveryNewDevice
import gkx.app.recovery.FamilyRecoverySetup
import gkx.app.recovery.FamilyRecoveryWatch
import gkx.app.recovery.PendingRecoveryStore
import gkx.app.recovery.RecoveryApi
import gkx.app.recovery.RecoveryError
import gkx.app.recovery.RecoveryResult
import gkx.app.recovery.RecoveryStage
import gkx.app.vault.ItemPayloadRebaser
import gkx.app.vault.ItemRepository
import gkx.app.vault.LocalSyncStore
import gkx.app.vault.RestoreResyncPlanner
import gkx.app.vault.UnlockedSession
import gkx.crypto.FamilyShares
import gkx.crypto.Hashes
import gkx.crypto.KdfParams
import gkx.crypto.SealedBox
import gkx.crypto.SystemRandom
import gkx.domain.CollectAbortReason
import gkx.domain.KeyHierarchy
import gkx.domain.LoginItem
import gkx.domain.MemberRole
import gkx.domain.PersonalKeys
import gkx.platform.Clock
import gkx.platform.HttpEngineOptions
import gkx.platform.PinnedTls
import gkx.platform.Sha256
import gkx.platform.SystemClock
import gkx.platform.createHttpClient
import gkx.storage.LocalDb
import gkx.storage.createSqlDriver
import gkx.sync.ApiClient
import gkx.sync.ApiError
import gkx.sync.ApiResult
import gkx.sync.CLIENT_PROTO
import gkx.sync.HttpRequestData
import gkx.sync.HttpResponseData
import gkx.sync.Json
import gkx.sync.KtorTransport
import gkx.sync.RosterSync
import gkx.sync.RosterVerifier
import gkx.sync.SignedCaller
import gkx.sync.SyncEngine
import gkx.sync.SyncStatus
import gkx.sync.Transport
import gkx.sync.obj
import gkx.sync.str
import io.ktor.client.HttpClient
import java.io.File
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue

/**
 * 家族リカバリーの結合検証(T130。Kotlin ↔ Docker の実 gilkaxad。ADR-004 改訂)。
 * 管理者 A・本人 B・承認者 C を実サーバーに導入し、「設定 → 対面の承認 → 48 時間 → 受け取り → 名簿で確かめる → 完了 → 取り消し」と、
 * 停止・無効化された本人の端末からの検知・すり替えられた材料の拒否を通す。48 時間は、テスト用ビルド(ビルドタグ `gkxtest`)の
 * 「時計を進める口」で進める(配布するバイナリには無い)。端末側の署名の時刻も同じだけ進める。
 * Docker / イメージが無い環境では理由を出して Skip する(`make family-recovery-interop-test` が Skip を失敗にする)。
 */
@OptIn(ExperimentalEncodingApi::class)
class FamilyRecoveryInteropTest {
    private val wait = 48L * 3600

    /** サーバーの時計に合わせて進める端末の時計(要求の署名の時刻に使う)。 */
    private class OffsetClock : Clock {
        @Volatile
        var offsetSeconds = 0L
        override fun nowEpochMillis(): Long = SystemClock.nowEpochMillis() + offsetSeconds * 1000
    }

    private class MemStore : PendingRecoveryStore {
        var text: String? = null
        override fun save(text: String) { this.text = text }
        override fun load(): String? = text
        override fun clear() { text = null }
    }

    /** 1 台ぶんの部品(本物の組み立てと同じ部品を、進められる時計で組む)。 */
    private class Dev(val name: String, val account: EnrolledAccount, val keys: MemKeyVault, val clock: OffsetClock, tmp: File, val secretKey: String) : AutoCloseable {
        private val pin = PinnedTls(account.fingerprint, Sha256 { Hashes.sha256(it) })
        private val http: HttpClient = createHttpClient(HttpEngineOptions(tlsHook = pin.hook))
        val transport: Transport = KtorTransport(http, account.serverUrl)
        val signer = DeviceRequestSigner(account.deviceId, keys)
        val db: LocalDb
        val session: UnlockedSession
        val repo: ItemRepository
        val store: LocalSyncStore
        val api: ApiClient
        val engine: SyncEngine
        val rosterSync: RosterSync
        val onboardingApi: OnboardingApi
        val setup: FamilyRecoverySetup
        val watch: FamilyRecoveryWatch
        val adminApi: AdminApi

        init {
            val dir = File(tmp, name).path
            db = LocalDb.open(createSqlDriver(dir, "gk.db"), { v -> "$dir/bak-$v.db" })
            account.restoreLineage?.applyTo(db)
            val hierarchy = KeyHierarchy()
            // 自動ロックは実時間で数える(48 時間を進めてもロックしない)
            session = UnlockedSession(account.memberId, PersonalKeys(account.personalPublicKey.copyOf(), account.personalSecretKey.copyOf()), SystemClock, keys = hierarchy)
            repo = ItemRepository(db, session, SystemClock, hierarchy)
            store = LocalSyncStore(db, account.memberId, SystemClock)
            val adminPk = checkNotNull(account.trustedAdminSignPk)
            val verifier = RosterVerifier { it.verify(account.serverId, adminPk) }
            api = ApiClient(transport, signer, RandomNonceSource(), clock, CLIENT_PROTO, pin::isPinFailure)
            adminApi = AdminApi(transport, signer, RandomNonceSource(), clock, CLIENT_PROTO, pin::isPinFailure)
            engine = SyncEngine(
                api, store, SystemClock, ItemPayloadRebaser(db, session, hierarchy), restoreGuard(account.serverId, adminPk),
                planner = RestoreResyncPlanner(db, session, SystemClock, hierarchy), rosterVerifier = verifier,
            )
            rosterSync = RosterSync(api, store, account.serverId, verifier)
            onboardingApi = OnboardingApi(transport, RandomNonceSource(), clock, CLIENT_PROTO, pin::isPinFailure)
            val caller = SignedCaller(transport, RandomNonceSource(), clock, CLIENT_PROTO, pin::isPinFailure)
            val recoveryApi = RecoveryApi(caller, signer)
            setup = FamilyRecoverySetup(
                recoveryApi, db, session, rosterSync, account.deviceId, account.serverId,
                me = { onboardingApi.me(signer) }, serverAdminIds = { store.members.filter { it.role == "admin" }.map { it.id }.toSet() },
            )
            watch = FamilyRecoveryWatch(
                recoveryApi, account.memberId, account.deviceId, isAdmin = account.adminSignSeed != null,
                displayNames = { db.roster().members.associate { it.memberId to it.displayName } },
            )
        }

        fun sync(): SyncStatus = runBlocking { engine.syncOnce() }.status

        fun connectQrFor(memberId: String): String =
            RecoveryKit(account.serverUrl, account.fingerprint, account.serverId, memberId, "", "", checkNotNull(account.trustedAdminSignPk)).connectQrPayload()

        override fun close() {
            runCatching { db.close() }
            runCatching { http.close() }
        }
    }

    private class World(val srv: DockerServer, val tmp: File) : AutoCloseable {
        val kdf = KdfParams(KdfParams.MIN_OPS_LIMIT, KdfParams.MIN_MEM_LIMIT_BYTES)
        val password = "family-テスト-パスワード"
        val clock = OffsetClock()
        val devs = ArrayList<Dev>()
        lateinit var a: Dev
        lateinit var b: Dev
        lateinit var c: Dev
        private lateinit var memberAdmin: MemberAdmin

        /** 応答を書き換える口(攻撃するサーバーの役)。新しい端末の接続にだけ挟む。 */
        @Volatile
        var rewrite: ((HttpRequestData, HttpResponseData) -> HttpResponseData)? = null

        /** 新しい端末の接続(指紋固定の HTTPS。応答の書き換えを挟める)。 */
        val connector = ServerConnector { url, fp ->
            val pin = PinnedTls(fp, Sha256 { Hashes.sha256(it) })
            val client = createHttpClient(HttpEngineOptions(tlsHook = pin.hook))
            val inner = KtorTransport(client, url)
            val transport = Transport { r -> inner.send(r).let { res -> rewrite?.invoke(r, res) ?: res } }
            val api = OnboardingApi(transport, RandomNonceSource(), clock, CLIENT_PROTO, pin::isPinFailure)
            object : ServerConnection {
                override val api: OnboardingApi = api
                override fun close() = client.close()
            }
        }

        private fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")

        private fun enroll(qr: String, display: String, name: String): Dev {
            val vault = MemKeyVault()
            val enroll = EnrollUseCase(connector, vault, kdfParams = kdf, clock = clock)
            val session = (runBlocking { enroll.connect(qr) } as OnboardingResult.Ok).value
            val reg = try {
                (runBlocking { enroll.register(session, display, "端末$name", password) } as? OnboardingResult.Ok)?.value ?: error("導入に失敗: $name")
            } finally {
                session.close()
            }
            return Dev(name, reg.account, vault, clock, tmp, reg.kit.secretKeyDisplay).also { devs += it }
        }

        /** 管理者 A を導入して最初の名簿を登録し、B と C を招待・承認する(承認のたびに名簿の版が進む)。 */
        fun family() {
            a = enroll("gkx://invite?v=1&u=${enc(srv.url)}&fp=${enc(srv.fingerprint)}&sid=${srv.serverId}&t=${srv.inviteToken}&r=admin", "母", "A")
            assertIs<SyncStatus.Idle>(a.sync())
            val seed = checkNotNull(a.account.adminSignSeed)
            val adminPk = checkNotNull(a.account.trustedAdminSignPk)
            val publisher = RosterPublisher(a.adminApi, a.db, a.rosterSync, a.account.memberId, a.account.personalPublicKey.copyOf(), seed, adminPk, srv.serverId)
            assertIs<AdminResult.Ok<Boolean>>(runBlocking { publisher.publishIfNeeded() })
            memberAdmin = MemberAdmin(a.adminApi, MemberRole.ADMIN, seed, ServerIdentity(a.account.serverUrl, srv.fingerprint, srv.serverId), publisher)
            val joined = listOf("父" to "B", "子" to "C").map { (display, name) ->
                val invite = (runBlocking { memberAdmin.inviteMember() } as AdminResult.Ok).value
                val d = enroll(invite.qr, display, name)
                val approved = runBlocking { memberAdmin.approve(d.account.memberId, PublicKeyFingerprint.display(d.account.memberId, d.account.personalPublicKey)) }
                check(approved is AdminResult.Ok) { "承認に失敗: $approved" }
                d
            }
            b = joined[0]
            c = joined[1]
            for (d in devs) assertIs<SyncStatus.Idle>(d.sync(), "初回の同期: ${d.name}")
        }

        /** サーバーの時計と端末の時計を同じだけ進める(テスト用ビルドの口。認証なし)。 */
        fun advance(seconds: Long) {
            val res = runBlocking {
                a.transport.send(
                    HttpRequestData("POST", "/v1/test/advance-clock", mapOf("X-GK-Proto" to CLIENT_PROTO.toString(), "Content-Type" to "application/json"), "{\"seconds\":$seconds}".toByteArray()),
                )
            }
            check(res.status == 200) { "時計を進められない(${res.status}): ${res.body.decodeToString()}。イメージがテスト用ビルド(gkxtest)か確かめる" }
            clock.offsetSeconds += seconds
        }

        fun newDevice(): FamilyRecoveryNewDevice = FamilyRecoveryNewDevice(connector, MemKeyVault(), MemStore(), SystemRandom, kdf, clock)

        fun newDeviceWith(keys: MemKeyVault): FamilyRecoveryNewDevice = FamilyRecoveryNewDevice(connector, keys, MemStore(), SystemRandom, kdf, clock)

        fun adopt(done: FamilyRecoveryCompleted, keys: MemKeyVault, name: String): Dev =
            Dev(name, done.account, keys, clock, tmp, done.kit.secretKeyDisplay).also { devs += it }

        override fun close() {
            devs.reversed().forEach { runCatching { it.close() } }
            srv.close()
            tmp.deleteRecursively()
        }
    }

    private fun world(body: (World) -> Unit) {
        val skip = DockerServer.unavailableReason(DockerServer.TEST_CLOCK_IMAGE_ENV)
        assumeTrue("家族リカバリーの結合を Skip: $skip", skip == null)
        val tmp = File.createTempFile("gkx-family-interop", "").also { it.delete(); it.mkdirs() }
        val w = World(DockerServer.createWithTestClock(), tmp)
        try {
            w.srv.start()
            println("[family] gilkaxad(テスト用ビルド)起動: server_id=${w.srv.serverId}")
            w.family()
            body(w)
        } finally {
            w.close()
        }
    }

    private fun <T> RecoveryResult<T>.ok(): T = assertIs<RecoveryResult.Ok<T>>(this, toString()).value
    private fun <T> RecoveryResult<T>.err(): RecoveryError = assertIs<RecoveryResult.Err>(this, toString()).error
    private fun <T> go(block: suspend () -> T): T = runBlocking { block() }

    /** B が C を承認者に設定し、新しい端末が QR を出し、C が照合して承認する。 */
    private fun World.configureAndApprove(n: FamilyRecoveryNewDevice): String {
        val overview = go { b.setup.configure(c.account.memberId, b.secretKey, password) }.ok()
        assertEquals(c.account.memberId to "子", overview.approverMemberId to overview.approverDisplayName)
        val ticket = n.begin(a.connectQrFor(b.account.memberId)).ok()
        val preview = go { c.setup.previewApproval(ticket.recoveryQr) }.ok()
        assertEquals("父", preview.memberDisplayName)
        assertEquals(ticket.words, preview.words, "2 台の照合の文字列が一致する")
        go { c.setup.approve(ticket.recoveryQr) }.ok()
        return ticket.requestId
    }

    @Test
    fun approvalAndFortyEightHoursRecoverTheAccountOnARealServerAndTheOwnerCanUndo() = world { w ->
        val (a, b, c) = Triple(w.a, w.b, w.c)
        val item = b.repo.create(LoginItem("銀行", "chichi", "s3cret", "https://bank.example/", ""))
        assertIs<SyncStatus.Idle>(b.sync())
        val before = (go { b.onboardingApi.me(b.signer) } as ApiResult.Ok).value

        // 管理者には注意の印。パスワードが違えば設定できない(サーバーへ送る前に端末で分かる)
        val candidates = go { b.setup.overview() }.ok().candidates.associate { it.memberId to it.isServerAdmin }
        assertEquals(mapOf(a.account.memberId to true, c.account.memberId to false), candidates)
        assertEquals(RecoveryError.WrongCredentials, go { b.setup.configure(c.account.memberId, b.secretKey, "違うパスワード") }.err())

        val keys = MemKeyVault()
        val n = w.newDeviceWith(keys)
        val requestId = w.configureAndApprove(n)
        // 同じ本人への要求は同時に 1 件。承認者でない人は始められない
        val other = w.newDevice().begin(a.connectQrFor(b.account.memberId)).ok()
        assertEquals(RecoveryError.RequestExists, go { c.setup.approve(other.recoveryQr) }.err())
        assertEquals(RecoveryError.NotApprover, go { a.setup.previewApproval(other.recoveryQr) }.err())

        // 本人・家族・承認者に見える
        val alert = assertNotNull(go { b.watch.status() }.ok().alert)
        assertEquals(requestId to RecoveryStage.WAITING, alert.requestId to alert.stage)
        assertTrue(alert.secondsUntilAvailable in (wait - 120)..wait, "残り時間はサーバーの時計から: ${alert.secondsUntilAvailable}")
        assertEquals(listOf(b.account.memberId), go { a.watch.status() }.ok().family.map { it.memberId })
        assertEquals(requestId, go { c.watch.status() }.ok().approved.single().requestId)

        // 48 時間より前は受け取れない
        w.advance(wait - 600)
        assertEquals(RecoveryError.NotAvailableYet, go { n.finish("新しいパスワード-1", "新しい端末") }.err())
        w.advance(600)
        assertEquals(RecoveryStage.READY, go { b.watch.status() }.ok().alert?.stage)

        // 48 時間後: 個人秘密鍵を取り戻し、新しい端末・新しい資格情報で登録される
        val done = go { n.finish("新しいパスワード-1", "新しい端末") }.ok()
        assertContentEquals(b.account.personalSecretKey, done.account.personalSecretKey, "同じ個人秘密鍵")
        assertEquals(b.account.memberId, done.kit.accountId)
        assertTrue(done.kit.secretKeyDisplay != b.secretKey && done.kit.recoveryCodeDisplay.isNotEmpty(), "新しい SK と新しい復旧コード")
        val nd = w.adopt(done, keys, "N")
        assertIs<SyncStatus.Idle>(nd.sync())
        assertEquals("s3cret", (nd.repo.list().single { it.itemId == item }.content as LoginItem).password, "個人の保管庫を開ける")
        val after = (go { nd.onboardingApi.me(nd.signer) } as ApiResult.Ok).value
        assertTrue(!after.kdfSalt.contentEquals(before.kdfSalt), "資格情報が置き換わった")
        assertNull(go { nd.setup.overview() }.ok().approverMemberId, "完了すると設定は消える")

        // 復旧の前から有った端末は、前のパスワードで取り消せる。復旧で登録された端末からは取り消せない
        val undo = assertNotNull(go { b.watch.status() }.ok().undo)
        assertEquals(requestId, undo.requestId)
        assertEquals(RecoveryError.UndoNotAvailable, go { nd.watch.undo(done.kit.secretKeyDisplay, "新しいパスワード-1") }.err())
        assertEquals(RecoveryError.WrongCredentials, go { b.watch.undo(b.secretKey, "違うパスワード") }.err())
        go { b.watch.undo(b.secretKey, w.password) }.ok()
        assertNull(go { b.watch.status() }.ok().undo)
        val restored = (go { b.onboardingApi.me(b.signer) } as ApiResult.Ok).value
        assertContentEquals(before.kdfSalt, restored.kdfSalt, "資格情報が復旧の前に戻った")
        assertContentEquals(before.eWrapPersonalSk, restored.eWrapPersonalSk)
        assertEquals(ApiError.Unauthorized("device_revoked"), (go { nd.onboardingApi.me(nd.signer) } as ApiResult.Failure).error, "復旧で登録された端末は無効")
    }

    @Test
    fun cancelStopsTheHandoverAndARevokedOwnerDeviceCanStillCancel() = world { w ->
        val (a, b, c) = Triple(w.a, w.b, w.c)
        // 1) 本人が止める → 48 時間後も受け取れない。断片を渡す前の停止では設定が残る
        val n1 = w.newDevice()
        val first = w.configureAndApprove(n1)
        go { b.watch.cancel(first) }.ok()
        go { b.watch.cancel(first) }.ok() // 冪等
        w.advance(wait + 60)
        assertEquals(RecoveryError.NotAvailableYet, go { n1.finish("新しいパスワード-2", "新しい端末") }.err())
        val s = go { b.watch.status() }.ok()
        assertNull(s.alert)
        assertEquals(RecoveryStage.CANCELLED, s.incoming.single { it.requestId == first }.stage)
        assertNotNull(go { b.setup.overview() }.ok().approverMemberId)

        // 2) 相手が先に本人の端末を無効にさせてから要求を始めても、その端末で気づいて止められる
        assertIs<AdminResult.Ok<*>>(go { DeviceAdmin(a.adminApi, MemberRole.ADMIN).revoke(b.account.deviceId) })
        assertEquals(RecoveryError.DeviceRevoked, go { b.watch.status() }.err(), "見張る要求が無ければ、ほかの口と同じ 401")
        val n2 = w.newDevice()
        val ticket = n2.begin(a.connectQrFor(b.account.memberId)).ok()
        go { c.setup.approve(ticket.recoveryQr) }.ok()
        val seen = go { b.watch.status() }.ok()
        assertEquals(ticket.requestId, seen.alert?.requestId)
        assertTrue(seen.approved.isEmpty() && seen.family.isEmpty() && seen.undo == null)
        assertEquals(ApiError.Unauthorized("device_revoked"), (go { b.onboardingApi.me(b.signer) } as ApiResult.Failure).error, "ほかの口は使えないまま")
        go { b.watch.cancel(ticket.requestId) }.ok()
        assertEquals(RecoveryError.DeviceRevoked, go { b.watch.status() }.err(), "進行中の要求が無くなれば 401 に戻る")
        w.advance(wait + 60)
        assertEquals(RecoveryError.NotAvailableYet, go { n2.finish("新しいパスワード-2", "新しい端末") }.err())
    }

    @Test
    fun substitutedMaterialIsRejectedByTheRosterCheckAndNothingIsCompleted() = world { w ->
        val (b, c) = w.b to w.c
        val before = (go { b.onboardingApi.me(b.signer) } as ApiResult.Ok).value
        val n = w.newDevice()
        val requestId = w.configureAndApprove(n)
        w.advance(wait)

        // サーバーが、承認者の包みを「攻撃者の鍵で作った包み」にすり替え、承認者の公開鍵も攻撃者のものと申告する
        val attacker = SealedBox.generate()
        w.rewrite = { req, res ->
            if (res.status != 200 || !req.pathAndQuery.endsWith("/collect")) res
            else {
                val o = Json.parse(res.body.decodeToString()).obj("collect")
                val epk = Base64.decode(o.str("ephemeral_pk"))
                val forged = checkNotNull(FamilyShares.wrapHandoff(ByteArray(32) { 7 }, b.account.memberId, requestId, epk, attacker.secretKey, SystemRandom))
                check("\"approver_personal_pk\":\"${o.str("approver_personal_pk")}\"" in res.body.decodeToString()) { "申告の項目を書き換えられない" }
                val text = res.body.decodeToString()
                    .replace(o.str("handoff_share"), Base64.encode(forged))
                    // 名簿の中にも同じ公開鍵があるので、申告の項目だけを書き換える(名簿は本物のまま)
                    .replace("\"approver_personal_pk\":\"${o.str("approver_personal_pk")}\"", "\"approver_personal_pk\":\"${Base64.encode(attacker.publicKey)}\"")
                HttpResponseData(200, res.headers, text.toByteArray())
            }
        }
        assertEquals(RecoveryError.MaterialRejected(CollectAbortReason.HANDOFF_SENDER_MISMATCH), go { n.finish("新しいパスワード-3", "新しい端末") }.err())

        // 名簿を返さない応答でも完了しない
        w.rewrite = { req, res ->
            if (res.status != 200 || !req.pathAndQuery.endsWith("/collect")) res
            else {
                val text = res.body.decodeToString()
                val i = text.indexOf("\"roster\":")
                check(i > 0) { "collect の応答に roster が無い" }
                // キー名を変えて「名簿の無い」応答にする
                HttpResponseData(200, res.headers, text.replaceFirst("\"roster\":", "\"roster_x\":").toByteArray())
            }
        }
        assertEquals(RecoveryError.MaterialRejected(CollectAbortReason.ROSTER_MISSING), go { n.finish("新しいパスワード-3", "新しい端末") }.err())

        w.rewrite = null
        val after = (go { b.onboardingApi.me(b.signer) } as ApiResult.Ok).value
        assertContentEquals(before.kdfSalt, after.kdfSalt, "資格情報は変わっていない")
        val status = go { b.watch.status() }.ok()
        assertNull(status.undo, "完了していない")
        // 断片は渡った。本人が止めると、設定も消える(同じ RS のまま次の要求を始めさせない)
        assertEquals(RecoveryStage.COLLECTED, status.alert?.stage)
        go { b.watch.cancel(requestId) }.ok()
        assertTrue(go { b.watch.status() }.ok().incoming.single().configLost)
        assertNull(go { b.setup.overview() }.ok().approverMemberId)
        assertTrue(go { c.setup.overview() }.ok().approverFor.isEmpty())
    }
}
