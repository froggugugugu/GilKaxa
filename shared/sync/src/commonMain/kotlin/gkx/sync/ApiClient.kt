package gkx.sync

import gkx.domain.ItemVersion
import gkx.platform.Clock

/** 規約バージョン M1(`X-GK-Proto`)。 */
const val CLIENT_PROTO: Int = 1

sealed interface ApiResult<out T> {
    data class Ok<T>(val value: T) : ApiResult<T>
    data class Failure(val error: ApiError) : ApiResult<Nothing>
}

/** API 失敗の種別。UI・同期エンジンはこれで分岐する。 */
sealed interface ApiError {
    /** 409: 最新版(暗号文を含む)。 */
    data class Conflict(val latest: ItemVersion) : ApiError

    /** 426: 規約バージョンが範囲外([code] は `unsupported_proto` / `invalid_proto`)。 */
    data class ProtoUnsupported(val code: String, val serverProto: Int, val minProto: Int) : ApiError

    /** 403([code] は `viewer_cannot_write` / `not_member` / `not_admin` など)。 */
    data class Forbidden(val code: String) : ApiError
    data object NotFound : ApiError

    /** 401([code] は `bad_signature` / `ts_out_of_window` / `device_revoked` など)。 */
    data class Unauthorized(val code: String) : ApiError
    data class RateLimited(val retryAfterSeconds: Long?) : ApiError
    data class BadRequest(val status: Int, val code: String) : ApiError
    data class Server(val status: Int, val code: String) : ApiError

    /** 証明書の指紋が固定値と一致しない(FR-002)。 */
    data object TlsPinMismatch : ApiError

    /** 接続できない・タイムアウト・TLS 以外の通信失敗(オフライン扱い)。[message] は固定の文言(例外の文面は写さない)。 */
    data class Network(val message: String) : ApiError

    /** 応答の形が契約と違う。 */
    data class MalformedResponse(val message: String) : ApiError
}

/**
 * `GET /v1/hello` の応答。`restore_*` は系統の識別子(付録 B.3a)。[ApiClient.hello] は契約どおり必須として読み、
 * `server_id` / `restore_id` が正規形(小文字 16 進 32 文字)でなければ [ApiError.MalformedResponse] にする。
 * 既定値は、`restore_*` を読まない他のクライアント(導入の hello)のためのもの。
 */
data class HelloInfo(
    val proto: Int,
    val minProto: Int,
    val serverId: String,
    val serverVersion: String,
    val restoreEpoch: Long = 0,
    val restoreId: String? = null,
    val restoreDeclared: Boolean = false,
)

class ItemRef(val vaultId: String, val itemId: String, val version: ItemVersion)

sealed interface SyncChange {
    val seq: Long
    class Vault(override val seq: Long, val info: VaultInfo) : SyncChange
    class Membership(override val seq: Long, val info: MembershipInfo) : SyncChange
    class KeyWrap(override val seq: Long, val info: KeyWrapInfo) : SyncChange
    class Item(override val seq: Long, val item: ItemRef) : SyncChange
}

/** `GET /v1/sync` の 1 ページ。[restoreId] / [restoreDeclared] は付録 B.3a(保存値と違えば、このページは適用しない)。 */
class SyncPage(
    val changes: List<SyncChange>,
    val cursor: Long,
    val hasMore: Boolean,
    val headSeq: Long,
    val members: List<MemberInfo>,
    val restoreEpoch: Long,
    val restoreId: String,
    val restoreDeclared: Boolean,
)

/**
 * `GET /v1/restore-declaration` の応答(管理者の「復元の宣言」。付録 B.3a)。サーバーは署名を検証せずに返すので、
 * 端末が [RestoreDeclarationVerifier] で検証する。ID は正規形(16 進 32 文字)、[sig] は 64 バイト。
 */
class RestoreDeclaration(
    val serverId: String,
    val restoreId: String,
    val baseRestoreId: String,
    val headSeq: Long,
    val declaredAt: Long,
    val sig: ByteArray,
) {
    override fun toString(): String =
        "RestoreDeclaration(serverId=$serverId, restoreId=$restoreId, baseRestoreId=$baseRestoreId, headSeq=$headSeq, declaredAt=$declaredAt)"
}

