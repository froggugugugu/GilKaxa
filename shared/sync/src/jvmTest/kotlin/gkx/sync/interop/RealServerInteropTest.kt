package gkx.sync.interop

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
import gkx.app.vault.UnlockedSession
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
            val api = ApiClient(
                KtorTransport(http, account.serverUrl), DeviceRequestSigner(account.deviceId, vault), RandomNonceSource(), SystemClock,
                CLIENT_PROTO, pin::isPinFailure,
            )
            engine = SyncEngine(
                api, LocalSyncStore(db, account.memberId, SystemClock), SystemClock, ItemPayloadRebaser(db, session, keys),
                restoreGuard(account.serverId, adminPk), planner = RestoreResyncPlanner(db, session, SystemClock, keys),
            )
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
}
