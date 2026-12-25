package gkx.domain

import gkx.crypto.RosterEntry
import gkx.crypto.SignedMessages
import gkx.crypto.Signer
import gkx.crypto.VaultKeyWrapOpen
import gkx.crypto.VaultKeyWrapV2

/** 名簿での状態(ADR-020 判断 3)。承認待ちの人は名簿に載らない。 */
enum class RosterStatus(val wire: String) {
    ACTIVE("active"),
    DISABLED("disabled"),
    ;

    companion object {
        fun fromWire(s: String): RosterStatus? = entries.firstOrNull { it.wire == s }
    }
}

/** 名簿の 1 人。[personalPk] は X25519 の公開鍵(32 バイト)。 */
class RosterMember(val memberId: String, val personalPk: ByteArray, val displayName: String, val status: RosterStatus) {
    override fun toString(): String = "RosterMember($memberId, ${status.wire})"
}

/** 管理者が署名したメンバーの名簿。[signature] は Ed25519(64 バイト)。検証は [verify]。 */
class Roster(val version: Long, val members: List<RosterMember>, val signature: ByteArray) {
    fun member(memberId: String): RosterMember? = members.firstOrNull { it.memberId == memberId }

    /**
     * 固定済みの管理者署名公開鍵 [adminSignPk] と `server_id` [pinnedServerId] で署名を確かめる。
     * 形が不正な名簿(ID の重複・正規形でない ID・公開鍵の長さ違い)は false(例外にしない。サーバー由来の値のため)。
     */
    fun verify(pinnedServerId: String, adminSignPk: ByteArray): Boolean {
        val message = try {
            signedMessage(pinnedServerId, version, members)
        } catch (e: IllegalArgumentException) {
            return false
        }
        return Signer.verify(signature, message, adminSignPk)
    }

    companion object {
        /** 署名対象(ベクタ `member_roster` の `sign`)。形が不正なら [IllegalArgumentException]。 */
        fun signedMessage(serverId: String, version: Long, members: List<RosterMember>): ByteArray =
            SignedMessages.memberRoster(serverId, version, members.map { RosterEntry(it.memberId, it.personalPk, it.displayName, it.status.wire) })

        /** 管理者の端末が新しい版に署名する。[adminSignSecretKey] は libsodium 形式の 64 バイト。 */
        fun sign(serverId: String, version: Long, members: List<RosterMember>, adminSignSecretKey: ByteArray): Roster {
            val sorted = members.sortedBy { it.memberId }
            return Roster(version, sorted, Signer.sign(signedMessage(serverId, version, sorted), adminSignSecretKey))
        }
    }
}

/** 名簿を受け入れない理由。[wire] はベクタ `member_roster.json` の `reason`。 */
enum class RosterRejectReason(val wire: String) {
    SERVER_ID_MISMATCH("server_id_mismatch"),
    BAD_SIGNATURE("bad_signature"),
    ROSTER_ROLLBACK("roster_rollback"),
    ROSTER_VERSION_REUSED("roster_version_reused"),
}

sealed interface RosterDecision {
    /** 受け入れて保存値を置き換える。 */
    data object Accept : RosterDecision

    /** 受け入れ済みと同じ版・同じ署名(読み直し)。何も変えない。 */
    data object Unchanged : RosterDecision
    data class Reject(val reason: RosterRejectReason) : RosterDecision
}

/**
 * 名簿の受け入れ判定(ベクタ `member_roster` の `acceptance`)。純粋関数。検査の順は server_id → 署名 → 版。
 * 版が受け入れ済み([acceptedVersion]。無ければ 0)より小さければ拒否、大きければ受け入れ、同じなら署名が同じときだけ「変化なし」。
 */
object RosterAcceptance {
    fun decide(
        pinnedServerId: String,
        serverId: String,
        version: Long,
        acceptedVersion: Long,
        signatureVerifies: Boolean,
        sameSignatureAsAccepted: Boolean,
    ): RosterDecision = when {
        serverId != pinnedServerId -> RosterDecision.Reject(RosterRejectReason.SERVER_ID_MISMATCH)
        !signatureVerifies -> RosterDecision.Reject(RosterRejectReason.BAD_SIGNATURE)
        version < acceptedVersion -> RosterDecision.Reject(RosterRejectReason.ROSTER_ROLLBACK)
        version > acceptedVersion -> RosterDecision.Accept
        sameSignatureAsAccepted -> RosterDecision.Unchanged
        else -> RosterDecision.Reject(RosterRejectReason.ROSTER_VERSION_REUSED)
    }
}

/** 包みを使わない理由。[wire] はベクタ `member_roster.json` の `wrap_sender` の `reason`。 */
enum class WrapRejectReason(val wire: String) {
    SENDER_NOT_IN_ROSTER("sender_not_in_roster"),
    SENDER_CHANGED("sender_changed"),
    SENDER_NOT_OWNER("sender_not_owner"),
    SENDER_DISABLED("sender_disabled"),
}

