package gkx.sync

import gkx.domain.ItemVersion
import gkx.domain.isCanonicalUuid
import gkx.platform.Clock

/** 規約バージョン(`X-GK-Proto`)。2 = M2(共有の保管庫と鍵の世代。ADR-020)。 */
const val CLIENT_PROTO: Int = 2

sealed interface ApiResult<out T> {
    data class Ok<T>(val value: T) : ApiResult<T>
    data class Failure(val error: ApiError) : ApiResult<Nothing>
}

/** API 失敗の種別。UI・同期エンジンはこれで分岐する。 */
sealed interface ApiError {
    /** 409: 最新版(暗号文を含む)。 */
    data class Conflict(val latest: ItemVersion) : ApiError

    /** 409 `stale_key_generation`: 要求の鍵の世代が保管庫の今の世代 [keyGeneration] と違う(別の端末が鍵を作り直した)。 */
    data class StaleKeyGeneration(val keyGeneration: Long) : ApiError

    /** 409 `key_wraps_missing`: メンバーの追加で、版が残っている世代 [keyGenerations] の包みが足りない。 */
    data class KeyWrapsMissing(val keyGenerations: List<Long>) : ApiError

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

    /** この版のアプリが知らない種類・値の変更。適用せずに読み飛ばす(同期全体は止めない)。[kind] は申告された種類。 */
    class Unknown(override val seq: Long, val kind: String) : SyncChange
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
    /** 名簿の今の版(無ければ 0)。保存している版より大きければ `GET /v1/members` を読む。 */
    val rosterVersion: Long = 0,
    /**
     * 自分のアカウントが最後に家族リカバリーで復旧された時刻(Unix 秒)。無い・この項目の無いサーバー・読めない値は null
     * (任意の項目なので、形が違っても同期は止めない)。
     */
    val familyRecoveredAt: Long? = null,
    /** その復旧が取り消された時刻(Unix 秒)。取り消されていない・無い・読めない値は null。 */
    val familyRecoveryUndoneAt: Long? = null,
    /**
     * 家族の進行中の家族リカバリーの要求(契約の `recovery_pending`。ADR-004 改訂 判断 8: 家族の誰かが本人に声をかけられるよう、
     * 全員の応答に載る)。無い・この項目の無いサーバーは空。任意の項目なので、形の違う要素は読み飛ばす(同期は止めない)。
     */
    val recoveryPending: List<RecoveryPendingInfo> = emptyList(),
)

/** 家族の進行中の要求 1 件(契約の `RecoveryPending`。本人と時刻だけ。名前は端末が名簿から引く)。時刻は Unix 秒(サーバーの時計)。 */
class RecoveryPendingInfo(val memberId: String, val requestedAt: Long, val availableAt: Long)

/** `GET /v1/vaults/{vault_id}/items` の 1 ページ(保管庫の現行の版。`item_id` の昇順)。 */
class VaultItemsPage(val items: List<ItemRef>, val hasMore: Boolean)

/** メンバーの追加で添える包み(世代ごとに 1 つ)。 */
class GenerationWrap(val keyGeneration: Long, val wrappedVk: ByteArray)

