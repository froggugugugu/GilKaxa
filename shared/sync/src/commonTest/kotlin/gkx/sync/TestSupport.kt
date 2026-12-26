package gkx.sync

import gkx.domain.ItemVersion
import gkx.domain.VaultRole
import gkx.domain.VersionLedger
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

const val VAULT = "de10f9a2-68dc-4998-8203-b3b80f5dbfb7"

// 復元(付録 B.3a)の ID はベクタ restore_acceptance.json と同じ値
const val SERVER_ID = "f64490f05c6453fac7cc2d8e76b77683"
const val RID0 = "02a042af0c45928a2d88232371451b7d"
const val RID1 = "d98eb576359ef23b8c956ecc2dec0822"
const val RID2 = "d02603ed9d6af6e75fe32e0db5185cd3"
const val OTHER_SERVER_ID = "f1ddb90a1cce44917d558e2634f55e5f"

/** 偽の署名検証: [GOOD_SIG] だけを正しい署名とみなす(本物の検証は app 層。jvmTest で crypto の実体と突き合わせる)。 */
val GOOD_SIG = ByteArray(64) { 1 }

class FakeVerifier : RestoreDeclarationVerifier {
    val calls = ArrayList<RestoreDeclaration>()
    override fun verify(declaration: RestoreDeclaration): Boolean {
        calls += declaration
        return declaration.sig.contentEquals(GOOD_SIG)
    }
}

val TestGuard = RestoreGuard(SERVER_ID, FakeVerifier())

/** テスト用のアイテム ID(正規形の UUID)。 */
fun item(n: Int): String = "00000000-0000-4000-8000-" + n.toString().padStart(12, '0')
val I1 = item(1)
val I2 = item(2)

/** 端末名から決まるメンバー ID(模擬サーバーが `author_member` に入れる)。 */
fun memberOf(device: String): String = "00000000-0000-4000-9000-" + (device.hashCode() and 0x7fffffff).toString(16).padStart(12, '0')

fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
fun ByteArray.toHex(): String = joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

class SignCall(val method: String, val path: String, val body: ByteArray, val ts: Long, val nonce: String, val proto: Int)

/** 署名の中身は見ない(署名自体は crypto の責務で、app 層のアダプタがつなぐ)。呼ばれた引数を記録する。 */
class RecordingSigner(override val deviceId: String) : RequestSigner {
    val calls = ArrayList<SignCall>()
    override fun sign(method: String, pathAndQuery: String, body: ByteArray, tsSeconds: Long, nonceB64: String, proto: Int): ByteArray {
        calls += SignCall(method, pathAndQuery, body, tsSeconds, nonceB64, proto)
        return ByteArray(64) { (calls.size).toByte() }
    }
}

@OptIn(ExperimentalEncodingApi::class)
class CountingNonces : NonceSource {
    private var n = 0
    override fun newNonceB64(): String = Base64.encode(ByteArray(16) { (n + it).toByte() }).also { n++ }
}

/** 版番号を AD に見立てた模擬の暗号文: `text@v<version>`。復号の代わりに [open] で版の結合を確かめる。 */
object FakeBlob {
    fun seal(text: String, version: Long): ByteArray = "$text@v$version".encodeToByteArray()
    /** 版が一致しなければ null(AD 不一致 = 復号失敗の模擬)。 */
    fun open(blob: ByteArray, version: Long): String? {
        val s = blob.decodeToString()
        val i = s.lastIndexOf("@v")
        return if (i >= 0 && s.substring(i + 2) == version.toString()) s.substring(0, i) else null
    }
    fun text(blob: ByteArray): String = blob.decodeToString().substringBeforeLast("@v")
}

val FakeRebaser = PayloadRebaser { change, newVersion -> RebaseResult.Rebased(FakeBlob.seal(FakeBlob.text(change.payload), newVersion)) }

/** ロック中([locked] = true)は作り直せない rebaser。呼ばれた回数も数える。 */
class LockableRebaser : PayloadRebaser {
    var locked = false
    var calls = 0
    override fun rebase(change: PendingChange, newVersion: Long): RebaseResult {
        calls++
        return if (locked) RebaseResult.Locked else FakeRebaser.rebase(change, newVersion)
    }
}

