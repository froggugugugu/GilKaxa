package gkx.app.recovery

import gkx.app.common.b64
import gkx.app.onboarding.MeInfo
import gkx.app.vault.SessionLockedException
import gkx.app.vault.UnlockedSession
import gkx.crypto.FamilyRecovery
import gkx.crypto.FamilyShareOpen
import gkx.crypto.FamilyShares
import gkx.crypto.Kdf
import gkx.crypto.KdfParams
import gkx.crypto.KeyEnvelope
import gkx.crypto.PasswordNormalizer
import gkx.crypto.RandomSource
import gkx.crypto.SealedBox
import gkx.crypto.SecretKeyCodec
import gkx.crypto.SignedMessages
import gkx.crypto.Signer
import gkx.crypto.SystemRandom
import gkx.crypto.Wipe
import gkx.domain.RosterStatus
import gkx.storage.LocalDb
import gkx.storage.RosterMemberRecord
import gkx.sync.ApiError
import gkx.sync.ApiResult
import gkx.sync.RosterRefresh
import gkx.sync.RosterSync

/**
 * 家族リカバリーの、解錠中の端末の操作(ADR-004 改訂)。本人の設定([overview] / [configure] / [remove])と、
 * 承認者の承認([previewApproval] / [approve])。
 *
 * - 承認者は 1 人。名簿(管理者の署名を検証できたもの)で `active` の人にだけ包む。包む直前に名簿を読み直す
 * - 設定には、今のマスターパスワードと SK が要る(`current_auth_sig`。解錠したままの端末を手にしただけの相手に、承認者を替えさせない)
 * - 復旧の秘密 RS と 2 つの断片は、送った後に端末から消す(端末には何も残さない)
 * - 承認者の端末は、自分宛ての断片の送り主が名簿の本人であること・本人のメンバー ID と設定の版が合うことを確かめてから包み直す
 * - 管理者を承認者に選ぶのは禁止しない(注意を出す。[ApproverCandidate.isServerAdmin])。誰が管理者かは同期の応答(サーバーの申告)で
 *   知る(名簿に役割は無い)。注意を出すためだけに使う
 */
