package gkx.app.recovery

import gkx.app.common.Uuids
import gkx.app.common.b64
import gkx.app.common.unb64
import gkx.app.device.DeviceKeyStoreException
import gkx.app.device.containsGuarded
import gkx.app.device.createKeyGuarded
import gkx.app.device.removeQuietly
import gkx.app.device.DeviceKeyVault
import gkx.app.device.DeviceRequestSigner
import gkx.app.onboarding.EnrolledAccount
import gkx.app.onboarding.InitialRestoreLineage
import gkx.app.onboarding.InviteRole
import gkx.app.onboarding.KitConnectInfo
import gkx.app.onboarding.NewCredentials
import gkx.app.onboarding.NewRecovery
import gkx.app.onboarding.OnboardingResult
import gkx.app.onboarding.RecoveryKit
import gkx.app.onboarding.ServerConnection
import gkx.app.onboarding.ServerConnector
import gkx.app.onboarding.establishWithHello
import gkx.app.onboarding.outcomeUnknown
import gkx.app.onboarding.withLineage
import gkx.crypto.FamilyRecovery
import gkx.crypto.FamilyShareOpen
import gkx.crypto.FamilyShares
import gkx.crypto.Kdf
import gkx.crypto.KdfParams
import gkx.crypto.KeyEnvelope
import gkx.crypto.PasswordNormalizer
import gkx.crypto.RandomSource
import gkx.crypto.RecoveryCodeCodec
import gkx.crypto.RecoveryEnvelope
import gkx.crypto.RecoveryPayload
import gkx.crypto.SealedBox
import gkx.crypto.SecretKeyCodec
import gkx.crypto.SignedMessages
import gkx.crypto.Signer
import gkx.crypto.SystemRandom
import gkx.crypto.Wipe
import gkx.domain.CollectVerification
import gkx.domain.RosterStatus
import gkx.platform.Clock
import gkx.platform.SystemClock
import gkx.sync.ApiError
import gkx.sync.ApiResult
import gkx.sync.Json
import gkx.sync.JsonException
import gkx.sync.long
import gkx.sync.obj
import gkx.sync.str

/**
 * 始めた復旧(一時秘密鍵を含む)の置き場。待機は 48 時間あるので、アプリを終了しても残る場所に置く(iOS は Keychain)。
 * 値は 1 つだけ(新しく始めると前のものは捨てる)。読めない・壊れているときは「始めていない」として扱う。
 */
interface PendingRecoveryStore {
    fun save(text: String)
    fun load(): String?
    fun clear()
}

/**
 * 新しい端末に出す内容。[recoveryQr] を承認者の端末に読んでもらい、[words] を 2 台で見比べる。
 * 承認から 48 時間後に `finish` で受け取る(新しい端末は要求の状態を読めないので、残り時間は承認者・本人のほかの端末で見る)。
 */
class FamilyRecoveryTicket(
    val memberId: String,
    val serverUrl: String,
    val requestId: String,
    val recoveryQr: String,
    val words: List<String>,
    /** QR を出した時刻(Unix 秒。この端末の時計)。 */
    val startedAt: Long,
) {
    val wordsDisplay: String get() = words.joinToString(" ")
}

/** 完了の結果。[kit] は新しい SK と新しい復旧コードの入ったキット(古いキットは無効)。保存の確認へ進む。 */
class FamilyRecoveryCompleted(val account: EnrolledAccount, val kit: RecoveryKit)

/**
 * 家族リカバリーの新しい端末側(ADR-004 改訂 判断 5・6・H-2)。パスワードもキットも無い本人が、承認者の承認と 48 時間の待機で
 * 個人秘密鍵を取り戻し、新しいパスワード・新しい SK・新しい復旧コード・新しい端末を登録する。
 *
 * 1. [begin]: 接続 QR(管理者か家族の端末が出す。本人のメンバー ID と管理者署名公開鍵 `ak` が入っている)を読み、一時の鍵の対と
 *    要求 ID を作って「復旧の QR」を出す。サーバーへは何も送らない。一時秘密鍵は [PendingRecoveryStore] に置く
 * 2. 承認者の端末が QR を読んで承認する(48 時間の待機が始まる)
 * 3. [finish]: 受け取り(`collect`)→ **名簿で確かめる** → 完了(`complete`)。確かめの順は `CollectVerification`:
 *    名簿の署名(接続 QR の `ak`)→ 承認者が名簿に `active` → 承認者の包みが名簿の公開鍵で開く → 復元した個人秘密鍵の公開鍵が
 *    名簿の本人と一致 →(管理者なら)管理者署名公開鍵が `ak` と一致。どれかが合わなければ完了せず、復元した鍵を捨てる
 *
 * サーバーへ送るのは公開鍵・暗号文・署名・ソルト等だけ。RS・断片・個人秘密鍵・パスワード・SK・復旧コードは送らない。
 */
