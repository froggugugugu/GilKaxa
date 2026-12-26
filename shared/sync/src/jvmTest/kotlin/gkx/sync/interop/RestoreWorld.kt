package gkx.sync.interop

import gkx.app.admin.AdminApi
import gkx.app.admin.AdminResult
import gkx.app.admin.MemberAdmin
import gkx.app.admin.PublicKeyFingerprint
import gkx.app.admin.RestoreAdmin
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
import gkx.app.onboarding.RecoverUseCase
import gkx.app.onboarding.RecoveryKit
import gkx.app.vault.ItemPayloadRebaser
import gkx.app.vault.ItemRepository
import gkx.app.vault.LocalSyncStore
import gkx.app.vault.RestoreResyncPlanner
import gkx.app.vault.UnlockedSession
import gkx.crypto.Hashes
import gkx.crypto.KdfParams
import gkx.crypto.SealedBox
import gkx.crypto.Signer
import gkx.domain.ItemContent
import gkx.domain.KeyHierarchy
import gkx.domain.MemberRole
import gkx.domain.PersonalKeys
import gkx.platform.HttpEngineOptions
import gkx.platform.PinnedTls
import gkx.platform.Sha256
import gkx.platform.SystemClock
import gkx.platform.createHttpClient
import gkx.storage.LocalDb
import gkx.storage.createSqlDriver
import gkx.sync.ApiClient
import gkx.sync.CLIENT_PROTO
import gkx.sync.HttpRequestData
import gkx.sync.HttpResponseData
import gkx.sync.KtorTransport
import gkx.sync.SyncEngine
import gkx.sync.SyncReport
import gkx.sync.Transport
import io.ktor.client.HttpClient
import java.io.File
import kotlinx.coroutines.runBlocking

/** 端末鍵の保管(メモリ。本番は Secure Enclave)。 */
internal class MemKeyVault : DeviceKeyVault {
    private val keys = HashMap<String, gkx.crypto.SignKeyPair>()
    override fun createKey(deviceId: String): ByteArray = Signer.generate().also { keys[deviceId] = it }.publicKey
    override fun contains(deviceId: String) = deviceId in keys
    override fun sign(deviceId: String, message: ByteArray): ByteArray = Signer.sign(message, checkNotNull(keys[deviceId]).secretKey)
    override fun remove(deviceId: String) { keys.remove(deviceId) }
}

/**
 * 応答を書き換える模擬(攻撃するサーバーの役)。[rewrite] が null なら素通し。実サーバーの応答を受け取ってから書き換える。
 * 端末は TLS の指紋固定を通った本物の接続の上で、書き換えられた応答を受け取る。
 */
internal class RewritingTransport(private val inner: Transport) : Transport {
    @Volatile
    var rewrite: ((HttpRequestData, HttpResponseData) -> HttpResponseData)? = null

    override suspend fun send(request: HttpRequestData): HttpResponseData {
        val res = inner.send(request)
        return rewrite?.invoke(request, res) ?: res
    }
}