/** メモリ上の [SyncStore]。 */
class MemoryStore : SyncStore {
    var cursorValue = 0L
    var lastSyncedAt: Long? = null
    private var nextId = 1L
    val pending = ArrayList<PendingChange>()
    val failed = HashMap<Long, String>()
    private val versions = HashMap<String, VersionMap>()
    val vaults = ArrayList<VaultInfo>()
    val memberships = ArrayList<MembershipInfo>()
    val keyWraps = ArrayList<KeyWrapInfo>()
    var members: List<MemberInfo> = emptyList()
    var confirmedLog = ArrayList<Triple<String, Long, Long>>()
    var restore = RestoreSyncState(null)
    class Orphan(val restoreId: String, val vaultId: String, val itemId: String, val v: ItemVersion)
    val orphans = ArrayList<Orphan>()
    var rewindCalls = 0
    var lastRewind: RestoreRewind? = null

    private fun k(v: String, i: String) = "$v/$i"
    private fun map(v: String, i: String) = versions.getOrPut(k(v, i)) { VersionMap() }

    override fun cursor() = cursorValue
    override fun pendingChanges() = pending.filter { it.id !in failed }
    override fun rejectedCount() = failed.size
    override fun ack(id: Long) { pending.removeAll { it.id == id } }
    override fun markFailed(id: Long, reason: String) { failed[id] = reason }
    override fun itemHistory(vaultId: String, itemId: String) = map(vaultId, itemId).values()
    override fun putItemVersion(vaultId: String, itemId: String, version: ItemVersion): PutVersionResult {
        for ((k, m) in versions) for (v in m.values()) {
            if (v.seq == version.seq && (k != k(vaultId, itemId) || v.version != version.version)) {
                return PutVersionResult.SeqCollision("${k.substringAfter('/')} v${v.version}")
            }
        }
        map(vaultId, itemId).put(version)
        return PutVersionResult.Stored
    }
    override fun confirmLocalVersion(vaultId: String, itemId: String, version: Long, seq: Long, createdAt: Long) {
        confirmedLog += Triple(itemId, version, seq)
        val blob = pending.firstOrNull { it.vaultId == vaultId && it.itemId == itemId && it.baseVersion + 1 == version }?.payload ?: ByteArray(0)
        map(vaultId, itemId).put(ItemVersion(version, seq, blob, deleted = blob.isEmpty(), authorMember = "me", createdAt = createdAt))
    }
    override fun rebasePending(id: Long, newBaseVersion: Long, newPayload: ByteArray, keyGeneration: Long) {
        val i = pending.indexOfFirst { it.id == id }
        val o = pending[i]
        pending[i] = PendingChange(o.id, o.kind, o.vaultId, o.itemId, newBaseVersion, newPayload, o.attempts, keyGeneration, o.resealed)
    }
    override fun putVault(v: VaultInfo) { vaults += v }
    override fun vaultKeyGeneration(vaultId: String): Long = vaults.lastOrNull { it.id == vaultId }?.keyGeneration ?: 0L
    override fun putMembership(m: MembershipInfo) { memberships += m }
    override fun putKeyWrap(w: KeyWrapInfo) { keyWraps += w }
    override fun putMembers(members: List<MemberInfo>) { this.members = members }
    override fun setCursor(cursor: Long, syncedAtMillis: Long) { cursorValue = cursor; lastSyncedAt = syncedAtMillis }
    override fun <T> transaction(body: () -> T): T = body()