class FamilyRecoveryNewDevice(
    private val connector: ServerConnector,
    private val deviceKeys: DeviceKeyVault,
    private val store: PendingRecoveryStore,
    private val random: RandomSource = SystemRandom,
    private val kdfParams: KdfParams = KdfParams.DEFAULT,
    private val clock: Clock = SystemClock,
) {
    private class Pending(val kit: KitConnectInfo, val requestId: String, val ephemeralPk: ByteArray, val ephemeralSk: ByteArray, val startedAt: Long) {
        fun toJson(): String = "{\"v\":1,\"u\":${Json.quote(kit.serverUrl)},\"fp\":${Json.quote(kit.fingerprint)},\"sid\":${Json.quote(kit.serverId)}," +
            "\"m\":${Json.quote(kit.memberId)},\"ak\":${Json.quote(b64(kit.adminSignPk))},\"r\":${Json.quote(requestId)}," +
            "\"epk\":${Json.quote(b64(ephemeralPk))},\"esk\":${Json.quote(b64(ephemeralSk))},\"at\":$startedAt}"
    }

    /** 応答を失った完了の保留分(鍵を保持する。[confirm] で確かめる)。 */
    private class Unconfirmed(val completed: FamilyRecoveryCompleted, val salt: ByteArray, val kit: KitConnectInfo)

    private var unconfirmed: Unconfirmed? = null

    private fun loadPending(): Pending? {
        val text = try {
            store.load()
        } catch (e: Exception) {
            null
        } ?: return null
        return try {
            val o = Json.parse(text).obj("pending")
            if (o.long("v") != 1L) return null
            fun key(k: String) = unb64(o.str(k))?.takeIf { it.size == 32 } ?: throw JsonException(k)
            Pending(KitConnectInfo(o.str("u"), o.str("fp"), o.str("sid"), o.str("m"), key("ak")), o.str("r"), key("epk"), key("esk"), o.long("at"))
        } catch (e: Exception) {
            null
        }
    }

    private fun ticket(p: Pending): FamilyRecoveryTicket? = try {
        FamilyRecoveryTicket(
            p.kit.memberId, p.kit.serverUrl, p.requestId, RecoveryQr(p.kit.memberId, p.requestId, p.ephemeralPk).payload(),
            VerificationWords.words(p.kit.serverId, p.kit.memberId, p.requestId, p.ephemeralPk), p.startedAt,
        )
    } catch (e: IllegalArgumentException) {
        null // server_id の形が違う(語を作れない)
    }

    /**
     * 復旧を始める(接続 QR を読んだ直後)。前に始めたものがあれば捨てて作り直す(前の QR で承認された要求は、もう受け取れない)。
     * 通信はしない。
     */
    fun begin(connectQr: String): RecoveryResult<FamilyRecoveryTicket> {
        val kit = RecoveryKit.parseConnectQr(connectQr) ?: return recoveryErr(RecoveryError.InvalidQr)
        val eph = SealedBox.generate(random)
        val p = Pending(kit, Uuids.random(random), eph.publicKey, eph.secretKey, clock.nowEpochMillis() / 1000)
        try {
            val t = ticket(p) ?: return recoveryErr(RecoveryError.InvalidQr)
            try {
                store.save(p.toJson())
            } catch (e: Exception) {
                return recoveryErr(RecoveryError.InvalidInput("store"))
            }
            return RecoveryResult.Ok(t)
        } finally {
            Wipe.wipe(eph.secretKey)
        }
    }

    /** 始めた復旧(アプリを開き直したときに QR と照合の文字列を出し直す)。無ければ null。 */
    fun pending(): FamilyRecoveryTicket? = loadPending()?.let { p ->
        try {
            ticket(p)
        } finally {
            Wipe.wipe(p.ephemeralSk)
        }
    }

    /** 始めた復旧をやめる(一時秘密鍵を捨てる。承認済みの要求は、承認者か本人のほかの端末で止める)。 */
    fun abandon() {
        runCatching { store.clear() }
        unconfirmed?.completed?.account?.wipe()
        unconfirmed = null
    }

    /**
     * 断片を受け取り、名簿で確かめ、新しいパスワードで完了する。成功したら [FamilyRecoveryCompleted](新端末として登録済み)。
     * まだ受け取れないときは [RecoveryError.NotAvailableYet](始めた復旧は残る。あとでもう一度呼ぶ)。
     */
    suspend fun finish(newPassword: String, deviceName: String): RecoveryResult<FamilyRecoveryCompleted> {
        if (unconfirmed != null) return confirm()
        val dev = deviceName.trim()
        if (dev.isEmpty() || dev.length > 100) return recoveryErr(RecoveryError.InvalidInput("device_name"))
        val pw = PasswordNormalizer.toKeyBytes(newPassword)
        val p = loadPending()
        try {
            if (pw.isEmpty()) return recoveryErr(RecoveryError.EmptyPassword)
            if (p == null) return recoveryErr(RecoveryError.NoPendingRecovery)
            val (conn, hello) = when (val r = establishWithHello(connector, p.kit.serverUrl, p.kit.fingerprint, p.kit.serverId)) {
                is OnboardingResult.Err -> return recoveryErr(RecoveryError.Connection(r.error))
                is OnboardingResult.Ok -> r.value
            }
            try {
                return when (val r = collectAndComplete(conn, p, pw, dev)) {
                    is RecoveryResult.Err -> r
                    is RecoveryResult.Ok -> {
                        val done = FamilyRecoveryCompleted(r.value.completed.account.withLineage(InitialRestoreLineage.from(hello, clock)), r.value.completed.kit)
                        if (r.value.confirmed) {
                            runCatching { store.clear() }
                            RecoveryResult.Ok(done)
                        } else {
                            unconfirmed = Unconfirmed(done, r.value.salt, p.kit)
                            recoveryErr(RecoveryError.CompletionUnconfirmed)
                        }
                    }
                }
            } finally {
                conn.close()
            }
        } finally {
            Wipe.wipe(pw)
            p?.let { Wipe.wipe(it.ephemeralSk) }
        }
    }

    /** 応答を失った完了を確かめ直す([RecoveryError.CompletionUnconfirmed] の後、通信が戻ってから)。 */
    suspend fun confirm(): RecoveryResult<FamilyRecoveryCompleted> {
        val u = unconfirmed ?: return recoveryErr(RecoveryError.NoPendingRecovery)
        val conn = when (val r = establishWithHello(connector, u.kit.serverUrl, u.kit.fingerprint, u.kit.serverId)) {
            is OnboardingResult.Err -> return recoveryErr(RecoveryError.Connection(r.error))
            is OnboardingResult.Ok -> r.value.first
        }
        try {
            return when (applied(conn, u.completed.account.deviceId, u.salt)) {
                true -> {
                    unconfirmed = null
                    runCatching { store.clear() }
                    RecoveryResult.Ok(u.completed)
                }
                // 完了していなかった: 作った鍵と端末鍵を捨てる(始めた復旧は残るので、もう一度 finish できる)
                false -> {
                    unconfirmed = null
                    deviceKeys.removeQuietly(u.completed.account.deviceId)
                    u.completed.account.wipe()
                    recoveryErr(RecoveryError.CompletionRejected)
                }
                null -> recoveryErr(RecoveryError.CompletionUnconfirmed)
            }
        } finally {
            conn.close()
        }
    }

    /** 新しい端末鍵で `/v1/me` を読み、今回の資格情報(ソルト)が入っていれば完了済み。確かめられなければ null。 */
    private suspend fun applied(conn: ServerConnection, deviceId: String, salt: ByteArray): Boolean? =
        when (val me = conn.api.me(DeviceRequestSigner(deviceId, deviceKeys))) {
            is ApiResult.Ok -> me.value.kdfSalt.contentEquals(salt)
            is ApiResult.Failure -> if (me.error is ApiError.Unauthorized) false else null
        }

    private class Attempt(val completed: FamilyRecoveryCompleted, val salt: ByteArray, val confirmed: Boolean)

    private suspend fun collectAndComplete(conn: ServerConnection, p: Pending, pw: ByteArray, deviceName: String): RecoveryResult<Attempt> {
        val api = RecoveryApi(conn.api, signer = null)
        val got = when (val r = api.collect(p.requestId)) {
            is ApiResult.Failure -> return recoveryErr(if (r.error == ApiError.NotFound) RecoveryError.NotAvailableYet else r.error.toRecovery())
            is ApiResult.Ok -> r.value
        }
        val member = p.kit.memberId
        val ak = p.kit.adminSignPk
        // 自分の要求への応答であること(別の本人・別の一時鍵の材料は使わない)
        if (got.memberId != member || !got.ephemeralPk.contentEquals(p.ephemeralPk)) return recoveryErr(RecoveryError.MaterialUnreadable)

        // ---- 名簿で確かめる(H-2)。サーバーの申告(approver_personal_pk)は送り主の鍵として使わない ----
        val roster = got.roster
        val rosterOk = roster != null && runCatching { roster.verify(p.kit.serverId, ak) }.getOrDefault(false)
        val approver = if (rosterOk) roster!!.member(got.approverMemberId)?.takeIf { it.status == RosterStatus.ACTIVE } else null
        val handoff = approver?.let { FamilyShares.openHandoff(got.handoffShare, member, p.requestId, it.personalPk, p.ephemeralSk) as? FamilyShareOpen.Opened }
        fun reject(payload: RecoveryPayload?, recoveredPkOk: Boolean, isAdmin: Boolean, adminPkOk: Boolean): RecoveryError? {
            val reason = CollectVerification.firstFailure(
                rosterPresent = roster != null, rosterSignatureVerifies = rosterOk, approverActiveInRoster = approver != null,
                handoffOpensWithRosterPk = handoff != null, recoveredPkMatchesRoster = recoveredPkOk, isAdmin = isAdmin, adminSignPkMatches = adminPkOk,
            ) ?: return null
            payload?.wipe()
            return RecoveryError.MaterialRejected(reason)
        }
        if (handoff == null) return recoveryErr(reject(null, recoveredPkOk = false, isAdmin = false, adminPkOk = false)!!)

        var payload: RecoveryPayload? = null
        var deviceId: String? = null
        var handedOver = false
        val srv = FamilyShares.openServerSeal(got.serverShare, member, p.requestId, p.ephemeralPk, p.ephemeralSk) as? FamilyShareOpen.Opened
        if (srv == null) {
            Wipe.wipe(handoff.share)
            return recoveryErr(RecoveryError.MaterialUnreadable)
        }
        val rs = FamilyRecovery.xor(srv.share, handoff.share)
        Wipe.wipe(srv.share)
        Wipe.wipe(handoff.share)
        val frKeys = FamilyRecovery.deriveKeys(rs, member)
        Wipe.wipe(rs)
        try {
            val opened = FamilyRecovery.unwrap(frKeys.wrapKey, member, got.familyWrap) ?: return recoveryErr(RecoveryError.MaterialUnreadable)
            payload = opened
            val personalSk = opened.personalSecretKey
            val adminSeed = opened.adminSignSeed
            val personalPk = SealedBox.publicKeyOf(personalSk)
            val adminPkOk = adminSeed?.let {
                val kp = Signer.keyPairFromSeed(it)
                Wipe.wipe(kp.secretKey)
                kp.publicKey.contentEquals(ak)
            } ?: true
            val recoveredOk = roster!!.member(member)?.personalPk?.contentEquals(personalPk) == true
            reject(opened, recoveredOk, adminSeed != null, adminPkOk)?.let { return recoveryErr(it) }

            // ---- 新しい資格情報(新しい SK と新しいパスワード)・新しい復旧コード・新しい端末 ----
            val sk = SecretKeyCodec.generate(random)
            val rc = RecoveryCodeCodec.generate(random)
            val salt = random.nextBytes(Kdf.SALT_BYTES)
            val credentials: NewCredentials
            val recovery: NewRecovery
            val kit: RecoveryKit
            try {
                val keys = Kdf.deriveAccountKeys(pw, sk, member, salt, kdfParams)
                credentials = try {
                    val authKp = Signer.keyPairFromSeed(keys.authSeed)
                    Wipe.wipe(authKp.secretKey)
                    NewCredentials(
                        salt, kdfParams, authKp.publicKey, KeyEnvelope.wrapPersonalKey(keys.wrapKey, member, personalSk, random),
                        adminSeed?.let { KeyEnvelope.wrapAdminSignSeed(keys.wrapKey, member, it, random) },
                    )
                } finally {
                    keys.wipe()
                }
                val rcKeys = Kdf.deriveRecoveryKeys(rc, sk, member)
                recovery = try {
                    val kp = Signer.keyPairFromSeed(rcKeys.authSeed)
                    Wipe.wipe(kp.secretKey)
                    NewRecovery(RecoveryEnvelope.wrap(rcKeys.wrapKey, member, personalSk, adminSeed, random), kp.publicKey)
                } finally {
                    rcKeys.wipe()
                }
                kit = RecoveryKit(p.kit.serverUrl, p.kit.fingerprint, p.kit.serverId, member, SecretKeyCodec.encode(sk), RecoveryCodeCodec.encode(rc), ak.copyOf())
            } finally {
                Wipe.wipe(sk)
                Wipe.wipe(rc)
            }

            val did = Uuids.random(random).also { deviceId = it }
            val devicePk = deviceKeys.createKeyGuarded(did)
            val msg = SignedMessages.familyRecoveryComplete(member, p.requestId, did, b64(devicePk), credentials.canonical(), recovery.canonical())
            val sig = Signer.signWithSeed(msg, frKeys.authSeed)
            val role = if (adminSeed != null) InviteRole.ADMIN else InviteRole.MEMBER
            fun account(status: String) = EnrolledAccount(
                memberId = member, deviceId = did, role = role, status = status, personalPublicKey = personalPk, personalSecretKey = personalSk,
                adminSignSeed = adminSeed, trustedAdminSignPk = ak.copyOf(), personalVaultId = null,
                serverUrl = p.kit.serverUrl, fingerprint = p.kit.fingerprint, serverId = p.kit.serverId,
            )
            when (val r = api.complete(p.requestId, member, b64(sig), did, deviceName, devicePk, credentials, recovery)) {
                is ApiResult.Ok -> {
                    val res = r.value
                    if (res.deviceId != did || res.member.id != member || res.member.personalPkB64 != b64(personalPk) || (res.member.role == "admin") != (adminSeed != null)) {
                        deviceKeys.removeQuietly(did)
                        return recoveryErr(RecoveryError.Api(ApiError.MalformedResponse("complete の応答が要求と一致しない")))
                    }
                    handedOver = true
                    return RecoveryResult.Ok(Attempt(FamilyRecoveryCompleted(account(res.member.status), kit), salt, confirmed = true))
                }
                is ApiResult.Failure -> {
                    if (r.error.outcomeUnknown()) {
                        when (applied(conn, did, salt)) {
                            true -> {
                                handedOver = true
                                return RecoveryResult.Ok(Attempt(FamilyRecoveryCompleted(account("active"), kit), salt, confirmed = true))
                            }
                            null -> {
                                // 完了したかもしれない: 鍵を捨てない(捨てると、誰も SK を知らないアカウントになりうる)
                                handedOver = true
                                return RecoveryResult.Ok(Attempt(FamilyRecoveryCompleted(account("active"), kit), salt, confirmed = false))
                            }
                            false -> Unit
                        }
                    }
                    deviceKeys.removeQuietly(did)
                    return recoveryErr(
                        when {
                            r.error is ApiError.Unauthorized -> RecoveryError.CompletionRejected
                            r.error.outcomeUnknown() -> RecoveryError.Api(r.error)
                            else -> r.error.toRecovery()
                        },
                    )
                }
            }
        } catch (e: DeviceKeyStoreException) {
            deviceId?.let { deviceKeys.removeQuietly(it) }
            return recoveryErr(RecoveryError.DeviceKeyUnavailable)
        } catch (t: Throwable) {
            deviceId?.let { deviceKeys.removeQuietly(it) }
            throw t
        } finally {
            frKeys.wipe()
            if (!handedOver) payload?.wipe()
        }
    }
}
