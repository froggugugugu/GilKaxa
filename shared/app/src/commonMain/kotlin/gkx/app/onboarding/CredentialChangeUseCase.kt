package gkx.app.onboarding

import gkx.app.common.b64
import gkx.app.device.DeviceKeyStoreException
import gkx.app.device.containsGuarded
import gkx.app.device.createKeyGuarded
import gkx.app.device.removeQuietly
import gkx.app.device.DeviceKeyVault
import gkx.app.device.DeviceRequestSigner
import gkx.crypto.Kdf
import gkx.crypto.KdfParams
import gkx.crypto.KeyEnvelope
import gkx.crypto.PasswordNormalizer
import gkx.crypto.RandomSource
import gkx.crypto.RecoveryCodeCodec
import gkx.crypto.RecoveryEnvelope
import gkx.crypto.SealedBox
import gkx.crypto.SecretKeyCodec
import gkx.crypto.SignedMessages
import gkx.crypto.Signer
import gkx.crypto.SystemRandom
import gkx.crypto.Wipe
import gkx.sync.ApiResult
import gkx.sync.CLIENT_PROTO
import gkx.sync.RequestSigner

/**
 * 旧パスワードを知っている人の資格情報の変更(ARCH A.4): パスワード変更と、復旧コード RC の作り直し。どちらも `PUT /v1/me/credentials`。
 *
 * 旧パスワードの証明が必須: 端末署名に加え、本文の `current_auth_sig`(旧 AK から導く `account_auth` 鍵の署名。
 * 対象は `SignedMessages.credentialsChange`)を付ける。旧パスワードがない(忘れた)人は [RecoverUseCase] を使う。
 * 「解錠済みの端末だけで変更する」経路は無い(旧 PasswordResetUseCase の `ResetSource.UnlockedDevice` は廃止)。
 */
