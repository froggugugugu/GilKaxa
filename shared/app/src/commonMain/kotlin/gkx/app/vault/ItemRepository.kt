package gkx.app.vault

import gkx.crypto.SystemRandom
import gkx.crypto.Wipe
import gkx.domain.ItemContent
import gkx.domain.ItemOpenResult
import gkx.domain.ItemSchema
import gkx.domain.KeyHierarchy
import gkx.domain.OpenFailure
import gkx.domain.Permissions
import gkx.domain.VaultAction
import gkx.domain.VaultRole
import gkx.platform.Clock
import gkx.storage.ItemVersionRecord
import gkx.storage.LocalDb
import gkx.storage.OutboxKind
import gkx.storage.VaultKind
import gkx.sync.PendingKind

/** 書き込み権限が無い(閲覧のみのメンバー、またはメンバーでない)。 */
class VaultPermissionException(message: String) : IllegalStateException(message)

class ItemNotFoundException(vaultId: String, itemId: String) : NoSuchElementException("アイテムが無い: $vaultId/$itemId")

/** 個人保管庫がローカルに無い(導入・初回同期が済んでいない)。 */
class NoPersonalVaultException : IllegalStateException("個人保管庫がまだ無い")

/** 復号できなかった理由(content は null になる)。 */
enum class ItemReadFailure {
    /** 自分宛ての保管庫の鍵が無い / 開けない(FR-004)。 */
    NO_VAULT_KEY,

    /** AEAD 検証失敗(鍵違い・AD 不一致 = 入れ替え・改ざん)。 */
    AUTHENTICATION_FAILED,
    UNSUPPORTED_SCHEMA,
    INVALID_CONTENT,
}

/**
 * アイテムの 1 版の表示用の写し。[content] は復号した保存値(失敗か削除版では null で、失敗は [failure])。
 * [updatedAt] は UNIX 秒(サーバー確定前はローカルの作成時刻)。[isPending] は未送信(まだサーバーで確定していない)。
 */
class ItemView(
    val vaultId: String,
    val itemId: String,
    val version: Long,
    val content: ItemContent?,
    val failure: ItemReadFailure?,
    val deleted: Boolean,
    val authorMember: String,
    val updatedAt: Long,
    val isPending: Boolean,
) {
    override fun toString(): String = "ItemView($vaultId/$itemId v$version deleted=$deleted pending=$isPending)"
}

/** 恒久的に拒否されて(403 など)キューに残っている「送信できなかった変更」。UI は T53。 */
class RejectedChange(
    val id: Long,
    val kind: PendingKind,
    val vaultId: String,
    val itemId: String,
    val baseVersion: Long,
    /** サーバー応答のコードなど。平文は入らない。 */
    val reason: String,
    val attempts: Long,
    val createdAt: Long,
)

/**
 * アイテム操作(ログイン・セキュアメモの作成・閲覧・編集・削除・履歴)。ローカル DB が正で、
 * 書き込みはローカル版(seq なし)+ 送信キューに積む。送信は同期エンジンの仕事(オフラインでも閲覧・編集できる。FR-007)。
 * 鍵は [UnlockedSession] から借りる(ロック中は [SessionLockedException])。単一ライター前提。
 *
 * @param newId アイテム ID の生成(UUID 文字列)。既定は暗号用乱数の UUIDv4。
 */