    override fun restoreState() = restore
    override fun setRestoreLineage(restoreId: String, restoreHeadSeq: Long, declaredAtFloor: Long, declarationRecordedFor: String?) {
        restore = restore.copy(restoreId = restoreId, restoreHeadSeq = restoreHeadSeq, declaredAtFloor = declaredAtFloor, declarationRecordedFor = declarationRecordedFor)
    }
    override fun rewindForRestore(r: RestoreRewind): Int {
        rewindCalls++
        lastRewind = r
        var n = 0
        for ((key, m) in versions) for (v in m.values()) if (v.seq > r.cutSeq) {
            val vault = key.substringBefore('/')
            val itemId = key.substringAfter('/')
            if (orphans.none { it.restoreId == r.newRestoreId && it.vaultId == vault && it.itemId == itemId && it.v.version == v.version }) {
                orphans += Orphan(r.newRestoreId, vault, itemId, v)
            }
            m.remove(v.version)
            n++
        }
        cursorValue = r.newCursor
        restore = RestoreSyncState(r.newRestoreId, r.newRestoreHeadSeq, r.newDeclaredAtFloor, r.newRestoreId, ResyncPhase.PULLING)
        return n
    }
    override fun reclaimOrphan(vaultId: String, itemId: String, version: ItemVersion): Boolean =
        orphans.removeAll { it.vaultId == vaultId && it.itemId == itemId && it.v.version == version.version && it.v.deleted == version.deleted && it.v.blob.contentEquals(version.blob) }
    override fun orphanCount() = orphans.size
    override fun setResyncPhase(phase: ResyncPhase) { restore = restore.copy(phase = phase) }

    // ---- テスト用の「ItemRepository 相当」----

    /** 編集を未送信キューに積む。土台は「確定済みの最新 or 直前の未送信の版」。 */
    fun localEdit(itemId: String, text: String, vaultId: String = VAULT): Long {
        val confirmed = map(vaultId, itemId).values().lastOrNull()?.version ?: 0L
        val pend = pending.filter { it.vaultId == vaultId && it.itemId == itemId }.size
        val base = confirmed + pend
        val blob = FakeBlob.seal(text, base + 1)
        pending += PendingChange(nextId++, PendingKind.PUT, vaultId, itemId, base, blob)
        return base + 1
    }

    fun localDelete(itemId: String, vaultId: String = VAULT) {
        val confirmed = map(vaultId, itemId).values().lastOrNull()?.version ?: 0L
        val pend = pending.filter { it.vaultId == vaultId && it.itemId == itemId }.size
        pending += PendingChange(nextId++, PendingKind.DELETE, vaultId, itemId, confirmed + pend, ByteArray(0))
    }

    /** 画面に出る内容(確定済みの最新)。AD の版が合わない暗号文は null。 */
    fun view(itemId: String, vaultId: String = VAULT): String? {
        val v = map(vaultId, itemId).values().lastOrNull() ?: return null
        return if (v.deleted) null else FakeBlob.open(v.blob, v.version)
    }

    fun historyTexts(itemId: String, vaultId: String = VAULT): List<String> =
        map(vaultId, itemId).values().map { if (it.deleted) "<deleted>" else FakeBlob.open(it.blob, it.version) ?: "<AD mismatch v${it.version}>" }

    fun versionNumbers(itemId: String, vaultId: String = VAULT) = map(vaultId, itemId).values().map { it.version }
}

class VersionMap {
    private val m = HashMap<Long, ItemVersion>()
    fun put(v: ItemVersion) { m[v.version] = v }
    fun remove(version: Long) { m.remove(version) }
    fun values(): List<ItemVersion> = m.values.sortedBy { it.version }
}

/**
 * 模擬サーバー([Transport])。1 保管庫・版管理は `gkx.domain.VersionLedger`(付録 B.3 の参照モデル)。
 * 端末ごとの役割は [roles]。変更は seq 順のログに記録して `/v1/sync` で返す。
 */
@OptIn(ExperimentalEncodingApi::class)
class MockServer(var proto: Int = CLIENT_PROTO, var minProto: Int = 1) : Transport {
    var ledger = VersionLedger()
        private set

    // --- 系統の識別子と復元の宣言(付録 B.3a) ---
    var serverId = SERVER_ID
    var restoreId = RID0
    var restoreEpoch = 0L

    /** `GET /v1/restore-declaration` の本文(null なら 404)。 */
    var declaration: String? = null

    /** null なら「宣言があるか」で決まる。 */
    var restoreDeclaredOverride: Boolean? = null
    private val restoreDeclared get() = restoreDeclaredOverride ?: (declaration != null)
    private fun restoreFields() = """"restore_epoch":$restoreEpoch,"restore_id":"$restoreId","restore_declared":$restoreDeclared"""

