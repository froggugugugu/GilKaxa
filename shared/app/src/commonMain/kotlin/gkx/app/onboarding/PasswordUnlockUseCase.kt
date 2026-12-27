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
import gkx.crypto.SealedBox
import gkx.crypto.SecretKeyCodec
import gkx.crypto.Signer
import gkx.crypto.Wipe
import gkx.sync.ApiResult
import gkx.sync.CLIENT_PROTO

/**
 * 解錠で取り出した鍵。受け取った側(`UnlockedSession` など)へ所有が移る。使わずに捨てるときは [wipe]。
 * [role] と [status] はサーバー(`/v1/me`)が返した値。
 */
class UnlockedKeys internal constructor(
    val personalPublicKey: ByteArray,
    val personalSecretKey: ByteArray,
    /** 管理者のみ: 管理者署名鍵の種(32 バイト)。信頼の起点 `ak` と一致することを確かめてある。メンバーは null。 */
    val adminSignSeed: ByteArray?,
    val role: InviteRole,
    val status: String,
) {
    fun wipe() {
        Wipe.wipe(personalSecretKey)
        adminSignSeed?.let { Wipe.wipe(it) }
    }

    override fun toString(): String = "UnlockedKeys(role=$role, status=$status)"
}

/**
 * 導入済みの端末の解錠(マスターパスワード + シークレットキー SK)。M1 の暫定の経路(Face ID と Secure Enclave の解錠は T52 / T32)。
 *
 * 手順: 接続の固定(端末に保存した URL・指紋)と hello の確認 → 端末署名付きの `/v1/me` で E_wrap・ソルト・KDF パラメータを得る
 * → `kdf_params` を方針の範囲で検査 → P と SK から AK を導出 → E_wrap を開く(開けなければ [OnboardingError.WrongCredentials])
 * → 個人公開鍵の一致を確かめる → 管理者は `admin_sign_wrap` も開き、信頼の起点 `ak`(導入時に固定した値)と一致することを確かめる。
 * サーバーへは端末署名だけを送り、パスワード・SK・AK は送らない。通信できなければ解錠できない(オフラインの解錠は T52 の生体の口)。
 */
class PasswordUnlockUseCase internal constructor(
    private val connector: ServerConnector,
    private val deviceKeys: DeviceKeyVault,
    /** サーバーが返した `kdf_params` を受け入れるか。本番は `KdfParams.isAcceptable`(テストだけが軽い値を通すために差し替える)。 */
    private val acceptKdf: (KdfParams) -> Boolean,
) {
    constructor(connector: ServerConnector, deviceKeys: DeviceKeyVault) : this(connector, deviceKeys, KdfParams::isAcceptable)

    /**
     * @param kit 端末に保存した接続情報(URL・指紋・server_id・メンバー ID・信頼の起点 `ak`)。
     * @param expectedPersonalPk 端末に保存した個人公開鍵。サーバーの値と違えば [OnboardingError.CorruptedKeys](鍵のすり替えの疑い)。
     */
    suspend fun unlock(
        kit: KitConnectInfo,
        deviceId: String,
        secretKeyText: String,
        masterPassword: String,
        expectedPersonalPk: ByteArray?,
    ): OnboardingResult<UnlockedKeys> {
        val present = try {
            deviceKeys.containsGuarded(deviceId)
        } catch (e: DeviceKeyStoreException) {
            return fail(OnboardingError.DeviceKeyUnavailable)
        }
        if (!present) return fail(OnboardingError.InvalidInput("device_id"))
        val sk = SecretKeyCodec.decode(secretKeyText) ?: return fail(OnboardingError.InvalidSecretKey)
        val pw = PasswordNormalizer.toKeyBytes(masterPassword)
        try {
            if (pw.isEmpty()) return fail(OnboardingError.EmptyPassword)
            val conn = when (val r = establish(connector, kit.serverUrl, kit.fingerprint, kit.serverId)) {
                is OnboardingResult.Err -> return r
                is OnboardingResult.Ok -> r.value
            }
            try {
                val me = when (val r = conn.api.me(DeviceRequestSigner(deviceId, deviceKeys))) {
                    is ApiResult.Failure -> return fail(r.error.toOnboarding(CLIENT_PROTO))
                    is ApiResult.Ok -> r.value
                }
                if (me.member.id != kit.memberId) return fail(OnboardingError.CorruptedKeys("/v1/me のメンバー ID が端末の値と違う"))
                if (expectedPersonalPk != null && me.member.personalPkB64 != b64(expectedPersonalPk)) {
                    return fail(OnboardingError.CorruptedKeys("サーバーの個人公開鍵が端末の値と違う"))
                }
                if (!acceptKdf(me.kdfParams)) {
                    return fail(OnboardingError.KdfParamsOutOfRange(me.kdfParams.opsLimit.toLong(), me.kdfParams.memLimitBytes))
                }
                val isAdmin = me.member.role == "admin"
                if (isAdmin != (me.adminSignWrap != null)) {
                    return fail(
                        OnboardingError.CorruptedKeys(if (isAdmin) "role=admin なのに admin_sign_wrap が無い" else "role=member なのに admin_sign_wrap がある"),
                    )
                }
                val keys = Kdf.deriveAccountKeys(pw, sk, kit.memberId, me.kdfSalt, me.kdfParams)
                try {
                    val personal = KeyEnvelope.unwrapPersonalKey(keys.wrapKey, kit.memberId, me.eWrapPersonalSk)
                        ?: return fail(OnboardingError.WrongCredentials)
                    val pk = SealedBox.publicKeyOf(personal)
                    if (b64(pk) != me.member.personalPkB64) {
                        Wipe.wipe(personal)
                        return fail(OnboardingError.CorruptedKeys("開いた個人鍵がメンバーの公開鍵と一致しない"))
                    }
                    var seed: ByteArray? = null
                    if (me.adminSignWrap != null) {
                        val s = KeyEnvelope.unwrapAdminSignSeed(keys.wrapKey, kit.memberId, me.adminSignWrap)
                        if (s == null) {
                            Wipe.wipe(personal)
                            return fail(OnboardingError.CorruptedKeys("admin_sign_wrap を開けない"))
                        }
                        val kp = Signer.keyPairFromSeed(s)
                        Wipe.wipe(kp.secretKey)
                        if (!kp.publicKey.contentEquals(kit.adminSignPk)) {
                            Wipe.wipe(s)
                            Wipe.wipe(personal)
                            return fail(OnboardingError.CorruptedKeys("開いた管理者署名鍵が信頼の起点と一致しない"))
                        }
                        seed = s
                    }
                    val role = if (isAdmin) InviteRole.ADMIN else InviteRole.MEMBER
                    return OnboardingResult.Ok(UnlockedKeys(pk, personal, seed, role, me.member.status))
                } finally {
                    keys.wipe()
                }
            } finally {
                conn.close()
            }
        } finally {
            Wipe.wipe(sk)
            Wipe.wipe(pw)
        }
    }
}
