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

/** 再同期の段階(ARCH 付録 B.3a「巻き戻しと送り直し」の 5。途中で止まったら次の同期で続きから行うために保存する)。 */
enum class ResyncPhase(val wire: String) {
    /** 通常の同期。 */
    None("none"),

    /** 巻き戻した(退避とカーソルの更新は済み)。サーバーの末尾までの pull が未完了。 */
    Pulling("pulling"),

    /** pull は完了し、退避が残っている。送り直しの計画(app 層)が未完了。 */
    Replan("replan"),
    ;

    companion object {
        fun fromWire(s: String): ResyncPhase = entries.first { it.wire == s }
    }
}

/**
 * サーバー復元の受け入れに関する端末の保存値(付録 B.3a「端末の受け入れ条件」)。
 * [restoreId] が null なら未設定(この機能より前のビルド・導入直後)。[declaredAtFloor] も未設定なら null。
 * [declaredRestoreId] は宣言を検証して記録済みの `restore_id`(同じ系統で後から宣言を記録したかの判定)。
 */
data class RestoreState(
    val restoreId: String?,
    val restoreHeadSeq: Long,
    val declaredAtFloor: Long?,
    val declaredRestoreId: String?,
    val phase: ResyncPhase,
)

/** 退避した版の扱い(app 層の送り直しの計画が更新する)。 */
enum class OrphanState(val wire: String) {
    /** 未処理。 */
    Pending("pending"),

    /** 送り直しを Outbox に入れた。 */
    Resent("resent"),

    /** 送り直さず、アイテムに印を付けた(利用者が履歴から選ぶ)。 */
    Marked("marked"),
    ;

    companion object {
        fun fromWire(s: String): OrphanState = entries.first { it.wire == s }
    }
}

/** 復元前の版(`restore_orphan`)。[restoreId] は退避を起こした(受け入れた)系統。暗号文・版番号は元のまま。 */
class RestoreOrphanRecord(
    val id: Long,
    val restoreId: String,
    val vaultId: String,
    val itemId: String,
    val version: Long,
    val seq: Long,
    val blob: ByteArray,
    val deleted: Boolean,
    val authorMember: String,
    val createdAt: Long,
    val orphanedAt: Long,
    val state: OrphanState,
)