    /**
     * `gilkaxad restore` の模擬: seq [headSeq] までのバックアップに戻し、新しい [newRestoreId] を作る(宣言は無い)。
     * 版管理は、バックアップに入っていた変更を順に作り直して再現する(seq も同じ値になる)。
     */
    fun restoreFromBackup(headSeq: Long, newRestoreId: String) {
        val kept = log.filter { it.v.seq <= headSeq }
        log.clear()
        ledger = VersionLedger()
        for (e in kept) {
            val r = if (e.v.deleted) ledger.delete(VaultRole.EDITOR, e.itemId, e.v.version - 1, e.v.createdAt)
            else ledger.put(VaultRole.EDITOR, e.itemId, e.v.version - 1, e.v.blob, e.v.createdAt)
            check(r is VersionLedger.Outcome.Ok && r.seq == e.v.seq) { "バックアップを再現できない" }
            log += e
        }
        restoreId = newRestoreId
        restoreEpoch++
        declaration = null
        restoreDeclaredOverride = null
    }

    /** 宣言の本文(既定は正しい署名)。 */
    fun declarationJson(
        restoreId: String = this.restoreId,
        baseRestoreId: String = RID0,
        headSeq: Long,
        declaredAt: Long,
        serverId: String = this.serverId,
        sig: ByteArray = GOOD_SIG,
    ) = """{"server_id":"$serverId","restore_id":"$restoreId","base_restore_id":"$baseRestoreId","head_seq":$headSeq,"declared_at":$declaredAt,"sig":"${Base64.encode(sig)}"}"""

    val roles = HashMap<String, VaultRole>()
    var online = true
    var now = 1_800_000_000L

    /** 端末ごとのメンバーの状態(`pending` / `disabled`)。無ければ active。書き込みは 403 `member_not_approved` / `member_disabled`。 */
    val memberStatus = HashMap<String, String>()

    /** true なら、次の PUT / DELETE を処理したあと応答を返さずに通信失敗にする(応答の喪失)。1 回で戻る。 */
    var loseNextWriteResponse = false
    val requests = ArrayList<HttpRequestData>()
    /** PUT/DELETE を処理する直前に呼ばれる(別端末の割り込み書き込みを再現する)。 */
    var beforeWrite: ((HttpRequestData) -> Unit)? = null

    private class Logged(val itemId: String, val v: ItemVersion)
    private val log = ArrayList<Logged>()

    /** 別端末が直接ライブラリ経由で書いた体にする(サーバー側の直接書き込み)。 */
    fun serverPut(device: String, itemId: String, base: Long, blob: ByteArray): VersionLedger.Outcome {
        val r = ledger.put(roles[device] ?: VaultRole.EDITOR, itemId, base, blob, now)
        if (r is VersionLedger.Outcome.Ok) log += Logged(itemId, ItemVersion(r.version, r.seq, blob, false, memberOf(device), now))
        return r
    }