/** 1 台ぶんの部品(ローカル DB・解除済みセッション・リポジトリ・同期エンジン・管理 API)。接続は指紋固定の HTTPS。 */
internal class InteropClient(
    val name: String,
    val account: EnrolledAccount,
    vault: DeviceKeyVault,
    adminPk: ByteArray,
    tmp: File,
) : AutoCloseable {
    val db: LocalDb
    val repo: ItemRepository
    val store: LocalSyncStore
    val engine: SyncEngine
    val api: ApiClient
    val adminApi: AdminApi
    val transport: RewritingTransport
    private val http: HttpClient

    init {
        val dir = File(tmp, name).path
        db = LocalDb.open(createSqlDriver(dir, "gk.db"), { v -> "$dir/bak-$v.db" })
        account.restoreLineage?.applyTo(db)
        val keys = KeyHierarchy()
        val session = UnlockedSession(account.memberId, PersonalKeys(account.personalPublicKey.copyOf(), account.personalSecretKey.copyOf()), SystemClock, keys = keys)
        repo = ItemRepository(db, session, SystemClock, keys)
        store = LocalSyncStore(db, account.memberId, SystemClock)
        val pin = PinnedTls(account.fingerprint, Sha256 { Hashes.sha256(it) })
        http = createHttpClient(HttpEngineOptions(tlsHook = pin.hook))
        transport = RewritingTransport(KtorTransport(http, account.serverUrl))
        val signer = DeviceRequestSigner(account.deviceId, vault)
        api = ApiClient(transport, signer, RandomNonceSource(), SystemClock, CLIENT_PROTO, pin::isPinFailure)
        adminApi = AdminApi(transport, signer, RandomNonceSource(), SystemClock, CLIENT_PROTO, pin::isPinFailure)
        engine = SyncEngine(
            api, store, SystemClock, ItemPayloadRebaser(db, session, keys), restoreGuard(account.serverId, adminPk),
            planner = RestoreResyncPlanner(db, session, SystemClock, keys),
        )
    }

    fun sync(): SyncReport = runBlocking { engine.syncOnce() }

    /** 管理者の端末の「復元の宣言」(管理者署名鍵を持つ端末だけ)。 */
    fun restoreAdmin(): RestoreAdmin =
        RestoreAdmin(adminApi, MemberRole.ADMIN, account.adminSignSeed, account.serverId, store, SystemClock, engine)

    /** 閲覧できる(最新版が削除でない)アイテムの内容。 */
    fun contents(): Map<String, ItemContent> = repo.list().associate { it.itemId to checkNotNull(it.content) { "復号できない: $it" } }

    /** 端末の見た目と保存値(同期していない・何も変えていないことの確認に使う)。 */
    fun snapshot(): List<String> {
        val rs = store.restoreState()
        return listOf("cursor=${store.cursor()} restoreId=${rs.restoreId} headSeq=${rs.restoreHeadSeq} floor=${rs.declaredAtFloor} phase=${rs.phase}") +
            repo.list().map { "${it.vaultId}/${it.itemId} v${it.version} pending=${it.isPending} marked=${it.restoreMarked} ${it.content}" }.sorted() +
            "outbox=${db.outbox.all().size} orphans=${db.restoreOrphans().size}"
    }

    override fun close() {
        runCatching { db.close() }
        runCatching { http.close() }
    }
}

/** 管理者 1 人 + 家族(メンバー)1 人を実サーバーに導入し、端末を作る道具。 */
internal class RestoreWorld(val srv: DockerServer, val tmp: File) : AutoCloseable {
    /** 方針上の下限(`KdfParams.isAcceptable` を通る最小)。 */
    val kdf = KdfParams(KdfParams.MIN_OPS_LIMIT, KdfParams.MIN_MEM_LIMIT_BYTES)
    val password = "restore-テスト-パスワード"
    private val clients = ArrayList<InteropClient>()

    lateinit var admin: InteropClient
    lateinit var adminKit: RecoveryKit
    lateinit var member: InteropClient
    lateinit var memberKit: RecoveryKit
    private lateinit var adminVault: MemKeyVault
    val adminPk: ByteArray get() = checkNotNull(admin.account.trustedAdminSignPk)

    fun track(c: InteropClient): InteropClient = c.also { clients += it }

    private fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")

    /** 初代管理者を導入する(`srv.start()` の後)。 */
    fun enrollAdmin() {
        adminVault = MemKeyVault()
        val qr = "gkx://invite?v=1&u=${enc(srv.url)}&fp=${enc(srv.fingerprint)}&sid=${srv.serverId}&t=${srv.inviteToken}&r=admin"
        val enroll = EnrollUseCase(PinnedServerConnector(), adminVault, kdfParams = kdf)
        val session = (runBlocking { enroll.connect(qr) } as OnboardingResult.Ok).value
        val reg: EnrollRegistration = try {
            (runBlocking { enroll.register(session, "管理者", "端末A", password) } as? OnboardingResult.Ok)?.value ?: error("管理者の導入に失敗")
        } finally {
            session.close()
        }
        adminKit = reg.kit
        admin = track(InteropClient("A", reg.account, adminVault, checkNotNull(reg.account.trustedAdminSignPk), tmp))
        check(admin.sync().status is gkx.sync.SyncStatus.Idle) { "管理者の初回の同期" }
    }

    /** 管理者が招待 → 家族が導入 → 管理者が指紋を読み合わせて承認 → 家族の端末を作って初回の同期。 */
    fun enrollMember() {
        val memberAdmin = MemberAdmin(admin.adminApi, MemberRole.ADMIN, admin.account.adminSignSeed, ServerIdentity(admin.account.serverUrl, srv.fingerprint, srv.serverId))
        val invite = (runBlocking { memberAdmin.inviteMember() } as AdminResult.Ok).value
        val vault = MemKeyVault()
        val enroll = EnrollUseCase(PinnedServerConnector(), vault, kdfParams = kdf)
        val session = (runBlocking { enroll.connect(invite.qr) } as OnboardingResult.Ok).value
        val reg: EnrollRegistration = try {
            (runBlocking { enroll.register(session, "家族", "端末M", password) } as? OnboardingResult.Ok)?.value ?: error("家族の導入に失敗")
        } finally {
            session.close()
        }
        val acc = reg.account
        val words = PublicKeyFingerprint.display(acc.memberId, acc.personalPublicKey)
        val approved = runBlocking { memberAdmin.approve(acc.memberId, words) }
        check(approved is AdminResult.Ok) { "家族の承認に失敗: $approved" }
        memberKit = reg.kit
        member = track(InteropClient("M", acc, vault, checkNotNull(acc.trustedAdminSignPk), tmp))
        check(member.sync().status is gkx.sync.SyncStatus.Idle) { "家族の初回の同期" }
    }

