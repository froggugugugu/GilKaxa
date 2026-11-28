package gkx.app.vault

import gkx.domain.ItemVersion
import gkx.domain.KeyHierarchy
import gkx.domain.VaultKey
import gkx.domain.VaultRole
import gkx.domain.VersionLedger
import gkx.platform.ManualClock
import gkx.storage.KeyWrapRecord
import gkx.storage.LocalDb
import gkx.storage.MemberRole
import gkx.storage.MembershipRecord
import gkx.storage.VaultKind
import gkx.storage.VaultRecord
import gkx.storage.createSqlDriver
import gkx.sync.ApiClient
import gkx.sync.HttpRequestData
import gkx.sync.HttpResponseData
import gkx.sync.NonceSource
import gkx.sync.RequestSigner
import gkx.sync.SyncEngine
import gkx.sync.Transport
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** 模擬サーバー([MockServer])が扱う唯一の保管庫(共有)。 */
const val SHARED = "de10f9a2-68dc-4998-8203-b3b80f5dbfb7"

/** テスト用のメンバー ID(= 端末 ID。正規形の UUID)。 */
const val M_A = "00000000-0000-4000-9000-00000000000a"
const val M_B = "00000000-0000-4000-9000-00000000000b"
const val M_BOB = "00000000-0000-4000-9000-0000000000b0"
const val M_ADMIN = "00000000-0000-4000-9000-0000000000ad"

/** 実際には中断しない suspend を同期で走らせる(app の commonTest に coroutines-test が無いため)。 */
fun <T> runSync(block: suspend () -> T): T {
    val box = arrayOfNulls<Result<T>>(1)
    block.startCoroutine(Continuation(EmptyCoroutineContext) { box[0] = it })
    return checkNotNull(box[0]) { "suspend が完了しなかった(実際に中断した)" }.getOrThrow()
}

private fun uuid(n: Int) = "00000000-0000-4000-8000-" + n.toString().padStart(12, '0')

class FakeSigner(override val deviceId: String) : RequestSigner {
    override fun sign(method: String, pathAndQuery: String, body: ByteArray, tsSeconds: Long, nonceB64: String, proto: Int) =
        ByteArray(64) { 1 }
}

@OptIn(ExperimentalEncodingApi::class)
class CountingNonces : NonceSource {
    private var n = 0
    override fun newNonceB64(): String = Base64.encode(ByteArray(16) { (n + it).toByte() }).also { n++ }
}