    override suspend fun send(request: HttpRequestData): HttpResponseData {
        if (!online) throw RuntimeException("offline")
        requests += request
        val path = request.pathAndQuery.substringBefore('?')
        val query = request.pathAndQuery.substringAfter('?', "").split('&').filter { it.isNotEmpty() }.associate { it.substringBefore('=') to it.substringAfter('=') }
        if (path == "/v1/hello") {
            return json(200, """{"proto":$proto,"min_proto":$minProto,"server_id":"$serverId","server_version":"0.1.0",${restoreFields()}}""")
        }
        ProtocolNegotiator.serverRejection(request.headers["X-GK-Proto"], proto, minProto)?.let {
            return json(426, """{"error":{"code":"$it","message":"x"},"proto":$proto,"min_proto":$minProto}""")
        }
        val device = request.headers["X-GK-Device"]
        if (device == null || request.headers["X-GK-Sig"].isNullOrEmpty() || request.headers["X-GK-Ts"] == null || request.headers["X-GK-Nonce"] == null) {
            return json(401, """{"error":{"code":"missing_auth_headers","message":"x"}}""")
        }
        val role = roles[device] ?: VaultRole.EDITOR
        val itemMatch = Regex("^/v1/vaults/([^/]+)/items/([^/]+)(/versions)?$").find(path)
        if (itemMatch != null && request.method != "GET") {
            when (memberStatus[device]) {
                "pending" -> return json(403, """{"error":{"code":"member_not_approved","message":"x"}}""")
                "disabled" -> return json(403, """{"error":{"code":"member_disabled","message":"x"}}""")
            }
        }
        val res = when {
            path == "/v1/sync" -> {
                val since = query["since"]?.toLong() ?: 0L
                val limit = query["limit"]?.toInt() ?: 200
                val all = log.filter { it.v.seq > since }
                val page = all.take(limit)
                val cursor = page.lastOrNull()?.v?.seq ?: since
                val changes = page.joinToString(",") { """{"seq":${it.v.seq},"kind":"item","vault_id":"$VAULT","item":${itemJson(it.itemId, it.v)}}""" }
                json(200, """{"changes":[$changes],"cursor":$cursor,"has_more":${all.size > page.size},"head_seq":${ledger.seq},${restoreFields()},"members":[]}""")
            }
            path == "/v1/restore-declaration" && request.method == "GET" ->
                declaration?.let { json(200, it) } ?: json(404, """{"error":{"code":"not_found","message":"x"}}""")
            itemMatch != null && itemMatch.groupValues[3].isNotEmpty() && request.method == "GET" -> {
                val id = itemMatch.groupValues[2]
                json(200, """{"versions":[${ledger.history(id).joinToString(",") { itemJson(id, it) }}]}""")
            }
            itemMatch != null && request.method == "PUT" -> {
                beforeWrite?.invoke(request)
                val id = itemMatch.groupValues[2]
                val body = Json.parse(request.body.decodeToString()).obj("body")
                val blob = Base64.decode(body.str("blob"))
                outcome(id, ledger.put(role, id, body.long("base_version"), blob, now), blob, device)
            }
            itemMatch != null && request.method == "DELETE" -> {
                beforeWrite?.invoke(request)
                val id = itemMatch.groupValues[2]
                outcome(id, ledger.delete(role, id, query["base_version"]!!.toLong(), now), ByteArray(0), device, tombstone = true)
            }
            else -> json(404, """{"error":{"code":"not_found","message":"x"}}""")
        }
        if (loseNextWriteResponse && itemMatch != null && request.method != "GET") {
            loseNextWriteResponse = false
            throw RuntimeException("response lost")
        }
        return res
    }

    private fun outcome(id: String, o: VersionLedger.Outcome, blob: ByteArray, device: String, tombstone: Boolean = false): HttpResponseData = when (o) {
        is VersionLedger.Outcome.Ok -> {
            log += Logged(id, ItemVersion(o.version, o.seq, blob, tombstone, memberOf(device), now))
            json(200, """{"version":${o.version},"seq":${o.seq},"created_at":$now}""")
        }
        is VersionLedger.Outcome.Conflict -> json(409, """{"error":{"code":"version_conflict","message":"x"},"latest":${itemJson(id, o.latest)}}""")
        VersionLedger.Outcome.Forbidden -> json(403, """{"error":{"code":"viewer_cannot_write","message":"x"}}""")
        VersionLedger.Outcome.NotFound -> json(404, """{"error":{"code":"not_found","message":"x"}}""")
    }

    private fun itemJson(id: String, v: ItemVersion) =
        """{"vault_id":"$VAULT","item_id":"$id","version":${v.version},"seq":${v.seq},"blob":"${Base64.encode(v.blob)}","deleted":${v.deleted},"author_member":"${v.authorMember ?: log.firstOrNull { it.itemId == id && it.v.version == v.version }?.v?.authorMember ?: memberOf("m")}","created_at":${v.createdAt ?: now}}"""

    private fun json(status: Int, body: String) = HttpResponseData(status, mapOf("content-type" to "application/json"), body.encodeToByteArray())
}
