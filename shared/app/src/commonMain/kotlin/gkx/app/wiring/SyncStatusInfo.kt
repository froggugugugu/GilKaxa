package gkx.app.wiring

import gkx.sync.SyncStatus
import gkx.sync.UpdateKind

/**
 * 同期の状態の種類(`gkx.sync.SyncStatus` の各 case と 1 対 1。ただし `AuthFailed` のうち 401 `device_revoked` だけは
 * [DEVICE_REVOKED] に分ける: 管理者が端末を無効化したので、再試行しても直らず、利用者には別の案内が要る)。
 */
enum class SyncStatusKind {
    NEVER_SYNCED,
    SYNCING,
    IDLE,
    INCOMPLETE,
    AWAITING_APPROVAL,
    MEMBER_DISABLED,
    OFFLINE,
    UPDATE_REQUIRED,
    TLS_PIN_MISMATCH,
    AUTH_FAILED,

    /** この端末が管理者に無効化された(401 `device_revoked`)。自動の同期は止める。再度招待を受けて導入し直す。 */
    DEVICE_REVOKED,
    ROLLBACK_SUSPECTED,
    RESTORE_PENDING,
    FAILED,
}

/** 「更新が必要」の向き。 */
enum class UpdateTarget {
    /** 「アプリの更新が必要」(このアプリが古い)。 */
    APP,

    /** 「サーバーの更新が必要」(このアプリが新しすぎる。FR-013)。 */
    SERVER,
}

/**
 * 同期の状態の平坦な形(Swift 向け)。`SyncStatus` の sealed の各 case は Swift から見分けられないので、[kind] と値の項目に写す。
 * 使わない項目は 0 / null。
 *
 * - [lastSyncedAtMillis]: [SyncStatusKind.IDLE] / [SyncStatusKind.INCOMPLETE] の最終同期時刻(Unix ミリ秒)
 * - [rejected] / [deferred]: [SyncStatusKind.INCOMPLETE] の件数
 * - [rollbackReason]: [SyncStatusKind.ROLLBACK_SUSPECTED] の理由(`RestoreRejectReason.wire`。例 `head_seq_regress`)
 * - [updateTarget] / [serverProto] / [minProto]: [SyncStatusKind.UPDATE_REQUIRED]
 * - [detail]: 表示・ログ用の説明(秘密を含まない)。OFFLINE の理由、AUTH_FAILED / DEVICE_REVOKED のコード、ROLLBACK_SUSPECTED の説明、FAILED の文言
 */
class SyncStatusInfo(
    val kind: SyncStatusKind,
    val lastSyncedAtMillis: Long?,
    val rejected: Int,
    val deferred: Int,
    val rollbackReason: String?,
    val updateTarget: UpdateTarget?,
    val serverProto: Int,
    val minProto: Int,
    val detail: String?,
) {
    override fun equals(other: Any?): Boolean =
        other is SyncStatusInfo && kind == other.kind && lastSyncedAtMillis == other.lastSyncedAtMillis && rejected == other.rejected &&
            deferred == other.deferred && rollbackReason == other.rollbackReason && updateTarget == other.updateTarget &&
            serverProto == other.serverProto && minProto == other.minProto && detail == other.detail

    override fun hashCode(): Int = listOf(kind, lastSyncedAtMillis, rejected, deferred, rollbackReason, updateTarget, serverProto, minProto, detail).hashCode()

    override fun toString(): String = "SyncStatusInfo($kind)"

    companion object {
        /** サーバーが無効化された端末に返す 401 のコード(`protocol/openapi.yaml`)。 */
        internal const val CODE_DEVICE_REVOKED = "device_revoked"

        internal fun of(s: SyncStatus): SyncStatusInfo {
            fun info(
                kind: SyncStatusKind,
                last: Long? = null,
                rejected: Int = 0,
                deferred: Int = 0,
                rollback: String? = null,
                target: UpdateTarget? = null,
                serverProto: Int = 0,
                minProto: Int = 0,
                detail: String? = null,
            ) = SyncStatusInfo(kind, last, rejected, deferred, rollback, target, serverProto, minProto, detail)
            return when (s) {
                SyncStatus.NeverSynced -> info(SyncStatusKind.NEVER_SYNCED)
                SyncStatus.Syncing -> info(SyncStatusKind.SYNCING)
                is SyncStatus.Idle -> info(SyncStatusKind.IDLE, last = s.lastSyncedAtMillis)
                is SyncStatus.Incomplete -> info(SyncStatusKind.INCOMPLETE, last = s.lastSyncedAtMillis, rejected = s.rejected, deferred = s.deferred)
                SyncStatus.AwaitingApproval -> info(SyncStatusKind.AWAITING_APPROVAL)
                SyncStatus.MemberDisabled -> info(SyncStatusKind.MEMBER_DISABLED)
                is SyncStatus.Offline -> info(SyncStatusKind.OFFLINE, detail = s.reason)
                is SyncStatus.UpdateRequired -> info(
                    SyncStatusKind.UPDATE_REQUIRED,
                    target = if (s.kind == UpdateKind.SERVER) UpdateTarget.SERVER else UpdateTarget.APP,
                    serverProto = s.serverProto, minProto = s.minProto,
                )
                SyncStatus.TlsPinMismatch -> info(SyncStatusKind.TLS_PIN_MISMATCH)
                is SyncStatus.AuthFailed ->
                    info(if (s.code == CODE_DEVICE_REVOKED) SyncStatusKind.DEVICE_REVOKED else SyncStatusKind.AUTH_FAILED, detail = s.code)
                is SyncStatus.RollbackSuspected -> info(SyncStatusKind.ROLLBACK_SUSPECTED, rollback = s.kind.wire, detail = s.reason)
                SyncStatus.RestorePending -> info(SyncStatusKind.RESTORE_PENDING)
                is SyncStatus.Failed -> info(SyncStatusKind.FAILED, detail = s.message)
            }
        }
    }
}