/** 1 台ぶんの部品(ローカル DB・解除済みセッション・リポジトリ・同期)。端末 ID = メンバー ID。 */
class Device(
    val memberId: String,
    server: MockServer,
    private val sharedVk: VaultKey,
    private val sharedRole: MemberRole = MemberRole.Editor,
    personalVaultId: String = uuid(memberId.hashCode() and 0xffff),
    startMillis: Long = 1_800_000_000_000,
    private val dir: String = TestDirs.newTempDir(),
    seeded: Boolean = true,
    inheritKeysFrom: Device? = null,
) {
    val keys = KeyHierarchy()
    val clock = ManualClock(startMillis)
    val db: LocalDb
    val personalKeys: gkx.domain.PersonalKeys = inheritKeysFrom?.freshKeys() ?: keys.createPersonalKeys(ByteArray(32) { 7 }, memberId).first

    // ロック(鍵のゼロ化)のあとでも「解除して開き直す」を再現できるよう、テスト用に写しを持つ
    private val pkCopy = personalKeys.publicKey.copyOf()
    private val skCopy = personalKeys.secretKey.copyOf()
    private fun freshKeys() = gkx.domain.PersonalKeys(pkCopy.copyOf(), skCopy.copyOf())
    val session = UnlockedSession(memberId, personalKeys, clock, keys = keys)
    val personalVault = personalVaultId
    private var idCounter = 0
    val repo: ItemRepository
    val store: LocalSyncStore
    val engine: SyncEngine

    init {
        val dir = dir
        db = LocalDb.open(createSqlDriver(dir, "gk.db"), { v -> "$dir/bak-$v.db" })
        // 導入・初回同期が済んだ状態(保管庫・メンバーシップ・鍵の封筒)を直接入れる
        if (seeded) {
        db.putVault(VaultRecord(SHARED, VaultKind.Shared, ByteArray(0), 1))
        db.putMembership(MembershipRecord(SHARED, memberId, sharedRole, 1))
        db.putKeyWrap(KeyWrapRecord(SHARED, memberId, 1, keys.wrapVaultKey(sharedVk, personalKeys.publicKey)))
        val personalVk = keys.newVaultKey()
        db.putVault(VaultRecord(personalVault, VaultKind.Personal, ByteArray(0), 1))
        db.putMembership(MembershipRecord(personalVault, memberId, MemberRole.Editor, 1))
        db.putKeyWrap(KeyWrapRecord(personalVault, memberId, 1, keys.wrapVaultKey(personalVk, personalKeys.publicKey)))
        personalVk.wipe()
        }

        repo = ItemRepository(db, session, clock, keys, newId = { uuid(900_000 + (memberId.hashCode() and 0xff) * 1000 + ++idCounter) })
        store = LocalSyncStore(db, memberId, clock)
        val api = ApiClient(server, FakeSigner(memberId), CountingNonces(), clock)
        // 復元の宣言の検証(T74 で app の実体を繋ぐ)はこのテストでは使わない: 宣言は常に偽として扱う
        engine = SyncEngine(api, store, clock, ItemPayloadRebaser(db, session, keys), gkx.sync.RestoreGuard(TEST_SERVER_ID) { false })
    }

    fun sync() = runSync { engine.syncOnce() }

    /** アプリの再起動を模す: DB を閉じて同じファイルを開き直す(鍵・セッションも作り直す)。 */
    fun restart(server: MockServer): Device {
        db.close()
        return Device(memberId, server, sharedVk, sharedRole, personalVault, clock.nowEpochMillis(), dir = dir, seeded = false, inheritKeysFrom = this)
    }
}

/**
 * 模擬サーバー([Transport])。T35 の `MockServer`(shared/sync の commonTest)と同じ方式で、1 保管庫・
 * 版管理は `gkx.domain.VersionLedger`(付録 B.3)。sync の commonTest は app から参照できないため、JSON は最小限の抽出で済ませた写し。
 */
@OptIn(ExperimentalEncodingApi::class)
class MockServer : Transport {
    val ledger = VersionLedger()
    val roles = HashMap<String, VaultRole>()
    var online = true
    var now = 1_800_000_000L

    /** 端末(= メンバー)ごとの状態(`pending` / `disabled`)。無ければ active。書き込みは 403。 */
    val memberStatus = HashMap<String, String>()

    /** true の間、409 を一度返したあとの PUT は通信失敗になる(再投稿が届かないまま再起動する状況の再現用)。 */
    var failPutsAfterConflict = false
    private var sawConflict = false

    /** 次の PUT を処理する直前に一度だけ呼ぶ(他端末が割り込んで書き込む状況の再現用)。 */
    var beforeNextPut: (() -> Unit)? = null

    private class Logged(val itemId: String, val v: ItemVersion)
    private val log = ArrayList<Logged>()

