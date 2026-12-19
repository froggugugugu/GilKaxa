package gkx.app.wiring

import gkx.app.common.unb64
import gkx.app.device.DeviceKeyVault
import gkx.app.onboarding.FakeServer
import gkx.app.onboarding.FastKdf
import gkx.app.onboarding.TestKdfPolicy
import gkx.crypto.SignedMessages
import gkx.crypto.Signer
import gkx.crypto.SystemRandom
import gkx.platform.ManualClock
import gkx.sync.HttpRequestData
import gkx.sync.HttpResponseData
import gkx.sync.Json
import gkx.sync.Transport
import gkx.sync.obj
import gkx.sync.str
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/** 正規形(小文字 16 進 32 文字)の server_id。同期の hello と復元の検証が要求する。 */
const val WIRING_SID = "f64490f05c6453fac7cc2d8e76b77683"

/**
 * 導入(redeem / me / challenge / enroll-device。[gkx.app.onboarding.FakeServer] に任せる)と、同期(`/v1/sync` / アイテムの PUT)・
 * 管理(`/v1/admin/invites`)をまとめた模擬サーバー。端末署名は実際に検証する。redeem で届いた個人保管庫を同期の変更として配る。
 */
class WiringServer : Transport {
    val auth = FakeServer(serverId = WIRING_SID)
    var online = true

    /** true なら同期に 401 `device_revoked` を返す(管理者が端末を無効化した後)。 */
    var revoked = false

    /** `/v1/sync` を受けた回数(自動同期が走った回数の確認に使う)。 */
    var syncCalls = 0

    /** `/v1/admin/status` を受けた回数と、応答に入れる `self_check` の JSON(null なら項目なし)。 */
    var adminStatusCalls = 0
    var selfCheckJson: String? = null
    var linksOpened = 0
    var linksClosed = 0

    private class Change(val seq: Long, val memberId: String, val json: String)
    private val log = ArrayList<Change>()
    private var seq = 0L

    /** (保管庫, アイテム) → 最新の版。 */
    private val latest = HashMap<Pair<String, String>, Long>()
    val putCount get() = log.count { it.json.contains("\"kind\":\"item\"") }

    internal fun links(): ServerLinks = ServerLinks { _, _ ->
        linksOpened++
        ServerLink(this, { false }) { linksClosed++ }
    }

    private fun resp(status: Int, body: String) = HttpResponseData(status, emptyMap(), body.encodeToByteArray())
    private fun err(status: Int, code: String) = resp(status, "{\"error\":{\"code\":\"$code\",\"message\":\"x\"}}")

    /** 端末署名を検証し、端末のメンバー ID を返す(不正なら null)。 */
    private fun caller(r: HttpRequestData): String? {
        val d = auth.devices[r.headers["X-GK-Device"]] ?: return null
        val sig = unb64(r.headers["X-GK-Sig"] ?: return null) ?: return null
        val msg = SignedMessages.requestCanonical(
            r.method, r.pathAndQuery, r.body, r.headers["X-GK-Ts"]!!.toLong(), r.headers["X-GK-Nonce"]!!, r.headers["X-GK-Proto"]!!.toInt(),
        )
        return if (Signer.verify(sig, msg, d.signPk)) d.memberId else null
    }

    private fun append(memberId: String, body: (Long) -> String) {
        seq++
        log += Change(seq, memberId, body(seq))
    }

