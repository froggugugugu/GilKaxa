package gkx.storage

import gkx.domain.SeqOwner

/**
 * storage 内の最小の値型。暗号文(BLOB)・版・ID だけを持ち、復号は上位層の責務。
 * T33 で `domain` の型(VaultId / ItemId / 暗号文ラッパー等)が決まったら、そちらに寄せる。
 */
enum class VaultKind(val wire: String) {
    Personal("personal"),
    Shared("shared"),
    ;

    companion object {
        fun fromWire(s: String): VaultKind = entries.first { it.wire == s }
    }
}

enum class MemberRole(val wire: String) {
    Editor("editor"),
    Viewer("viewer"),
    ;

    companion object {
        fun fromWire(s: String): MemberRole = entries.first { it.wire == s }
    }
}

class VaultRecord(val id: String, val kind: VaultKind, val metaBlob: ByteArray, val createdAt: Long)

data class MembershipRecord(val vaultId: String, val memberId: String, val role: MemberRole, val keyGeneration: Long)

class KeyWrapRecord(val vaultId: String, val memberId: String, val keyGeneration: Long, val wrappedVk: ByteArray)

/** アイテムの 1 版。[blob] は nonce ‖ ct ‖ tag の暗号文(tombstone は空)。[seq] は未送信の版では null。 */
class ItemVersionRecord(
    val vaultId: String,
    val itemId: String,
    val version: Long,
    val seq: Long?,
    val blob: ByteArray,
    val deleted: Boolean,
    val authorMember: String,
    val createdAt: Long,
)

data class SyncState(val cursor: Long, val lastSyncedAt: Long?, val termsVersion: Long?)

enum class OutboxKind(val wire: String) {
    ItemPut("item_put"),
    ItemDelete("item_delete"),
    ;

    companion object {
        fun fromWire(s: String): OutboxKind = entries.first { it.wire == s }
    }
}

/** 未送信の変更。[payload] は送信する暗号文(delete は空)。 */
class OutboxEntry(
    val id: Long,
    val kind: OutboxKind,
    val vaultId: String,
    val itemId: String,
    val baseVersion: Long,
    val payload: ByteArray,
    val createdAt: Long,
    val attempts: Long,
    val lastError: String?,
)

open class StorageException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * 保存しようとした版の seq を、別の (保管庫, アイテム, 版) がすでに使っている。
 * seq はサーバー全体で一意なので、サーバーが履歴を作り替えた疑いがある(ロールバック警告として扱う)。既存の行は変更しない。
 */
class SeqConflictException(val seq: Long, val existing: SeqOwner) :
    StorageException("seq $seq は別の版がすでに使っている")