    /** キットで同じメンバーの新しい端末を登録する(サーバーが持つ内容を、新しい端末から読む検証に使う)。 */
    fun newDevice(kit: RecoveryKit, name: String): InteropClient {
        val info = checkNotNull(RecoveryKit.parseConnectQr(kit.connectQrPayload()))
        val vault = MemKeyVault()
        val acc = (runBlocking { DeviceEnrollUseCase(PinnedServerConnector(), vault).enroll(info, kit.secretKeyDisplay, password, name) }
            as? OnboardingResult.Ok)?.value ?: error("新端末登録に失敗: $name")
        return track(InteropClient(name, acc, vault, checkNotNull(acc.trustedAdminSignPk), tmp))
    }

    /** キット(SK + 復旧コード)と新しいパスワードで復旧した新しい端末(旧パスワードも既存の端末も使わない)。 */
    fun recoverWithKit(kit: RecoveryKit, name: String, newPassword: String): InteropClient {
        val info = checkNotNull(RecoveryKit.parseConnectQr(kit.connectQrPayload()))
        val vault = MemKeyVault()
        val acc = (runBlocking { RecoverUseCase(PinnedServerConnector(), vault, kdfParams = kdf).recover(info, kit.secretKeyDisplay, kit.recoveryCodeDisplay, newPassword, name) }
            as? OnboardingResult.Ok)?.value ?: error("キットでの復旧に失敗: $name")
        return track(InteropClient(name, acc, vault, checkNotNull(acc.trustedAdminSignPk), tmp))
    }

    /** 端末を捨てる(アプリを消した・端末を失った)。 */
    fun discard(c: InteropClient) {
        c.close()
        clients.remove(c)
    }

    override fun close() {
        clients.reversed().forEach { runCatching { it.close() } }
        srv.close()
        tmp.deleteRecursively()
    }
}

/**
 * age の鍵(X25519)を `shared/crypto` の公開 API だけで作る(`age-keygen` の代わり。プリミティブは自前で実装しない)。
 * 公開鍵は `age1…`、秘密鍵は `AGE-SECRET-KEY-1…`(どちらも Bech32。HRP はそれぞれ `age` / `age-secret-key-`)。
 * テストの中だけで作り、リポジトリには置かない。
 */
internal object AgeKeys {
    class KeyPair(val recipient: String, val identity: String)

    fun generate(): KeyPair {
        val kp = SealedBox.generate()
        return KeyPair(bech32("age", kp.publicKey), bech32("age-secret-key-", kp.secretKey).uppercase())
    }

    private const val CHARSET = "qpzry9x8gf2tvdw0s3jn54khce6mua7l"

    private fun polymod(values: List<Int>): Int {
        val gen = intArrayOf(0x3b6a57b2, 0x26508e6d, 0x1ea119fa, 0x3d4233dd, 0x2a1462b3)
        var chk = 1
        for (v in values) {
            val b = chk ushr 25
            chk = ((chk and 0x1ffffff) shl 5) xor v
            for (i in 0 until 5) if ((b ushr i) and 1 == 1) chk = chk xor gen[i]
        }
        return chk
    }

    private fun bech32(hrp: String, data: ByteArray): String {
        val five = ArrayList<Int>()
        var acc = 0
        var bits = 0
        for (b in data) {
            acc = (acc shl 8) or (b.toInt() and 0xff)
            bits += 8
            while (bits >= 5) {
                bits -= 5
                five += (acc ushr bits) and 31
            }
        }
        if (bits > 0) five += (acc shl (5 - bits)) and 31
        val expand = hrp.map { it.code ushr 5 } + 0 + hrp.map { it.code and 31 }
        val mod = polymod(expand + five + List(6) { 0 }) xor 1
        val checksum = (0 until 6).map { (mod ushr (5 * (5 - it))) and 31 }
        return hrp + "1" + (five + checksum).joinToString("") { CHARSET[it].toString() }
    }
}
