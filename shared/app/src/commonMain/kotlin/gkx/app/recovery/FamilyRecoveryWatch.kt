package gkx.app.recovery

import gkx.app.common.b64
import gkx.crypto.Kdf
import gkx.crypto.KdfParams
import gkx.crypto.PasswordNormalizer
import gkx.crypto.SecretKeyCodec
import gkx.crypto.SignedMessages
import gkx.crypto.Signer
import gkx.crypto.Wipe
import gkx.domain.RecoveryRequestState
import gkx.sync.ApiError
import gkx.sync.ApiResult

/**
 * 家族リカバリーの見張り・停止・取り消し(ADR-004 改訂 判断 8・H-1・M-3)。**端末署名だけで足り、保管庫の解錠は要らない**
 * (ロック中でも、同期が復元の確認待ちで止まっていても、無効化された本人の端末でも使える)。
 *
 * - [status]: 本人の端末が、起動時・前面への復帰・バックグラウンド更新で読む。進行中の自分への要求
 *   ([FamilyRecoveryStatus.alert])があれば、端末内の通知と「止める」を出す
 * - [cancel]: 本人・その要求の承認者・管理者が止める
 * - [undo]: 不正な復旧に気づいた本人が、復旧の前から有った端末で、復旧の前のパスワードを使って完了を取り消す(30 日以内)
 *
 * 残り時間は端末の時計ではなく、応答の `now`(サーバーの時計)から計算する。表示名は端末が検証済みの名簿から引く。
 */
class FamilyRecoveryWatch(
    private val api: RecoveryApi,
    private val selfMemberId: String,
    private val deviceId: String,
    private val isAdmin: Boolean,
    /** 検証済みの名簿の表示名(メンバー ID → 名前)。 */
    private val displayNames: () -> Map<String, String>,
    private val acceptKdf: (KdfParams) -> Boolean = KdfParams::isAcceptable,
) {
    suspend fun status(): RecoveryResult<FamilyRecoveryStatus> = when (val r = api.status()) {
        is ApiResult.Failure -> recoveryErr(r.error.toRecovery())
        is ApiResult.Ok -> RecoveryResult.Ok(view(r.value))
    }

    /** すでに止まっていれば成功(冪等)。完了・失効の後は [RecoveryError.RequestClosed]。 */
    suspend fun cancel(requestId: String): RecoveryResult<Unit> = when (val r = api.cancel(requestId)) {
        is ApiResult.Ok -> RecoveryResult.Ok(Unit)
        is ApiResult.Failure -> recoveryErr(
            when {
                r.error == ApiError.NotFound -> RecoveryError.RequestNotFound
                r.error is ApiError.BadRequest && (r.error as ApiError.BadRequest).status == 409 -> RecoveryError.RequestClosed
                else -> r.error.toRecovery()
            },
        )
    }

    /**
     * 完了を取り消す。[oldPassword] は**その復旧の前の**マスターパスワード、[secretKeyText] はこの端末の SK(復旧の前の SK)。
     * [requestId] が null なら、取り消せる完了のうちいちばん新しいものを取り消す。指定すれば [FamilyRecoveryStatus.undos] の
     * その 1 件を取り消す(それより後の完了もまとめて無かったことになる。一覧に無ければ [RecoveryError.UndoNotAvailable])。
     * 前の account_auth 鍵は、`status` のその完了のソルトと KDF の設定から導く。パスワードの誤りはサーバーが 403 で知らせる
     * (端末では確かめられない)。成功すると、資格情報と復旧コードは復旧の前の値に戻り、復旧で登録された端末は無効になり、
     * 家族リカバリーの設定は消える。取り消した後は、パスワードを変え、復旧コードを作り直すよう案内する(個人の鍵の対は変わらない)。
     */
    suspend fun undo(secretKeyText: String, oldPassword: String, requestId: String? = null): RecoveryResult<Unit> {
        val sk = SecretKeyCodec.decode(secretKeyText) ?: return recoveryErr(RecoveryError.InvalidSecretKey)
        val pw = PasswordNormalizer.toKeyBytes(oldPassword)
        try {
            if (pw.isEmpty()) return recoveryErr(RecoveryError.EmptyPassword)
            val info = when (val r = api.status()) {
                is ApiResult.Failure -> return recoveryErr(r.error.toRecovery())
                is ApiResult.Ok -> (if (requestId == null) r.value.undo else r.value.undos.firstOrNull { it.requestId == requestId })
                    ?: return recoveryErr(RecoveryError.UndoNotAvailable)
            }
            if (!acceptKdf(info.kdfParams)) return recoveryErr(RecoveryError.KdfParamsOutOfRange)
            val keys = try {
                Kdf.deriveAccountKeys(pw, sk, selfMemberId, info.kdfSalt, info.kdfParams)
            } catch (e: IllegalStateException) {
                return recoveryErr(RecoveryError.Api(ApiError.Network("鍵の導出に失敗")))
            }
            val sig = try {
                Signer.signWithSeed(SignedMessages.familyRecoveryUndo(selfMemberId, info.requestId, deviceId), keys.authSeed)
            } finally {
                keys.wipe()
            }
            return when (val r = api.undo(info.requestId, b64(sig))) {
                is ApiResult.Ok -> RecoveryResult.Ok(Unit)
                is ApiResult.Failure -> recoveryErr(if (r.error == ApiError.NotFound) RecoveryError.UndoNotAvailable else r.error.toRecovery())
            }
        } finally {
            Wipe.wipe(sk)
            Wipe.wipe(pw)
        }
    }

    private fun view(s: RecoveryStatusInfo): FamilyRecoveryStatus {
        val names = displayNames()
        fun undoView(u: RecoveryUndoInfo) = RecoveryUndoView(u.requestId, u.completedAt, u.expiresAt, (u.expiresAt - s.now).coerceAtLeast(0))
        fun request(r: RecoveryRequestInfo): RecoveryRequestView {
            val stage = RecoveryStage.of(RecoveryRequestState.effective(r.state, r.requestedAt, s.now))
            return RecoveryRequestView(
                requestId = r.id,
                memberId = r.memberId,
                memberDisplayName = names[r.memberId],
                approverMemberId = r.approverMemberId,
                approverDisplayName = names[r.approverMemberId],
                stage = stage,
                requestedAt = r.requestedAt,
                availableAt = r.availableAt,
                expiresAt = r.expiresAt,
                secondsUntilAvailable = (r.availableAt - s.now).coerceAtLeast(0),
                canCancel = stage.inProgress && (r.memberId == selfMemberId || r.approverMemberId == selfMemberId || isAdmin),
                // 断片が渡った後に完了せず終わった要求: 本人の設定は消えている
                configLost = r.memberId == selfMemberId && r.collectedAt != null &&
                    (stage == RecoveryStage.CANCELLED || stage == RecoveryStage.EXPIRED),
            )
        }
        return FamilyRecoveryStatus(
            serverNow = s.now,
            incoming = s.incoming.map(::request),
            approved = s.approved.map(::request),
            family = s.family.map {
                FamilyRecoveryNotice(it.memberId, names[it.memberId], it.memberId == selfMemberId, it.availableAt, (it.availableAt - s.now).coerceAtLeast(0))
            },
            undo = s.undo?.let(::undoView),
            undos = s.undos.map(::undoView),
        )
    }
}