class ItemRepository(
    private val db: LocalDb,
    private val session: UnlockedSession,
    private val clock: Clock,
    private val keys: KeyHierarchy = KeyHierarchy(),
    private val newId: () -> String = ::randomUuid,
) {
    // ---- 書き込み ----

    /** 作成する。[vaultId] を省略すると個人保管庫(既定)。作成したアイテムの ID を返す。 */
    fun create(content: ItemContent, vaultId: String = personalVaultId()): String {
        requireWritable(vaultId, VaultAction.WRITE)
        val itemId = newId()
        append(vaultId, itemId, version = 1, base = 0, kind = OutboxKind.ItemPut, content = content)
        return itemId
    }

    /** 編集する(新しい版として積む)。削除済み・存在しないときは [ItemNotFoundException]。 */
    fun update(vaultId: String, itemId: String, content: ItemContent) {
        requireWritable(vaultId, VaultAction.WRITE)
        val latest = effectiveVersions(vaultId, itemId).lastOrNull()
        if (latest == null || latest.deleted) throw ItemNotFoundException(vaultId, itemId)
        append(vaultId, itemId, latest.version + 1, latest.version, OutboxKind.ItemPut, content)
    }

    /** 削除する(tombstone の版を積む。履歴は残る)。 */
    fun delete(vaultId: String, itemId: String) {
        requireWritable(vaultId, VaultAction.DELETE)
        val latest = effectiveVersions(vaultId, itemId).lastOrNull()
        if (latest == null || latest.deleted) throw ItemNotFoundException(vaultId, itemId)
        append(vaultId, itemId, latest.version + 1, latest.version, OutboxKind.ItemDelete, null)
    }

    // ---- 読み取り ----

    /** 最新版が削除でないアイテム(復号して返す)。[vaultId] を省略すると全保管庫。 */
    fun list(vaultId: String? = null): List<ItemView> {
        val vaults = if (vaultId != null) listOf(vaultId) else db.listVaults().map { it.id }
        return vaults.flatMap { v ->
            db.latestItems(v).map { it.itemId }.sorted().mapNotNull { id -> get(v, id) }
        }
    }

    /** 最新版(未送信を含む)。存在しない・削除済みは null。 */
    fun get(vaultId: String, itemId: String): ItemView? {
        session.touch()
        val latest = effectiveVersions(vaultId, itemId).lastOrNull() ?: return null
        return if (latest.deleted) null else view(latest)
    }

    /** 履歴(新しい版が先頭)。削除の版も含む。確定版と未送信のローカル版を含み、復号して返す。 */
    fun history(vaultId: String, itemId: String): List<ItemView> {
        session.touch()
        return effectiveVersions(vaultId, itemId).asReversed().map { view(it) }
    }

    /** 恒久的に拒否されて送れなかった変更(キューに残っている)。古い順。 */
    fun rejectedChanges(): List<RejectedChange> =
        db.outbox.all().filter { it.lastError != null }.map {
            RejectedChange(
                it.id,
                if (it.kind == OutboxKind.ItemPut) PendingKind.PUT else PendingKind.DELETE,
                it.vaultId, it.itemId, it.baseVersion, it.lastError!!, it.attempts, it.createdAt,
            )
        }

    /** 個人保管庫の ID(自分がメンバーである個人保管庫)。無ければ [NoPersonalVaultException]。 */
    fun personalVaultId(): String =
        db.listVaults().firstOrNull { v ->
            v.kind == VaultKind.Personal && db.listMemberships(v.id).any { it.memberId == session.memberId }
        }?.id ?: throw NoPersonalVaultException()

    // ---- 内部 ----

    private fun nowSeconds(): Long = clock.nowEpochMillis() / 1000

    private fun requireWritable(vaultId: String, action: VaultAction) {
        session.touch()
        val role = db.listMemberships(vaultId).firstOrNull { it.memberId == session.memberId }
            ?.let { VaultRole.fromWire(it.role.wire) }
            ?: throw VaultPermissionException("この保管庫のメンバーではない: $vaultId")
        if (!Permissions.allows(role, action)) throw VaultPermissionException("この保管庫では編集できない(閲覧のみ)")
    }

    /**
     * 確定版 + 「確定済みの最大の版より新しい」未送信のローカル版(版の昇順)。
     * 同じ版番号を他端末に取られて置き換わった古い未送信行は、ここで見えなくなる。
     */
    private fun effectiveVersions(vaultId: String, itemId: String): List<ItemVersionRecord> {
        val all = db.itemHistory(vaultId, itemId)
        val maxConfirmed = all.filter { it.seq != null }.maxOfOrNull { it.version } ?: 0L
        return all.filter { it.seq != null || it.version > maxConfirmed }.sortedBy { it.version }
    }

    private fun append(vaultId: String, itemId: String, version: Long, base: Long, kind: OutboxKind, content: ItemContent?) {
        val blob = if (content == null) {
            ByteArray(0)
        } else {
            val vk = session.vaultKeyFrom(db, vaultId) ?: throw VaultPermissionException("保管庫の鍵が開けない: $vaultId")
            ItemSchema.encode(content) // 検証だけ先に(不正は IllegalArgumentException。DB は触らない)
                .also { Wipe.wipe(it) }
            keys.sealItem(vk, vaultId, itemId, version, content).blob
        }
        val now = nowSeconds()
        db.transaction {
            db.putItemVersion(
                ItemVersionRecord(vaultId, itemId, version, null, blob, deleted = content == null, session.memberId, now),
            )
            db.outbox.enqueue(kind, vaultId, itemId, base, blob, now)
        }
    }

    private fun view(r: ItemVersionRecord): ItemView {
        var content: ItemContent? = null
        var failure: ItemReadFailure? = null
        if (!r.deleted) {
            val vk = session.vaultKeyFrom(db, r.vaultId)
            if (vk == null) {
                failure = ItemReadFailure.NO_VAULT_KEY
            } else {
                when (val o = keys.openItem(vk, r.vaultId, r.itemId, r.version, ItemSchema.CURRENT, r.blob)) {
                    is ItemOpenResult.Opened -> content = o.content
                    is ItemOpenResult.Failed -> failure = when (o.reason) {
                        OpenFailure.AUTHENTICATION_FAILED -> ItemReadFailure.AUTHENTICATION_FAILED
                        OpenFailure.UNSUPPORTED_SCHEMA -> ItemReadFailure.UNSUPPORTED_SCHEMA
                        OpenFailure.INVALID_CONTENT -> ItemReadFailure.INVALID_CONTENT
                    }
                }
            }
        }
        return ItemView(r.vaultId, r.itemId, r.version, content, failure, r.deleted, r.authorMember, r.createdAt, r.seq == null)
    }
}

/** UUIDv4 の文字列(暗号用乱数)。アイテム ID は AD に 16 バイトで入るので UUID 形式にする。 */
internal fun randomUuid(): String {
    val b = SystemRandom.nextBytes(16)
    b[6] = ((b[6].toInt() and 0x0f) or 0x40).toByte()
    b[8] = ((b[8].toInt() and 0x3f) or 0x80).toByte()
    val h = b.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
    return "${h.substring(0, 8)}-${h.substring(8, 12)}-${h.substring(12, 16)}-${h.substring(16, 20)}-${h.substring(20)}"
}
