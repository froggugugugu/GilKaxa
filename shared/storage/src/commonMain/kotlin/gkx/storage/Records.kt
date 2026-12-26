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

/**
 * 保管庫。[ownerMember] は持ち主(持ち主なし・版 2 より前に受けた行は null)、[keyGeneration] は鍵の今の世代、
 * [rotationPending] は「メンバーが外れたあと、まだ鍵を作り直していない」。
 * [ownerChanged] / [previousOwner](持ち主が変わったことをまだ知らせていない印)と [needsBackfill](現行の版の取り直しが未了)は
 * 端末だけが持つ印で、[LocalDb.putVault] では変わらない([LocalDb.setOwnerChanged] / [LocalDb.setNeedsBackfill])。
 */
class VaultRecord(
    val id: String,
    val kind: VaultKind,
    val metaBlob: ByteArray,
    val createdAt: Long,
    val ownerMember: String? = null,
    val keyGeneration: Long = 1,
    val rotationPending: Boolean = false,
    val ownerChanged: Boolean = false,
    val previousOwner: String? = null,
    val needsBackfill: Boolean = false,
)

data class MembershipRecord(val vaultId: String, val memberId: String, val role: MemberRole, val keyGeneration: Long)

/** 保管庫の鍵の包み。[wrappedBy] は送り主(個人の保管庫の匿名の包みは null)。 */
class KeyWrapRecord(val vaultId: String, val memberId: String, val keyGeneration: Long, val wrappedVk: ByteArray, val wrappedBy: String? = null)

/** 保存した名簿の 1 人。[status] は `active` / `disabled`。 */
class RosterMemberRecord(val memberId: String, val personalPk: ByteArray, val displayName: String, val status: String)

/** 保存した名簿(検証できたものだけ)。[version] が 0 なら未受領([sig] は null・[members] は空)。 */
class RosterRecord(val version: Long, val sig: ByteArray?, val members: List<RosterMemberRecord>)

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
    /** この版を封じた鍵の世代。 */
    val keyGeneration: Long = 1,
    /** 内容を変えずに封じ直しただけの版(サーバーの申告。内容が同じかは上位層が確かめる)。 */
    val resealed: Boolean = false,
    /** 封じ直しの版だけ: 最後に内容を変えた版の更新者と日時(サーバーの申告。表示用。無ければ null)。 */
    val originalAuthorMember: String? = null,
    val originalCreatedAt: Long? = null,
)

/** [proto] はカーソルを作った規約バージョン。 */
data class SyncState(val cursor: Long, val lastSyncedAt: Long?, val termsVersion: Long?, val proto: Long = 1)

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
    val keyGeneration: Long = 1,
    val resealed: Boolean = false,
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
    val keyGeneration: Long = 1,
    val resealed: Boolean = false,
)
