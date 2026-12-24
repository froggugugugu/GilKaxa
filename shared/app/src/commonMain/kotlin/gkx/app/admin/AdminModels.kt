package gkx.app.admin

import gkx.sync.ApiError

/** 管理操作の失敗の種別。UI はこれで文言を選ぶ。 */
sealed interface AdminError {
    /** 管理者ではない(クライアント側の判定、またはサーバーの 403)。 */
    data object NotAdmin : AdminError

    /** この端末に管理者の署名鍵が無い(管理者の新端末登録で復元する。A-01)。 */
    data object AdminKeyUnavailable : AdminError

    /** 自分に残った最後の有効な端末は無効化できない(403 `last_active_device`)。 */
    data object LastActiveDevice : AdminError

    data object NotFound : AdminError

    /** 承認待ちではない(承認済み・無効)。 */
    data object NotPending : AdminError

    /** 管理者が確認した指紋の単語列と、サーバーが今返している公開鍵の指紋が違う(公開鍵のすり替えの疑い)。 */
    data object FingerprintMismatch : AdminError

    /** サーバーは一度も復元されていない(`restore_epoch` = 0。409 `not_restored`)。宣言するものが無い。 */
    data object NotRestored : AdminError

    /**
     * 宣言の内容がサーバーの現在の復元と一致しない(409 `restore_mismatch`)、または確認コードを計算した後に
     * サーバーの復元の値が変わった。画面を取り直して確認コードを見比べ直す。
     */
    data object RestoreMismatch : AdminError

    /** 管理者が確かめた確認コードが、端末が計算した確認コードと違う(承認していない宣言には署名しない)。 */
    data object ConfirmCodeMismatch : AdminError

    /** 管理画面の `server_id` が端末の固定値と違う(別のサーバー)。 */
    data object ServerIdMismatch : AdminError

    /**
     * 名簿(管理者署名のメンバーの一覧。ADR-020 判断 3)を作れない: 端末の名簿が読めない・検証できない([reason] は
     * `missing` / `bad_signature` / `roster_rollback` など)、または版の競合が続いた(`version_conflict`)。同期してやり直す。
     */
    data class RosterUnavailable(val reason: String) : AdminError

    /** 管理者は家族から削除できない(409 `cannot_disable_admin`)。 */
    data object CannotDisableAdmin : AdminError

    data class InvalidInput(val field: String) : AdminError
    data class Api(val error: ApiError) : AdminError
}

sealed interface AdminResult<out T> {
    data class Ok<T>(val value: T) : AdminResult<T>
    data class Err(val error: AdminError) : AdminResult<Nothing>
}

internal fun adminErr(e: AdminError): AdminResult.Err = AdminResult.Err(e)

/** `POST /v1/admin/invites` の応答。トークンは平文でこの応答にしか出ない。 */
class CreatedInvite(val token: String, val expiresAt: Long) {
    override fun toString(): String = "CreatedInvite(token=<redacted>, expiresAt=$expiresAt)"
}

enum class MemberState { PENDING, ACTIVE, DISABLED }

/** 持ち主の居ない共有の保管庫([memberIds] は指名できる相手)。保管庫の名前・中身は管理者には見えない。 */
class OwnerlessVault(val vaultId: String, val memberIds: List<String>)

/** メンバーディレクトリの 1 件(`MemberPublic`)。 */
class AdminMember(
    val id: String,
    val displayName: String,
    val role: String,
    val personalPk: ByteArray,
    val approvalSig: ByteArray?,
    val state: MemberState,
    val createdAt: Long,
)

class AdminDevice(val id: String, val memberId: String, val name: String, val active: Boolean, val lastSeen: Long?)

class BackupSummary(val ts: Long?, val ok: Boolean?)

/**
 * 「直近の復旧」(パスワード忘却からの復旧。FR-009)。契約の `last_recovery`(無ければ null)。復旧に管理者の承認は要らないので、
 * 管理者はここで知る。[ts] は UNIX 秒、[memberId] は復旧したメンバー、[deviceId] は復旧した端末。欠けた項目は null で受ける。
 */
class RecoverySummary(val ts: Long?, val memberId: String?, val deviceId: String?)

class AdminStatusInfo(
    val serverId: String,
    val serverVersion: String,
    val members: List<AdminMember>,
    val devices: List<AdminDevice>,
    val lastBackup: BackupSummary?,
    val lastRecovery: RecoverySummary?,
    /** 直近の復元(契約の `restore`。付録 B.3a)。古いサーバーの応答に無ければ null。 */
    val restore: RestoreStatusInfo? = null,
    /** セルフチェックの最新の結果(契約の `self_check`。FR-028)。古いサーバー・未確認なら null。 */
    val selfCheck: SelfCheckInfo? = null,
)

/**
 * 直近の復元の状態(契約の `RestoreStatus`)。一度も復元していなければ [restoreEpoch] = 0 で、
 * [baseRestoreId] / [headSeq] / [restoredAt] は null。[declared] は現在の `restore_id` の宣言が登録済みか。
 */
class RestoreStatusInfo(
    val restoreEpoch: Long,
    val restoreId: String,
    val baseRestoreId: String?,
    val headSeq: Long?,
    val restoredAt: Long?,
    val declared: Boolean,
)

/** 招待を作るときに QR へ入れるサーバーの識別(管理者端末が接続している先。信頼の起点は QR で固定する)。 */
class ServerIdentity(val serverUrl: String, val fingerprint: String, val serverId: String)