/** 鍵の作り直しで配る包み(残る人ごとに 1 つ)。 */
class MemberWrap(val memberId: String, val wrappedVk: ByteArray)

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

    /** [keyGeneration] は [blob] を封じた鍵の世代、[resealed] は「内容を変えずに封じ直しただけ」。世代が違えば [ApiError.StaleKeyGeneration]。 */
    suspend fun putItem(
        vaultId: String,
        itemId: String,
        baseVersion: Long,
        blob: ByteArray,
        keyGeneration: Long = 1,
        resealed: Boolean = false,
    ): ApiResult<PutResult> {
        val extra = (if (keyGeneration != 1L) ""","key_generation":$keyGeneration""" else "") + (if (resealed) ""","resealed":true""" else "")
        val body = """{"base_version":$baseVersion,"blob":${Json.quote(Wire.b64(blob))}$extra}""".encodeToByteArray()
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

    // ---- 共有の保管庫(ADR-020。規約バージョン 2) ----

    /** `GET /v1/members`(管理者が署名した名簿)。まだ無ければ(404)`Ok(null)`。形の検査だけを行い、署名は検証しない。 */
    suspend fun getMembers(): ApiResult<gkx.domain.Roster?> {
        val r = caller.call("GET", "/v1/members", ByteArray(0), signer) { o -> parseRoster(o) }
        return if (r is ApiResult.Failure && r.error == ApiError.NotFound) ApiResult.Ok(null) else r
    }

    /** `POST /v1/vaults`。[wrappedVk] は本人宛ての送り主つきの包み(109 バイト)。 */
    suspend fun createVault(vaultId: String, metaBlob: ByteArray, wrappedVk: ByteArray): ApiResult<VaultInfo> {
        val body = """{"id":"$vaultId","meta_blob":${Json.quote(Wire.b64(metaBlob))},"wrapped_vk":${Json.quote(Wire.b64(wrappedVk))}}""".encodeToByteArray()
        return caller.call("POST", "/v1/vaults", body, signer, onConflict = ::sharingConflict) { o -> parseVault(o, vaultId) }
    }

    /** `PUT /v1/vaults/{v}/members/{m}`。追加なら [keyWraps] に対象宛ての包み、権限の変更なら null。 */
    suspend fun putVaultMember(vaultId: String, memberId: String, role: String, keyWraps: List<GenerationWrap>?): ApiResult<MembershipInfo> {
        val wraps = keyWraps?.joinToString(",", ""","key_wraps":[""", "]") {
            """{"key_generation":${it.keyGeneration},"wrapped_vk":${Json.quote(Wire.b64(it.wrappedVk))}}"""
        } ?: ""
        val body = """{"role":${Json.quote(role)}$wraps}""".encodeToByteArray()
        return caller.call("PUT", "/v1/vaults/$vaultId/members/$memberId", body, signer, onConflict = ::sharingConflict) { o ->
            parseMembership(o) ?: throw JsonException("role: 未知の値")
        }
    }

    /** `DELETE /v1/vaults/{v}/members/{m}`(持ち主が外す・本人が抜ける)。応答は保管庫の今の状態。 */
    suspend fun deleteVaultMember(vaultId: String, memberId: String): ApiResult<VaultInfo> =
        caller.call("DELETE", "/v1/vaults/$vaultId/members/$memberId", ByteArray(0), signer, onConflict = ::sharingConflict) { o -> parseVault(o, vaultId) }

    /** `POST /v1/vaults/{v}/rotate`(鍵の作り直し。持ち主だけ)。[keyWraps] は残る全員宛ての新しい世代の包み。 */
    suspend fun rotateVault(
        vaultId: String,
        fromGeneration: Long,
        metaBlob: ByteArray,
        removeMembers: List<String>,
        keyWraps: List<MemberWrap>,
    ): ApiResult<VaultInfo> {
        val wraps = keyWraps.joinToString(",") { """{"member_id":"${it.memberId}","wrapped_vk":${Json.quote(Wire.b64(it.wrappedVk))}}""" }
        val body = ("""{"from_generation":$fromGeneration,"meta_blob":${Json.quote(Wire.b64(metaBlob))},""" +
            """"remove_members":[${removeMembers.joinToString(",") { "\"$it\"" }}],"key_wraps":[$wraps]}""").encodeToByteArray()
        return caller.call("POST", "/v1/vaults/$vaultId/rotate", body, signer, onConflict = ::sharingConflict) { o -> parseVault(o, vaultId) }
    }

    /** `GET /v1/vaults/{v}/items`(途中から入ったメンバーの取り直し)。[after] は前のページの最後の `item_id`。 */
    suspend fun listVaultItems(vaultId: String, after: String? = null, limit: Int = 200): ApiResult<VaultItemsPage> {
        val q = if (after == null) "limit=$limit" else "after=$after&limit=$limit"
        return caller.call("GET", "/v1/vaults/$vaultId/items?$q", ByteArray(0), signer) { o ->
            VaultItemsPage(o["items"].list("items").map { parseItem(it.obj("item"), vaultId, null) }, o.bool("has_more"))
        }
    }

    /** 409: `stale_key_generation`(保管庫の今の世代つき)か、`latest`(最新版)つきの版の競合。 */
    private fun conflict(vaultId: String, itemId: String): (Map<String, Any?>) -> ApiError = { root ->
        if (errorCode(root) == CODE_STALE_KEY_GENERATION) ApiError.StaleKeyGeneration(root.long("key_generation"))
        else ApiError.Conflict(parseItem(root["latest"].obj("409 の latest"), vaultId, itemId).version)
    }

    /** 共有の口の 409。世代の食い違いと包みの不足は本文の値つき、それ以外は [ApiError.BadRequest](409, code)。 */
    private fun sharingConflict(root: Map<String, Any?>): ApiError = when (val code = errorCode(root)) {
        CODE_STALE_KEY_GENERATION -> ApiError.StaleKeyGeneration(root.long("key_generation"))
        "key_wraps_missing" -> ApiError.KeyWrapsMissing(root["key_generations"].list("key_generations").map { it as? Long ?: throw JsonException("key_generations: 整数が必要") })
        else -> ApiError.BadRequest(409, code)
    }

    @Suppress("UNCHECKED_CAST")
    private fun errorCode(root: Map<String, Any?>): String = (root["error"] as? Map<String, Any?>)?.strOrNull("code") ?: "unknown"

    /** 同期の変更の保管庫。無い項目は版 1 の既定値(世代 1・作り直し待ちでない・持ち主なし)で読む。未知の `kind` は null(読み飛ばす)。 */
    private fun parseVaultChange(o: Map<String, Any?>): VaultInfo? {
        val kind = o.str("kind")
        val info = VaultInfo(o.uuid("id"), kind, o.bytes("meta_blob"), o.long("created_at"), o.uuidOrNull("owner_member"), generation(o), o["rotation_pending"] == true)
        return info.takeIf { kind in VAULT_KINDS }
    }

    /** 共有の口の応答の保管庫。応答の ID は要求した [expectId] と一致すること。 */
    private fun parseVault(o: Map<String, Any?>, expectId: String): VaultInfo {
        val info = parseVaultChange(o) ?: throw JsonException("kind: 未知の値")
        if (info.id != expectId) throw JsonException("応答の保管庫の ID が要求と違う")
        return info
    }

    private fun generation(o: Map<String, Any?>): Long =
        if (o["key_generation"] == null) 1L else o.long("key_generation").also { if (it < 1) throw JsonException("key_generation は 1 以上") }

    /** 未知の `role` は null(呼び出し側が読み飛ばす)。 */
    private fun parseMembership(o: Map<String, Any?>): MembershipInfo? {
        val role = o.str("role")
        val info = MembershipInfo(o.uuid("vault_id"), o.uuid("member_id"), role, o.long("key_generation"), o["removed"] == true)
        return if (role in VAULT_ROLES || info.removed) info else null
    }

    private fun parseRoster(o: Map<String, Any?>): gkx.domain.Roster = o.toRoster()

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
        val resealed = o["resealed"] == true
        val v = try {
            ItemVersion(
                o.long("version"), o.long("seq"), blob, deleted, o.uuidOrNull("author_member"), o["created_at"] as? Long,
                generation(o), resealed,
                // 表示用の任意の項目: 封じ直しの版だけ読み、形が合わなければ「無し」に倒す(同期を止めない)
                originalAuthorMember = (o["original_author_member"] as? String)?.takeIf { resealed && isCanonicalUuid(it) },
                originalCreatedAt = (o["original_created_at"] as? Long)?.takeIf { resealed && it > 0 },
            )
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
            // 未知の種類・未知の列挙の値は読み飛ばす(新しいサーバーが足した変更で同期全体を止めない)。形の違反は従来どおり拒否する
            when (val kind = m.str("kind")) {
                "vault" -> parseVaultChange(m["vault"].obj("vault"))?.let { SyncChange.Vault(seq, it) } ?: SyncChange.Unknown(seq, "vault")
                "membership" -> parseMembership(m["membership"].obj("membership"))?.let { SyncChange.Membership(seq, it) }
                    ?: SyncChange.Unknown(seq, "membership")
                "key_wrap" -> m["key_wrap"].obj("key_wrap").let {
                    SyncChange.KeyWrap(
                        seq,
                        KeyWrapInfo(it.uuid("vault_id"), it.uuid("member_id"), it.long("key_generation"), it.bytes("wrapped_vk"), it.uuidOrNull("wrapped_by")),
                    )
                }
                "item" -> SyncChange.Item(seq, parseItem(m["item"].obj("item"), null, null))
                else -> SyncChange.Unknown(seq, kind)
            }
        }
        // メンバーの一覧はサーバーの申告(表示の補助)。未知の役割・状態の人は読み飛ばす(共有の判断には名簿を使う)
        val members = o["members"].list("members").mapNotNull { x ->
            val m = x.obj("member")
            val info = MemberInfo(
                m.uuid("id"), m.str("display_name"), m.str("role"), m.str("personal_pk"), m.str("account_auth_pk"),
                m.strOrNull("approval_sig"), m.str("status"), m.long("created_at"),
            )
            info.takeIf { it.role in MEMBER_ROLES && it.status in MEMBER_STATUSES }
        }
        return SyncPage(
            changes, o.long("cursor"), o.bool("has_more"), o.long("head_seq"), members,
            o.nonNegative("restore_epoch"), o.restoreHex("restore_id"), o.bool("restore_declared"),
            if (o["roster_version"] == null) 0L else o.nonNegative("roster_version"),
            familyRecoveredAt = (o["family_recovered_at"] as? Long)?.takeIf { it > 0 },
            familyRecoveryUndoneAt = (o["family_recovery_undone_at"] as? Long)?.takeIf { it > 0 },
            recoveryPending = (o["recovery_pending"] as? List<*>).orEmpty().mapNotNull { x ->
                val m = x as? Map<*, *> ?: return@mapNotNull null
                val id = (m["member_id"] as? String)?.takeIf { isCanonicalUuid(it) } ?: return@mapNotNull null
                val requested = (m["requested_at"] as? Long)?.takeIf { it > 0 } ?: return@mapNotNull null
                val available = (m["available_at"] as? Long)?.takeIf { it >= requested } ?: return@mapNotNull null
                RecoveryPendingInfo(id, requested, available)
            },
        )
    }

    private companion object {
        // 契約(protocol/openapi.yaml)の enum
        val VAULT_KINDS = setOf("personal", "shared")
        val VAULT_ROLES = setOf("editor", "viewer")
        val MEMBER_ROLES = setOf("admin", "member")
        val MEMBER_STATUSES = setOf("pending", "active", "disabled")
        const val CODE_STALE_KEY_GENERATION = "stale_key_generation"
    }
}

/**
 * 名簿(契約の `Roster`)の JSON を読む。形の検査だけを行い、署名は検証しない(検証は `Roster.verify`)。形が違えば [JsonException]。
 * `GET /v1/members` と、家族リカバリーの `collect` の応答が使う。
 */
fun Map<String, Any?>.toRoster(): gkx.domain.Roster {
    val sig = bytes("sig")
    if (sig.size != 64) throw JsonException("sig: 64 バイトが必要")
    val version = long("version")
    if (version < 1) throw JsonException("version は 1 以上")
    val members = this["members"].list("members").map { x ->
        val m = x.obj("member")
        val pk = m.bytes("personal_pk")
        if (pk.size != 32) throw JsonException("personal_pk: 32 バイトが必要")
        // 未知の状態の人が居る名簿は、署名対象を組み立て直せない(検証できない)ので形の違反として扱う
        val status = gkx.domain.RosterStatus.fromWire(m.str("status")) ?: throw JsonException("status: 未知の値")
        gkx.domain.RosterMember(m.uuid("member_id"), pk, m.str("display_name"), status)
    }
    return gkx.domain.Roster(version, members, sig)
}