data class PutResult(val version: Long, val seq: Long, val createdAt: Long)

/**
 * 同期用の署名付き HTTP クライアント(ARCH 付録 B.1 / B.2)。復号しない。送受信は [SignedCaller]。
 *
 * サーバーは信頼しない: 受け取った ID は正規形の UUID であること、enum は契約の値であること、
 * 要求した保管庫・アイテムと応答の ID が一致することをここで確かめ、違えば [ApiError.MalformedResponse] にする。
 * @param isPinFailure 通信例外が SPKI 不一致か(`PinnedTls::isPinFailure`)。true なら [ApiError.TlsPinMismatch]。
 */
class ApiClient(
    transport: Transport,
    private val signer: RequestSigner,
    nonces: NonceSource,
    clock: Clock,
    proto: Int = CLIENT_PROTO,
    isPinFailure: (Throwable) -> Boolean = { false },
) {
    private val caller = SignedCaller(transport, nonces, clock, proto, isPinFailure)

    /** `GET /v1/hello`。認証・`X-GK-Proto` なし。 */
    suspend fun hello(): ApiResult<HelloInfo> =
        caller.call("GET", "/v1/hello", ByteArray(0), signer = null, sendProto = false) { o ->
            HelloInfo(
                o.long("proto").toInt(), o.long("min_proto").toInt(), o.restoreHex("server_id"), o.str("server_version"),
                o.nonNegative("restore_epoch"), o.restoreHex("restore_id"), o.bool("restore_declared"),
            )
        }

    /**
     * `GET /v1/restore-declaration`(付録 B.3a)。宣言が無ければ(404)`Ok(null)`。
     * 形の検査だけを行い、署名は検証しない(同期エンジンが [RestoreDeclarationVerifier] で検証する)。
     */
    suspend fun getRestoreDeclaration(): ApiResult<RestoreDeclaration?> {
        val r = caller.call("GET", "/v1/restore-declaration", ByteArray(0), signer) { o ->
            val sig = o.bytes("sig")
            if (sig.size != 64) throw JsonException("sig: 64 バイトが必要")
            RestoreDeclaration(
                o.restoreHex("server_id"), o.restoreHex("restore_id"), o.restoreHex("base_restore_id"),
                o.nonNegative("head_seq"), o.nonNegative("declared_at"), sig,
            )
        }
        return if (r is ApiResult.Failure && r.error == ApiError.NotFound) ApiResult.Ok(null) else r
    }

    suspend fun sync(since: Long, limit: Int = 200): ApiResult<SyncPage> =
        caller.call("GET", "/v1/sync?since=$since&limit=$limit", ByteArray(0), signer, parse = ::parseSyncPage)

    suspend fun putItem(vaultId: String, itemId: String, baseVersion: Long, blob: ByteArray): ApiResult<PutResult> {
        val body = """{"base_version":$baseVersion,"blob":${Json.quote(Wire.b64(blob))}}""".encodeToByteArray()
        return caller.call("PUT", "/v1/vaults/$vaultId/items/$itemId", body, signer, onConflict = conflict(vaultId, itemId), parse = ::parsePutResult)
    }

    /** `base_version` はクエリで渡す(署名の canonical に含まれる)。 */
    suspend fun deleteItem(vaultId: String, itemId: String, baseVersion: Long): ApiResult<PutResult> =
        caller.call(
            "DELETE", "/v1/vaults/$vaultId/items/$itemId?base_version=$baseVersion", ByteArray(0), signer,
            onConflict = conflict(vaultId, itemId), parse = ::parsePutResult,
        )

    /** 版の降順。 */
    suspend fun itemVersions(vaultId: String, itemId: String): ApiResult<List<ItemRef>> =
        caller.call("GET", "/v1/vaults/$vaultId/items/$itemId/versions", ByteArray(0), signer) { o ->
            o["versions"].list("versions").map { parseItem(it.obj("version"), vaultId, itemId) }
        }

    /** 409: `latest`(最新版)。 */
    private fun conflict(vaultId: String, itemId: String): (Map<String, Any?>) -> ApiError = { root ->
        ApiError.Conflict(parseItem(root["latest"].obj("409 の latest"), vaultId, itemId).version)
    }

    private fun parsePutResult(o: Map<String, Any?>): PutResult {
        val r = PutResult(o.long("version"), o.long("seq"), o.long("created_at"))
        if (r.version < 1 || r.seq < 1) throw JsonException("version / seq は 1 以上")
        return r
    }

    /**
     * [expectVault] / [expectItem] は要求した ID(409 の latest と版の一覧)。応答は ID を省略してもよいが、
     * あれば要求と一致すること。null(同期の変更)なら応答の ID が必須。
     */
    private fun parseItem(o: Map<String, Any?>, expectVault: String?, expectItem: String?): ItemRef {
        val blob = o.bytes("blob")
        val deleted = o.bool("deleted")
        if (deleted && blob.isNotEmpty()) throw JsonException("tombstone の blob は空であること")
        val v = try {
            ItemVersion(o.long("version"), o.long("seq"), blob, deleted, o.uuidOrNull("author_member"), o["created_at"] as? Long)
        } catch (e: IllegalArgumentException) {
            throw JsonException("版が不正")
        }
        val vaultId = if (expectVault == null) o.uuid("vault_id") else (o.uuidOrNull("vault_id") ?: expectVault)
        val itemId = if (expectItem == null) o.uuid("item_id") else (o.uuidOrNull("item_id") ?: expectItem)
        if ((expectVault != null && vaultId != expectVault) || (expectItem != null && itemId != expectItem)) {
            throw JsonException("応答の vault_id / item_id が要求と違う")
        }
        return ItemRef(vaultId, itemId, v)
    }

    private fun parseSyncPage(o: Map<String, Any?>): SyncPage {
        val changes = o["changes"].list("changes").map { c ->
            val m = c.obj("change")
            val seq = m.long("seq")
            when (m.str("kind")) {
                "vault" -> m["vault"].obj("vault").let {
                    SyncChange.Vault(seq, VaultInfo(it.uuid("id"), it.enumStr("kind", VAULT_KINDS), it.bytes("meta_blob"), it.long("created_at")))
                }
                "membership" -> m["membership"].obj("membership").let {
                    SyncChange.Membership(
                        seq,
                        MembershipInfo(it.uuid("vault_id"), it.uuid("member_id"), it.enumStr("role", VAULT_ROLES), it.long("key_generation")),
                    )
                }
                "key_wrap" -> m["key_wrap"].obj("key_wrap").let {
                    SyncChange.KeyWrap(seq, KeyWrapInfo(it.uuid("vault_id"), it.uuid("member_id"), it.long("key_generation"), it.bytes("wrapped_vk")))
                }
                "item" -> SyncChange.Item(seq, parseItem(m["item"].obj("item"), null, null))
                else -> throw JsonException("未知の kind")
            }
        }
        val members = o["members"].list("members").map { x ->
            val m = x.obj("member")
            MemberInfo(
                m.uuid("id"), m.str("display_name"), m.enumStr("role", MEMBER_ROLES), m.str("personal_pk"), m.str("account_auth_pk"),
                m.strOrNull("approval_sig"), m.enumStr("status", MEMBER_STATUSES), m.long("created_at"),
            )
        }
        return SyncPage(
            changes, o.long("cursor"), o.bool("has_more"), o.long("head_seq"), members,
            o.nonNegative("restore_epoch"), o.restoreHex("restore_id"), o.bool("restore_declared"),
        )
    }

    private companion object {
        // 契約(protocol/openapi.yaml)の enum
        val VAULT_KINDS = setOf("personal", "shared")
        val VAULT_ROLES = setOf("editor", "viewer")
        val MEMBER_ROLES = setOf("admin", "member")
        val MEMBER_STATUSES = setOf("pending", "active", "disabled")
    }
}