sealed interface WrapSenderDecision {
    /** まだ受け入れていない包みを受け入れる(呼び出し側は、世代と送り主を記録する)。 */
    data object Accept : WrapSenderDecision

    /** 受け入れ済みの世代。受け入れたときと同じ送り主なので使う。 */
    data object Use : WrapSenderDecision
    data class Reject(val reason: WrapRejectReason) : WrapSenderDecision
}

/**
 * 保管庫の鍵の包み(送り主つき)を使ってよいかの判定(ADR-020「2026-12-25 セキュリティ監査を受けた具体化」。
 * ベクタ `member_roster` の `wrap_sender`)。純粋関数。
 *
 * - 送り主が名簿に居ない([senderStatus] が null)なら使わない。
 * - その世代を受け入れ済み([acceptedSenderSame] が null でない)なら、受け入れたときと同じ送り主のときだけ使う
 *   (送り主が後から `disabled` になっても使う)。
 * - まだ受け入れていない包みは、送り主が `active` なら今の持ち主のときだけ、`disabled` なら過去の世代のときだけ受け入れる。
 */
object WrapSenderRule {
    fun decide(
        wrapGeneration: Long,
        vaultGeneration: Long,
        senderStatus: RosterStatus?,
        senderIsOwner: Boolean,
        acceptedSenderSame: Boolean?,
    ): WrapSenderDecision {
        if (senderStatus == null) return WrapSenderDecision.Reject(WrapRejectReason.SENDER_NOT_IN_ROSTER)
        if (acceptedSenderSame != null) {
            return if (acceptedSenderSame) WrapSenderDecision.Use else WrapSenderDecision.Reject(WrapRejectReason.SENDER_CHANGED)
        }
        return when (senderStatus) {
            RosterStatus.ACTIVE ->
                if (senderIsOwner) WrapSenderDecision.Accept else WrapSenderDecision.Reject(WrapRejectReason.SENDER_NOT_OWNER)
            RosterStatus.DISABLED ->
                if (wrapGeneration < vaultGeneration) WrapSenderDecision.Accept else WrapSenderDecision.Reject(WrapRejectReason.SENDER_DISABLED)
        }
    }
}

sealed interface GenerationDecision {
    data object Accept : GenerationDecision
    data object Unchanged : GenerationDecision

    /** 受け入れ済みより小さい世代(逆行)。[REASON] はベクタの `reason`。 */
    data object Reject : GenerationDecision {
        const val REASON = "generation_rollback"
    }
}

/** 同期で受けた保管庫の世代を端末が受け入れるか(ベクタ `key_rotation` の `device_generation`)。世代は増えるだけ。 */
object KeyGenerationRule {
    fun decide(knownGeneration: Long, incomingGeneration: Long): GenerationDecision = when {
        incomingGeneration < knownGeneration -> GenerationDecision.Reject
        incomingGeneration == knownGeneration -> GenerationDecision.Unchanged
        else -> GenerationDecision.Accept
    }
}

/** 版の並びの判定に要る項目だけ([ResealHistory] の入力)。 */
data class VersionGeneration(val version: Long, val keyGeneration: Long, val resealed: Boolean, val deleted: Boolean)

/**
 * 封じ直しの版の扱い(ADR-020 判断 5。ベクタ `key_rotation` の `history`)。
 * [displayedVersion] は更新者・更新日時の表示に使う版(封じ直しでない最新の版)。[needsReseal] は、最新の版が古い世代で、削除済みでない。
 */
data class ResealSummary(val headVersion: Long, val displayedVersion: Long, val needsReseal: Boolean)

object ResealHistory {
    /** [versions] は 1 アイテムの版(順不同でよい。空なら null)。 */
    fun summarize(vaultGeneration: Long, versions: List<VersionGeneration>): ResealSummary? {
        val sorted = versions.sortedBy { it.version }
        val head = sorted.lastOrNull() ?: return null
        val displayed = sorted.lastOrNull { !it.resealed } ?: sorted.first()
        return ResealSummary(head.version, displayed.version, !head.deleted && head.keyGeneration < vaultGeneration)
    }
}

/**
 * 更新者・更新日時の判定に要る項目(1 つの版)。[resealed] は「封じ直しとして数える」版。元の更新者と日時は、封じ直しの版に
 * サーバーが付ける申告(対で入る。古いサーバーの封じ直しには無い)。
 */
data class VersionAuthorship(
    val authorMember: String,
    val createdAt: Long,
    val resealed: Boolean = false,
    val originalAuthorMember: String? = null,
    val originalCreatedAt: Long? = null,
) {
    val hasOriginal: Boolean get() = resealed && originalAuthorMember != null && originalCreatedAt != null
}