class CredentialChangeUseCase internal constructor(
    private val connector: ServerConnector,
    private val deviceKeys: DeviceKeyVault,
    private val random: RandomSource,
    private val kdfParams: KdfParams,
    /** サーバーが返した `kdf_params` を受け入れるか。本番は `KdfParams.isAcceptable`(テストだけが軽い値を通すために差し替える)。 */
    private val acceptKdf: (KdfParams) -> Boolean,
) {
    constructor(
        connector: ServerConnector,
        deviceKeys: DeviceKeyVault,
        random: RandomSource = SystemRandom,
        kdfParams: KdfParams = KdfParams.DEFAULT,
    ) : this(connector, deviceKeys, random, kdfParams, KdfParams::isAcceptable)

    /**
     * 現在のパスワードと SK から旧 AK を作り、新しいパスワードの資格情報に置き換える。個人秘密鍵と保管庫の鍵は変わらない。
     * 応答を失ったとき(通信エラー・タイムアウト・5xx)は `/v1/me` のソルトで成否を確かめ、変更済みなら成功を返す。
     * 確かめられなければ [OnboardingError.PasswordChangeUnconfirmed](新旧どちらが有効か不明)。
     */
    suspend fun changePassword(
        kit: KitConnectInfo,
        secretKeyText: String,
        deviceId: String,
        currentPassword: String,
        newPassword: String,
    ): OnboardingResult<Unit> = withCurrent(kit, secretKeyText, deviceId, currentPassword, newPassword) { cur, sk, newPw, signer, conn ->
        val salt = random.nextBytes(Kdf.SALT_BYTES)
        val keys = Kdf.deriveAccountKeys(newPw!!, sk, kit.memberId, salt, kdfParams)
        try {
            val authKp = Signer.keyPairFromSeed(keys.authSeed)
            Wipe.wipe(authKp.secretKey)
            val credentials = NewCredentials(
                kdfSalt = salt,
                kdfParams = kdfParams,
                accountAuthPk = authKp.publicKey,
                eWrapPersonalSk = KeyEnvelope.wrapPersonalKey(keys.wrapKey, kit.memberId, cur.personalSk, random),
                adminSignWrap = cur.adminSeed?.let { KeyEnvelope.wrapAdminSignSeed(keys.wrapKey, kit.memberId, it, random) },
            )
            val msg = SignedMessages.credentialsChange(kit.memberId, deviceId, credentials.canonical(), null)
            val sig = Signer.signWithSeed(msg, cur.oldAuthSeed)
            when (val r = conn.api.updateCredentials(credentials, null, b64(sig), signer)) {
                is ApiResult.Ok -> OnboardingResult.Ok(Unit)
                is ApiResult.Failure ->
                    if (!r.error.outcomeUnknown()) fail(r.error.toChange())
                    else when (val me = conn.api.me(signer)) {
                        // ソルトは変更ごとの乱数なので、一致すれば今回の変更が適用されている
                        is ApiResult.Ok ->
                            if (me.value.kdfSalt.contentEquals(salt) && me.value.eWrapPersonalSk.contentEquals(credentials.eWrapPersonalSk)) OnboardingResult.Ok(Unit)
                            else fail(OnboardingError.PasswordChangeUnconfirmed)
                        is ApiResult.Failure -> fail(OnboardingError.PasswordChangeUnconfirmed)
                    }
            }
        } finally {
            keys.wipe()
        }
    }

    /**
     * 復旧コード RC を作り直す(古いキットの RC は使えなくなる)。新しい RC を載せた [RecoveryKit](SK は同じ)を返す。
     * 呼び出し側は続けて [KitSaveFlow] で保存確認に進む(確認前にキットを捨てると、古い RC は無効・新しい RC は未保存になる)。
     *
     * 応答を失ったとき(通信エラー・タイムアウト・5xx)は、新しい RC を捨てない: サーバーは置き換え済みかもしれない。
     * その場で確かめて有効なら成功、確かめられなければ [OnboardingError.RecoveryCodeChangeUnconfirmed] に新しいキットを載せて返す
     * (あとで [confirmRecoveryCode] で確かめる)。
     */
    suspend fun regenerateRecoveryCode(
        kit: KitConnectInfo,
        secretKeyText: String,
        deviceId: String,
        currentPassword: String,
    ): OnboardingResult<RecoveryKit> = withCurrent(kit, secretKeyText, deviceId, currentPassword, null) { cur, sk, _, signer, conn ->
        val rc = RecoveryCodeCodec.generate(random)
        val rcKeys = Kdf.deriveRecoveryKeys(rc, sk, kit.memberId)
        try {
            val kp = Signer.keyPairFromSeed(rcKeys.authSeed)
            Wipe.wipe(kp.secretKey)
            val recovery = NewRecovery(
                RecoveryEnvelope.wrap(rcKeys.wrapKey, kit.memberId, cur.personalSk, cur.adminSeed, random),
                kp.publicKey,
            )
            val msg = SignedMessages.credentialsChange(kit.memberId, deviceId, null, recovery.canonical())
            val sig = Signer.signWithSeed(msg, cur.oldAuthSeed)
            val newKit = RecoveryKit(
                kit.serverUrl, kit.fingerprint, kit.serverId, kit.memberId, SecretKeyCodec.encode(sk), RecoveryCodeCodec.encode(rc), kit.adminSignPk,
            )
            when (val r = conn.api.updateCredentials(null, recovery, b64(sig), signer)) {
                is ApiResult.Ok -> OnboardingResult.Ok(newKit)
                is ApiResult.Failure ->
                    if (!r.error.outcomeUnknown()) fail(r.error.toChange())
                    else when (recoveryCodeActive(conn, kit.memberId, rcKeys.wrapKey)) {
                        true -> OnboardingResult.Ok(newKit)
                        else -> fail(OnboardingError.RecoveryCodeChangeUnconfirmed(newKit))
                    }
            }
        } finally {
            rcKeys.wipe()
            Wipe.wipe(rc)
        }
    }

    /**
     * [candidate](応答を失った作り直しで保持していたキット)の復旧コードが、いまサーバーで有効かを確かめる。
     * true = 新しい復旧コードが有効(このキットを保存し、古いキットは破棄してよい)。false = 有効でない(古い復旧コードのまま。
     * 作り直しをやり直す)。確かめられなければ失敗(キットは保持したまま、あとでもう一度呼ぶ)。パスワードは要らない。
     */
    suspend fun confirmRecoveryCode(candidate: RecoveryKit): OnboardingResult<Boolean> {
        val rc = RecoveryCodeCodec.decode(candidate.recoveryCodeDisplay) ?: return fail(OnboardingError.InvalidRecoveryCode)
        val sk = SecretKeyCodec.decode(candidate.secretKeyDisplay)
        if (sk == null) {
            Wipe.wipe(rc)
            return fail(OnboardingError.InvalidSecretKey)
        }
        try {
            val conn = when (val r = establish(connector, candidate.serverUrl, candidate.spkiFingerprint, candidate.serverId)) {
                is OnboardingResult.Err -> return r
                is OnboardingResult.Ok -> r.value
            }
            try {
                val rcKeys = Kdf.deriveRecoveryKeys(rc, sk, candidate.accountId)
                try {
                    val active = recoveryCodeActive(conn, candidate.accountId, rcKeys.wrapKey)
                        ?: return fail(OnboardingError.Network(gkx.sync.SignedCaller.NETWORK_ERROR))
                    return OnboardingResult.Ok(active)
                } finally {
                    rcKeys.wipe()
                }
            } finally {
                conn.close()
            }
        } finally {
            Wipe.wipe(rc)
            Wipe.wipe(sk)
        }
    }

    /**
     * サーバーの現在の `recovery_wrap`(署名なしの recovery-challenge で得られる)が、この RC の鍵で開けるか。
     * 開ければその RC が有効。確かめられなければ null。開いた中身はすぐゼロ化する。
     */
    private suspend fun recoveryCodeActive(conn: ServerConnection, memberId: String, rcWrapKey: ByteArray): Boolean? =
        when (val r = conn.api.recoveryChallenge(memberId)) {
            is ApiResult.Failure -> null
            is ApiResult.Ok -> {
                val opened = RecoveryEnvelope.unwrap(rcWrapKey, memberId, r.value.recoveryWrap)
                opened?.wipe()
                opened != null
            }
        }

    private class Current(val personalSk: ByteArray, val adminSeed: ByteArray?, val oldAuthSeed: ByteArray) {
        fun wipe() {
            Wipe.wipe(personalSk)
            adminSeed?.let { Wipe.wipe(it) }
            Wipe.wipe(oldAuthSeed)
        }
    }

    /** 共通: 入力検証 → 接続 → `/v1/me` → 旧 AK で E_wrap を開く(開けなければ [OnboardingError.WrongCredentials]。何も送らない)。 */
    private suspend fun <T> withCurrent(
        kit: KitConnectInfo,
        secretKeyText: String,
        deviceId: String,
        currentPassword: String,
        newPassword: String?,
        body: suspend (Current, ByteArray, ByteArray?, RequestSigner, ServerConnection) -> OnboardingResult<T>,
    ): OnboardingResult<T> {
        val sk = SecretKeyCodec.decode(secretKeyText) ?: return fail(OnboardingError.InvalidSecretKey)
        val oldPw = PasswordNormalizer.toKeyBytes(currentPassword)
        val newPw = newPassword?.let { PasswordNormalizer.toKeyBytes(it) }
        try {
            if (oldPw.isEmpty() || (newPassword != null && newPw!!.isEmpty())) return fail(OnboardingError.EmptyPassword)
            val present = try {
                deviceKeys.containsGuarded(deviceId)
            } catch (e: DeviceKeyStoreException) {
                return fail(OnboardingError.DeviceKeyUnavailable)
            }
            if (!present) return fail(OnboardingError.InvalidInput("device_id"))
            val conn = when (val r = establish(connector, kit.serverUrl, kit.fingerprint, kit.serverId)) {
                is OnboardingResult.Err -> return r
                is OnboardingResult.Ok -> r.value
            }
            try {
                val signer = DeviceRequestSigner(deviceId, deviceKeys)
                val me = when (val r = conn.api.me(signer)) {
                    is ApiResult.Failure -> return fail(r.error.toOnboarding(CLIENT_PROTO))
                    is ApiResult.Ok -> r.value
                }
                if (me.member.id != kit.memberId) return fail(OnboardingError.InvalidInput("member_id"))
                if (!acceptKdf(me.kdfParams)) {
                    return fail(OnboardingError.KdfParamsOutOfRange(me.kdfParams.opsLimit.toLong(), me.kdfParams.memLimitBytes))
                }
                if (me.member.role == "admin" && me.adminSignWrap == null) {
                    return fail(OnboardingError.CorruptedKeys("role=admin なのに admin_sign_wrap が無い"))
                }
                val oldKeys = try {
                    Kdf.deriveAccountKeys(oldPw, sk, kit.memberId, me.kdfSalt, me.kdfParams)
                } catch (e: IllegalStateException) {
                    return fail(OnboardingError.Network("鍵の導出に失敗: ${e.message}"))
                }
                val cur: Current
                try {
                    val personal = KeyEnvelope.unwrapPersonalKey(oldKeys.wrapKey, kit.memberId, me.eWrapPersonalSk)
                        ?: return fail(OnboardingError.WrongCredentials)
                    val admin = me.adminSignWrap?.let {
                        KeyEnvelope.unwrapAdminSignSeed(oldKeys.wrapKey, kit.memberId, it)
                            ?: run { Wipe.wipe(personal); return fail(OnboardingError.CorruptedKeys("admin_sign_wrap を開けない")) }
                    }
                    if (b64(SealedBox.publicKeyOf(personal)) != me.member.personalPkB64) {
                        Wipe.wipe(personal)
                        admin?.let { Wipe.wipe(it) }
                        return fail(OnboardingError.CorruptedKeys("復元した個人鍵がメンバーの公開鍵と一致しない"))
                    }
                    cur = Current(personal, admin, oldKeys.authSeed.copyOf())
                } finally {
                    oldKeys.wipe()
                }
                try {
                    return body(cur, sk, newPw, signer, conn)
                } finally {
                    cur.wipe()
                }
            } finally {
                conn.close()
            }
        } finally {
            Wipe.wipe(sk)
            Wipe.wipe(oldPw)
            newPw?.let { Wipe.wipe(it) }
        }
    }

    /**
     * `PUT /v1/me/credentials` の失敗(契約: 403 `current_auth_invalid` が旧パスワードの証明の失敗、403 `member_disabled` がメンバー無効)。
     * 401 は端末署名の失敗(`bad_signature` / `device_revoked` など)で旧パスワードとは無関係なので [OnboardingError.Api] にする。
     */
    private fun gkx.sync.ApiError.toChange(): OnboardingError = when {
        this is gkx.sync.ApiError.Forbidden && code == "current_auth_invalid" -> OnboardingError.WrongCredentials
        this is gkx.sync.ApiError.Forbidden && code == "member_disabled" -> OnboardingError.MemberDisabled
        else -> toOnboarding(CLIENT_PROTO)
    }
}