    override suspend fun send(request: HttpRequestData): HttpResponseData {
        if (!online) throw RuntimeException("offline")
        val path = request.pathAndQuery.substringBefore('?')
        val query = request.pathAndQuery.substringAfter('?', "").split('&').filter { it.isNotEmpty() }
            .associate { it.substringBefore('=') to it.substringAfter('=') }
        if (path == "/v1/hello") return json(200, """{"proto":1,"min_proto":1,"server_id":"$TEST_SERVER_ID","server_version":"0.1.0",$RESTORE_FIELDS}""")
        val device = request.headers["X-GK-Device"] ?: return json(401, """{"error":{"code":"missing_auth_headers","message":"x"}}""")
        val role = roles[device] ?: VaultRole.EDITOR
        val itemMatch = Regex("^/v1/vaults/([^/]+)/items/([^/]+)$").find(path)
        if (itemMatch != null) {
            when (memberStatus[device]) {
                "pending" -> return json(403, """{"error":{"code":"member_not_approved","message":"x"}}""")
                "disabled" -> return json(403, """{"error":{"code":"member_disabled","message":"x"}}""")
            }
        }
        return when {
            path == "/v1/sync" -> {
                val since = query["since"]?.toLong() ?: 0L
                val limit = query["limit"]?.toInt() ?: 200
                val all = log.filter { it.v.seq > since }
                val page = all.take(limit)
                val cursor = page.lastOrNull()?.v?.seq ?: since
                val changes = page.joinToString(",") { """{"seq":${it.v.seq},"kind":"item","vault_id":"$SHARED","item":${itemJson(it.itemId, it.v)}}""" }
                json(200, """{"changes":[$changes],"cursor":$cursor,"has_more":${all.size > page.size},"head_seq":${ledger.seq},$RESTORE_FIELDS,"members":[]}""")
            }
            itemMatch != null && request.method == "PUT" -> {
                val id = itemMatch.groupValues[2]
                beforeNextPut?.let { beforeNextPut = null; it() }
                if (failPutsAfterConflict && sawConflict) throw RuntimeException("offline")
                val text = request.body.decodeToString()
                val base = Regex("\"base_version\":(\\d+)").find(text)!!.groupValues[1].toLong()
                val blob = Base64.decode(Regex("\"blob\":\"([^\"]*)\"").find(text)!!.groupValues[1])
                outcome(id, ledger.put(role, id, base, blob, now), blob, device)
            }
            itemMatch != null && request.method == "DELETE" -> {
                val id = itemMatch.groupValues[2]
                outcome(id, ledger.delete(role, id, query["base_version"]!!.toLong(), now), ByteArray(0), device, tombstone = true)
            }
            else -> json(404, """{"error":{"code":"not_found","message":"x"}}""")
        }
    }

    private fun outcome(id: String, o: VersionLedger.Outcome, blob: ByteArray, device: String, tombstone: Boolean = false): HttpResponseData = when (o) {
        is VersionLedger.Outcome.Ok -> {
            log += Logged(id, ItemVersion(o.version, o.seq, blob, tombstone, device, now))
            json(200, """{"version":${o.version},"seq":${o.seq},"created_at":$now}""")
        }
        is VersionLedger.Outcome.Conflict -> { sawConflict = true; json(409, """{"error":{"code":"version_conflict","message":"x"},"latest":${itemJson(id, o.latest)}}""") }
        VersionLedger.Outcome.Forbidden -> json(403, """{"error":{"code":"viewer_cannot_write","message":"x"}}""")
        VersionLedger.Outcome.NotFound -> json(404, """{"error":{"code":"not_found","message":"x"}}""")
    }

    private fun itemJson(id: String, v: ItemVersion): String {
        val author = v.authorMember ?: log.firstOrNull { it.itemId == id && it.v.version == v.version }?.v?.authorMember ?: M_A
        return """{"vault_id":"$SHARED","item_id":"$id","version":${v.version},"seq":${v.seq},"blob":"${Base64.encode(v.blob)}","deleted":${v.deleted},"author_member":"$author","created_at":${v.createdAt ?: now}}"""
    }

    private fun json(status: Int, body: String) = HttpResponseData(status, mapOf("content-type" to "application/json"), body.encodeToByteArray())
}

// 契約(protocol/openapi.yaml)の hello / sync に必須の系統の識別子(付録 B.3a)。このテストのサーバーは復元しない。
const val TEST_SERVER_ID = "f64490f05c6453fac7cc2d8e76b77683"
const val RESTORE_FIELDS = "\"restore_epoch\":0,\"restore_id\":\"02a042af0c45928a2d88232371451b7d\",\"restore_declared\":false"