    override suspend fun send(request: HttpRequestData): HttpResponseData {
        if (!online) throw RuntimeException("offline")
        val path = request.pathAndQuery.substringBefore('?')
        val item = Regex("^/v1/vaults/([^/]+)/items/([^/]+)$").find(path)
        return when {
            path == "/v1/sync" -> {
                syncCalls++
                if (revoked) return err(401, "device_revoked")
                val member = caller(request) ?: return err(401, "bad_signature")
                val since = request.pathAndQuery.substringAfter("since=").substringBefore('&').toLong()
                val page = log.filter { it.seq > since && it.memberId == member }
                val cursor = page.lastOrNull()?.seq ?: since
                resp(
                    200,
                    "{\"changes\":[${page.joinToString(",") { it.json }}],\"cursor\":$cursor,\"has_more\":false,\"head_seq\":$seq," +
                        "\"restore_epoch\":${auth.restoreEpoch},\"restore_id\":\"${auth.restoreId}\",\"restore_declared\":false,\"members\":[]}",
                )
            }
            item != null && request.method == "PUT" -> {
                val member = caller(request) ?: return err(401, "bad_signature")
                val (vaultId, itemId) = item.destructured
                val o = Json.parse(request.body.decodeToString()).obj("body")
                val base = (o["base_version"] as Long)
                val current = latest[vaultId to itemId] ?: 0L
                if (base != current) return err(409, "version_conflict")
                val version = current + 1
                latest[vaultId to itemId] = version
                val blob = o.str("blob")
                append(member) { s ->
                    "{\"seq\":$s,\"kind\":\"item\",\"vault_id\":\"$vaultId\",\"item\":{\"vault_id\":\"$vaultId\",\"item_id\":\"$itemId\"," +
                        "\"version\":$version,\"seq\":$s,\"blob\":\"$blob\",\"deleted\":false,\"author_member\":\"$member\",\"created_at\":1800000000}}"
                }
                resp(200, "{\"version\":$version,\"seq\":$seq,\"created_at\":1800000000}")
            }
            path == "/v1/admin/invites" && request.method == "POST" -> {
                val member = caller(request) ?: return err(401, "bad_signature")
                if (auth.members[member]?.role != "admin") return err(403, "not_admin")
                resp(201, "{\"token\":\"tok_abcdefghijklmnopqrstuvwxyz0123456789ABC-1\",\"expires_at\":1800086400}")
            }
            path == "/v1/admin/status" && request.method == "GET" -> {
                adminStatusCalls++
                val member = caller(request) ?: return err(401, "bad_signature")
                if (auth.members[member]?.role != "admin") return err(403, "not_admin")
                resp(
                    200,
                    "{\"server_id\":\"$WIRING_SID\",\"server_version\":\"test\",\"schema_version\":1,\"proto\":1,\"checks\":[]," +
                        (selfCheckJson?.let { "\"self_check\":$it," } ?: "") + "\"members\":[],\"devices\":[]}",
                )
            }
            path.startsWith("/v1/invites/") -> {
                val res = auth.send(request)
                if (res.status == 201) recordPersonalVault(request)
                res
            }
            else -> auth.send(request)
        }
    }

    /** redeem で届いた個人保管庫(メタ・自分宛ての VK)を、そのメンバーの同期の変更にする。 */
    private fun recordPersonalVault(request: HttpRequestData) {
        val o = Json.parse(request.body.decodeToString()).obj("body")
        val member = o.str("member_id")
        val v = o["personal_vault"].obj("personal_vault")
        val id = v.str("id")
        append(member) { s -> "{\"seq\":$s,\"kind\":\"vault\",\"vault\":{\"id\":\"$id\",\"kind\":\"personal\",\"meta_blob\":\"${v.str("meta_blob")}\",\"created_at\":1}}" }
        append(member) { s ->
            "{\"seq\":$s,\"kind\":\"membership\",\"membership\":{\"vault_id\":\"$id\",\"member_id\":\"$member\",\"role\":\"editor\",\"key_generation\":1}}"
        }
        append(member) { s ->
            "{\"seq\":$s,\"kind\":\"key_wrap\",\"key_wrap\":{\"vault_id\":\"$id\",\"member_id\":\"$member\",\"key_generation\":1,\"wrapped_vk\":\"${v.str("wrapped_vk")}\"}}"
        }
    }
}

/** テスト用の組み立て(模擬サーバー・軽い KDF・コールバックは呼び出し元のスレッド)。 */
internal fun testFactory(
    dir: String,
    server: WiringServer,
    deviceKeys: DeviceKeyVault,
    clock: ManualClock = ManualClock(1_800_000_000_000),
    biometrics: BiometricUnlock = NoBiometricUnlock,
    /** 自動同期を見るテストだけが渡す(既定は自動同期なし。同期は各テストが `syncNow` で明示的に走らせる)。 */
    autoSync: AutoSyncTiming? = null,
    autoSyncDispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
    /** 再起動をまたいで SK を残すテストだけが同じものを渡す(既定は起動ごとに空)。 */
    secretKeys: SecretKeyStore = InMemorySecretKeyStore(),
): AppFactory = AppFactory(
    Wiring(
        dir, deviceKeys, server.links(), biometrics, clock, SystemRandom, FastKdf, TestKdfPolicy, Dispatchers.Unconfined, 5 * 60 * 1000L,
        autoSync, autoSyncDispatcher, secretKeys,
    ),
)

/** 鍵の写しをメモリに預かる生体の口(T52 の実体の代わり)。 */
class FakeBiometrics : BiometricUnlock {
    private val saved = HashMap<String, Pair<ByteArray, ByteArray?>>()
    var cancel = false
    override fun isAvailable(memberId: String) = memberId in saved
    override fun save(memberId: String, personalSecretKey: ByteArray, adminSignSeed: ByteArray?) {
        saved[memberId] = personalSecretKey.copyOf() to adminSignSeed?.copyOf()
    }
    override suspend fun load(memberId: String): BiometricSecrets? {
        if (cancel) return null
        val (sk, seed) = saved[memberId] ?: return null
        return BiometricSecrets(sk.copyOf(), seed?.copyOf())
    }
    override fun remove(memberId: String) { saved.remove(memberId) }
}