/** 表示する更新者と更新日時(Unix 秒)。 */
data class UpdatedBy(val authorMember: String, val updatedAt: Long)

/** 封じ直しの版の、元の更新者と日時(ADR-020 判断 5。ベクタ `item_retention` の `display` と `server_reseal`)。 */
object ResealAuthorship {
    /**
     * 端末の表示: [versions] は端末に有る版(昇順。最後が現行値。空なら null)。現行値が封じ直しでなければその版の値。封じ直しなら
     * 元の値、元の値が無ければ(古いサーバーの封じ直し)残っている封じ直しでない最新の版の値、それも無ければその版の値。
     */
    fun displayed(versions: List<VersionAuthorship>): UpdatedBy? {
        val head = versions.lastOrNull() ?: return null
        if (head.hasOriginal) return UpdatedBy(head.originalAuthorMember!!, head.originalCreatedAt!!)
        val shown = if (head.resealed) versions.lastOrNull { !it.resealed } ?: head else head
        return UpdatedBy(shown.authorMember, shown.createdAt)
    }

    /** サーバーが封じ直しの版に持たせる値: 封じ直す前の最新版 [head] の元の値を引き継ぎ、無ければその版の更新者と日時。 */
    fun originalFor(head: VersionAuthorship): UpdatedBy =
        if (head.hasOriginal) UpdatedBy(head.originalAuthorMember!!, head.originalCreatedAt!!) else UpdatedBy(head.authorMember, head.createdAt)
}

/** サーバーの書き込みの判定の結果([ServerWriteRule]。権限を通った後)。 */
sealed interface ServerWriteOutcome {
    data class Ok(val version: Long, val storedKeyGeneration: Long, val storedResealed: Boolean) : ServerWriteOutcome
    data object NotFound : ServerWriteOutcome
    data object VersionConflict : ServerWriteOutcome

    /** [keyGeneration] は保管庫の今の世代。 */
    data class StaleKeyGeneration(val keyGeneration: Long) : ServerWriteOutcome
    data object BadRequest : ServerWriteOutcome
}

/**
 * サーバーの書き込みの判定の参照モデル(ADR-020 判断 4 / 5。ベクタ `key_rotation` の `server_write`)。権限(403)を通った後の順:
 * 存在(404)→ `base_version`(409)→ 世代(409 `stale_key_generation`)→ 封じ直しの印(400)。
 * 端末側の模擬サーバー(`LoopbackServer`)が使う。[headVersion] が 0 ならアイテムはまだ無い。
 */
object ServerWriteRule {
    fun decide(
        headVersion: Long,
        headDeleted: Boolean,
        headKeyGeneration: Long,
        baseVersion: Long,
        vaultGeneration: Long,
        keyGeneration: Long,
        resealed: Boolean,
        delete: Boolean,
    ): ServerWriteOutcome {
        if (headVersion == 0L && (baseVersion != 0L || delete)) return ServerWriteOutcome.NotFound
        if (baseVersion != headVersion) return ServerWriteOutcome.VersionConflict
        if (delete) {
            // tombstone は暗号文を持たないので世代を確かめない。版には保管庫の今の世代が入る
            return if (headDeleted) ServerWriteOutcome.NotFound else ServerWriteOutcome.Ok(headVersion + 1, vaultGeneration, false)
        }
        if (keyGeneration != vaultGeneration) return ServerWriteOutcome.StaleKeyGeneration(vaultGeneration)
        if (resealed && (headVersion == 0L || headDeleted || headKeyGeneration >= vaultGeneration)) return ServerWriteOutcome.BadRequest
        return ServerWriteOutcome.Ok(headVersion + 1, keyGeneration, resealed)
    }
}

/** 送り主つきの包みを開いた結果([KeyHierarchy.openVaultKeyV2])。 */
sealed interface VaultKeyV2Open {
    class Opened(val key: VaultKey) : VaultKeyV2Open

    /** 箱が開かない(送り主違い・宛先違い・改ざん・長さ違い)。 */
    data object BoxOpenFailed : VaultKeyV2Open

    /** 箱は開いたが、保管庫 ID・世代が違う(別の包みの流用)。 */
    data object ContextMismatch : VaultKeyV2Open
}

internal fun VaultKeyWrapOpen.toDomain(): VaultKeyV2Open = when (this) {
    is VaultKeyWrapOpen.Opened -> VaultKeyV2Open.Opened(VaultKey(vaultKey))
    VaultKeyWrapOpen.BoxOpenFailed -> VaultKeyV2Open.BoxOpenFailed
    VaultKeyWrapOpen.ContextMismatch -> VaultKeyV2Open.ContextMismatch
}

/** 送り主つきの包みの長さ(109 バイト)。M1 の匿名の包み(80 バイト)と区別するのに使う。 */
const val VAULT_KEY_WRAP_V2_SIZE: Int = VaultKeyWrapV2.SIZE