class FamilyRecoverySetup(
    private val api: RecoveryApi,
    private val db: LocalDb,
    private val session: UnlockedSession,
    private val rosterSync: RosterSync,
    private val deviceId: String,
    private val serverId: String,
    /** 自分の資格情報(`GET /v1/me`。今のパスワードで `E_wrap` を開いて、パスワードを確かめる)。 */
    private val me: suspend () -> ApiResult<MeInfo>,
    /** 管理者のメンバー ID(同期の応答の申告。まだ同期していなければ空)。 */
    private val serverAdminIds: () -> Set<String>,
    private val random: RandomSource = SystemRandom,
    private val acceptKdf: (KdfParams) -> Boolean = KdfParams::isAcceptable,
) {
    private val self: String get() = session.memberId

    // ---- 本人の設定 ----

    /** 設定の画面の内容(自分の設定・選べる人・自分を承認者に選んでいる人)。自動ロックの期限は延ばさない。 */
    suspend fun overview(): RecoveryResult<FamilyRecoveryOverview> = guarded {
        session.ensureUnlocked()
        when (val r = api.config()) {
            is ApiResult.Failure -> recoveryErr(r.error.toRecovery())
            is ApiResult.Ok -> RecoveryResult.Ok(overviewOf(r.value))
        }
    }

    private fun overviewOf(v: RecoveryConfigView): FamilyRecoveryOverview {
        val roster = db.roster()
        val byId = roster.members.associateBy { it.memberId }
        val admins = serverAdminIds()
        val approver = v.config?.approverMemberId
        return FamilyRecoveryOverview(
            configured = v.config != null,
            approverMemberId = approver,
            approverDisplayName = approver?.let { byId[it]?.displayName },
            approverIsServerAdmin = approver != null && approver in admins,
            approverInactive = approver != null && byId[approver]?.status != RosterStatus.ACTIVE.wire,
            configuredAt = v.config?.createdAt,
            // 自分が名簿に `active` で載っていないと、承認者が送り主を確かめられない
            canConfigure = byId[self]?.status == RosterStatus.ACTIVE.wire,
            candidates = roster.members
                .filter { it.status == RosterStatus.ACTIVE.wire && it.memberId != self }
                .map { ApproverCandidate(it.memberId, it.displayName, it.memberId in admins) }
                .sortedWith(compareBy({ it.displayName }, { it.memberId })),
            approverFor = v.approverFor.map { ApproverFor(it.memberId, byId[it.memberId]?.displayName, it.createdAt) },
        )
    }

    /**
     * 承認者を決めて設定する(設定し直しも同じ。古い断片は使えなくなり、待機中の要求は失効する)。
     * [secretKeyText] と [masterPassword] は今のもの。違えば [RecoveryError.WrongCredentials](何も送らない)。
     */
    suspend fun configure(approverMemberId: String, secretKeyText: String, masterPassword: String): RecoveryResult<FamilyRecoveryOverview> = guarded {
        session.touch()
        if (approverMemberId == self) return@guarded recoveryErr(RecoveryError.ApproverNotActive)
        val sk = SecretKeyCodec.decode(secretKeyText) ?: return@guarded recoveryErr(RecoveryError.InvalidSecretKey)
        val pw = PasswordNormalizer.toKeyBytes(masterPassword)
        try {
            if (pw.isEmpty()) return@guarded recoveryErr(RecoveryError.EmptyPassword)
            refreshRoster()?.let { return@guarded recoveryErr(it) }
            val approver = activeMember(approverMemberId) ?: return@guarded recoveryErr(RecoveryError.ApproverNotActive)
            val mine = activeMember(self) ?: return@guarded recoveryErr(RecoveryError.RosterUnavailable)
            val current = when (val r = openCurrent(sk, pw)) {
                is RecoveryResult.Err -> return@guarded r
                is RecoveryResult.Ok -> r.value
            }
            try {
                // 承認者は、名簿の自分の公開鍵を送り主として包みを開く。手元の鍵が名簿と違えば、作っても開けない
                if (!SealedBox.publicKeyOf(current.personalSk).contentEquals(mine.personalPk)) return@guarded recoveryErr(RecoveryError.RosterUnavailable)
                val version = when (val r = api.config()) {
                    is ApiResult.Failure -> return@guarded recoveryErr(r.error.toRecovery())
                    is ApiResult.Ok -> r.value.configVersion + 1
                }
                val upload = buildConfig(version, approver, current)
                val msg = SignedMessages.familyRecoveryConfig(
                    self, deviceId, version, approver.memberId, upload.shareSrvB64, upload.approverShareB64, upload.familyWrapB64, upload.familyAuthPkB64,
                )
                val sig = Signer.signWithSeed(msg, current.authSeed)
                when (val r = api.putConfig(upload, b64(sig))) {
                    is ApiResult.Failure -> recoveryErr(mapPut(r.error))
                    is ApiResult.Ok -> overview()
                }
            } finally {
                current.wipe()
            }
        } finally {
            Wipe.wipe(sk)
            Wipe.wipe(pw)
        }
    }

    /** 設定をやめる(未設定でも成功)。待機中の要求は失効する。 */
    suspend fun remove(): RecoveryResult<FamilyRecoveryOverview> = guarded {
        session.touch()
        when (val r = api.deleteConfig()) {
            is ApiResult.Failure -> recoveryErr(r.error.toRecovery())
            is ApiResult.Ok -> RecoveryResult.Ok(overviewOf(r.value))
        }
    }

    private class Current(val personalSk: ByteArray, val adminSeed: ByteArray?, val authSeed: ByteArray) {
        fun wipe() {
            Wipe.wipe(personalSk)
            adminSeed?.let { Wipe.wipe(it) }
            Wipe.wipe(authSeed)
        }
    }

    /** 今のパスワードと SK で `E_wrap` を開く(開けなければパスワードか SK が違う)。 */
    private suspend fun openCurrent(sk: ByteArray, pw: ByteArray): RecoveryResult<Current> {
        val info = when (val r = me()) {
            is ApiResult.Failure -> return recoveryErr(r.error.toRecovery())
            is ApiResult.Ok -> r.value
        }
        if (info.member.id != self) return recoveryErr(RecoveryError.Api(ApiError.MalformedResponse("me の応答の ID が一致しない")))
        if (!acceptKdf(info.kdfParams)) return recoveryErr(RecoveryError.KdfParamsOutOfRange)
        val keys = try {
            Kdf.deriveAccountKeys(pw, sk, self, info.kdfSalt, info.kdfParams)
        } catch (e: IllegalStateException) {
            return recoveryErr(RecoveryError.Api(ApiError.Network("鍵の導出に失敗")))
        }
        try {
            val personal = KeyEnvelope.unwrapPersonalKey(keys.wrapKey, self, info.eWrapPersonalSk) ?: return recoveryErr(RecoveryError.WrongCredentials)
            val admin = info.adminSignWrap?.let {
                KeyEnvelope.unwrapAdminSignSeed(keys.wrapKey, self, it) ?: run {
                    Wipe.wipe(personal)
                    return recoveryErr(RecoveryError.Api(ApiError.MalformedResponse("admin_sign_wrap を開けない")))
                }
            }
            if ((info.member.role == "admin") != (admin != null)) {
                Wipe.wipe(personal)
                admin?.let { Wipe.wipe(it) }
                return recoveryErr(RecoveryError.Api(ApiError.MalformedResponse("役割と管理者署名鍵の有無が合わない")))
            }
            return RecoveryResult.Ok(Current(personal, admin, keys.authSeed.copyOf()))
        } finally {
            keys.wipe()
        }
    }

    /** RS を作り、2 つに分け、封筒と承認者宛ての包みを作る。RS と断片はここでゼロ化する(送る Base64 だけが残る)。 */
    private fun buildConfig(version: Long, approver: RosterMemberRecord, current: Current): RecoveryConfigUpload {
        val rs = random.nextBytes(FamilyRecovery.SECRET_BYTES)
        val shareSrv = random.nextBytes(FamilyRecovery.SECRET_BYTES)
        val shareAppr = FamilyRecovery.xor(rs, shareSrv)
        val keys = FamilyRecovery.deriveKeys(rs, self)
        try {
            val authKp = Signer.keyPairFromSeed(keys.authSeed)
            Wipe.wipe(authKp.secretKey)
            return RecoveryConfigUpload(
                version = version,
                approverMemberId = approver.memberId,
                shareSrvB64 = b64(shareSrv),
                approverShareB64 = b64(FamilyShares.wrapForApprover(shareAppr, self, version, approver.personalPk, current.personalSk, random)),
                familyWrapB64 = b64(FamilyRecovery.wrap(keys.wrapKey, self, current.personalSk, current.adminSeed, random)),
                familyAuthPkB64 = b64(authKp.publicKey),
            )
        } finally {
            keys.wipe()
            Wipe.wipe(rs)
            Wipe.wipe(shareSrv)
            Wipe.wipe(shareAppr)
        }
    }

    private fun mapPut(e: ApiError): RecoveryError = when {
        e is ApiError.BadRequest && e.status == 409 && e.code == "recovery_config_version_conflict" -> RecoveryError.OutOfDate
        e is ApiError.BadRequest && e.status == 409 && e.code == "not_in_roster" -> RecoveryError.RosterUnavailable
        e is ApiError.BadRequest && e.status == 409 -> RecoveryError.ApproverNotActive // member_not_active
        e == ApiError.NotFound -> RecoveryError.ApproverNotActive
        e is ApiError.Forbidden && e.code == "member_not_approved" -> RecoveryError.RosterUnavailable
        else -> e.toRecovery()
    }

    // ---- 承認者 ----

    /**
     * 復旧の QR(新しい端末が出したもの)を読み、承認の前に出す内容を返す: 本人の表示名(名簿)と照合の文字列。
     * 自分がその人の承認者でない・自分宛ての断片が使えないときは、ここで止める(サーバーへは要求を送らない)。
     */
    suspend fun previewApproval(recoveryQr: String): RecoveryResult<RecoveryApprovalPreview> = guarded {
        session.touch()
        when (val r = prepare(recoveryQr)) {
            is RecoveryResult.Err -> r
            is RecoveryResult.Ok -> {
                Wipe.wipe(r.value.shareAppr)
                RecoveryResult.Ok(r.value.preview)
            }
        }
    }

    /**
     * 承認する: 自分宛ての断片を開き、QR の一時公開鍵宛てに包み直して、復旧の要求を始める(48 時間の待機が始まる)。
     * 画面は、[previewApproval] の照合の文字列を 2 台で見比べ、本人が目の前に居ることを確かめてから呼ぶ。
     */
    suspend fun approve(recoveryQr: String): RecoveryResult<Unit> = guarded {
        session.touch()
        val p = when (val r = prepare(recoveryQr)) {
            is RecoveryResult.Err -> return@guarded r
            is RecoveryResult.Ok -> r.value
        }
        val handoff = try {
            session.withPersonalKeys { FamilyShares.wrapHandoff(p.shareAppr, p.qr.memberId, p.qr.requestId, p.qr.ephemeralPk, it.secretKey, random) }
        } finally {
            Wipe.wipe(p.shareAppr)
        } ?: return@guarded recoveryErr(RecoveryError.BadEphemeralKey)
        when (val r = api.startRequest(p.qr.requestId, p.qr.memberId, p.qr.ephemeralPk, handoff)) {
            is ApiResult.Ok -> RecoveryResult.Ok(Unit)
            is ApiResult.Failure -> recoveryErr(
                when (val e = r.error) {
                    is ApiError.BadRequest -> when {
                        e.status == 409 && e.code == "not_in_roster" -> RecoveryError.RosterUnavailable
                        e.status == 409 -> RecoveryError.RequestExists // recovery_request_exists / already_exists
                        e.status == 400 -> RecoveryError.BadEphemeralKey
                        else -> e.toRecovery()
                    }
                    else -> e.toRecovery()
                },
            )
        }
    }

    private class Prepared(val qr: RecoveryQr, val preview: RecoveryApprovalPreview, val shareAppr: ByteArray)

    private suspend fun prepare(recoveryQr: String): RecoveryResult<Prepared> {
        val qr = RecoveryQr.parse(recoveryQr) ?: return recoveryErr(RecoveryError.InvalidQr)
        if (qr.memberId == self) return recoveryErr(RecoveryError.NotApprover)
        refreshRoster()?.let { return recoveryErr(it) }
        // 本人が名簿に居なければ、包みの送り主を確かめられない(家族から削除された人の復旧も承認しない)
        val member = activeMember(qr.memberId) ?: return recoveryErr(RecoveryError.NotApprover)
        val entry = when (val r = api.config()) {
            is ApiResult.Failure -> return recoveryErr(r.error.toRecovery())
            is ApiResult.Ok -> r.value.approverFor.firstOrNull { it.memberId == qr.memberId } ?: return recoveryErr(RecoveryError.NotApprover)
        }
        val opened = session.withPersonalKeys {
            FamilyShares.openApproverShare(entry.approverShare, qr.memberId, entry.version, member.personalPk, it.secretKey)
        }
        val share = (opened as? FamilyShareOpen.Opened)?.share ?: return recoveryErr(RecoveryError.ShareUnusable)
        val words = try {
            VerificationWords.words(serverId, qr.memberId, qr.requestId, qr.ephemeralPk)
        } catch (e: IllegalArgumentException) {
            Wipe.wipe(share)
            return recoveryErr(RecoveryError.InvalidQr)
        }
        return RecoveryResult.Ok(Prepared(qr, RecoveryApprovalPreview(qr.memberId, member.displayName, qr.requestId, words), share))
    }

    // ---- 共通 ----

    private fun activeMember(memberId: String): RosterMemberRecord? =
        db.roster().members.firstOrNull { it.memberId == memberId && it.status == RosterStatus.ACTIVE.wire }

    /** 名簿を読み直す。使えなければ理由。 */
    private suspend fun refreshRoster(): RecoveryError? = when (val r = rosterSync.refresh()) {
        RosterRefresh.Accepted, RosterRefresh.Unchanged -> null
        RosterRefresh.Missing, is RosterRefresh.Rejected -> RecoveryError.RosterUnavailable
        is RosterRefresh.Unavailable -> r.error.toRecovery()
    }

    private suspend fun <T> guarded(block: suspend () -> RecoveryResult<T>): RecoveryResult<T> = try {
        block()
    } catch (e: SessionLockedException) {
        recoveryErr(RecoveryError.Locked)
    }
}
