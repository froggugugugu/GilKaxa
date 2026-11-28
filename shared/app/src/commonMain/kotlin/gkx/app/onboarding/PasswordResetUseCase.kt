package gkx.app.onboarding

import gkx.app.device.DeviceKeyVault
import gkx.app.device.DeviceRequestSigner
import gkx.crypto.Kdf
import gkx.crypto.KdfParams
import gkx.crypto.KeyEnvelope
import gkx.crypto.PasswordNormalizer
import gkx.crypto.RandomSource
import gkx.crypto.SealedBox
import gkx.crypto.SecretKeyCodec
import gkx.crypto.Signer
import gkx.crypto.SystemRandom
import gkx.crypto.Wipe
import gkx.sync.ApiResult
import gkx.sync.CLIENT_PROTO
import gkx.sync.RequestSigner

/**
 * 新しいマスターパスワードでの資格情報の置き換え(A.2 の AK が変わるため、E_wrap・admin_sign_wrap・account_auth_pk・ソルトが全部変わる)。
 * 【契約に無い API】`protocol/openapi.yaml` に対応するエンドポイントが無い。必要な形(提案):
 * `PUT /v1/me/credentials`(端末署名で認証)で、本文の [CredentialUpdate] のフィールドを 1 トランザクションで置き換える。
 */
class CredentialUpdate(
    val memberId: String,
    val kdfSalt: ByteArray,
    val kdfParams: KdfParams,
    val accountAuthPk: ByteArray,
    val eWrapPersonalSk: ByteArray,
    /** 管理者のみ。 */
    val adminSignWrap: ByteArray?,
)

/** 資格情報を送る口。サーバー API が契約に入るまでは実装を持たない(テストは模擬)。 */
fun interface CredentialUpdatePort {
    suspend fun replaceCredentials(update: CredentialUpdate, signer: RequestSigner): ApiResult<Unit>
}

/** 個人鍵(と管理者署名鍵)をどこから得るか。 */
sealed interface ResetSource {
    /** 現在のマスターパスワードと SK で E_wrap を開く(パスワードを変えたいとき)。 */
    class CurrentPassword(val password: String) : ResetSource

    /**
     * この端末が解錠済みで、個人鍵をメモリに持っているとき(パスワードを忘れたが端末は解錠できる)。
     * [adminSignSeed] は管理者のときだけ必要。渡した配列はこのユースケースではゼロ化しない(呼び出し側の所有)。
     */
    class UnlockedDevice(val personalSecretKey: ByteArray, val adminSignSeed: ByteArray?) : ResetSource
}

/**
 * キット(接続情報 + SK)+ 新しいマスターパスワードでのアクセス回復。`E_wrap` を新パスワード由来の wrapKey で包み直す。
 * 【重要】SK だけでは回復できない: E_wrap を開く鍵(AK)は旧パスワードにも依存するため、
 * 旧パスワードか、解錠済みの端末([ResetSource.UnlockedDevice])のどちらかが要る。両方なければ復旧不能(M2 の家族リカバリーの範囲)。
 */
class PasswordResetUseCase(
    private val connector: ServerConnector,
    private val deviceKeys: DeviceKeyVault,
    private val port: CredentialUpdatePort,
    private val random: RandomSource = SystemRandom,
    private val kdfParams: KdfParams = KdfParams.DEFAULT,
) {
    /** [deviceId] は登録済みの自端末(`/v1/me` と資格情報更新の署名に使う)。 */
    suspend fun reset(
        kit: KitConnectInfo,
        secretKeyText: String,
        deviceId: String,
        newPassword: String,
        source: ResetSource,
    ): OnboardingResult<Unit> {
        val sk = SecretKeyCodec.decode(secretKeyText) ?: return fail(OnboardingError.InvalidSecretKey)
        val newPw = PasswordNormalizer.toKeyBytes(newPassword)
        try {
            if (newPw.isEmpty()) return fail(OnboardingError.EmptyPassword)
            if (!deviceKeys.contains(deviceId)) return fail(OnboardingError.InvalidInput("device_id"))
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
                return rewrap(kit, sk, newPw, me, source, signer)
            } finally {
                conn.close()
            }
        } finally {
            Wipe.wipe(sk)
            Wipe.wipe(newPw)
        }
    }

    private suspend fun rewrap(
        kit: KitConnectInfo,
        sk: ByteArray,
        newPw: ByteArray,
        me: MeInfo,
        source: ResetSource,
        signer: RequestSigner,
    ): OnboardingResult<Unit> {
        var personalSk: ByteArray? = null
        var adminSeed: ByteArray? = null
        val owned = source is ResetSource.CurrentPassword
        try {
            when (source) {
                is ResetSource.CurrentPassword -> {
                    val oldPw = PasswordNormalizer.toKeyBytes(source.password)
                    val oldKeys = try {
                        Kdf.deriveAccountKeys(oldPw, sk, kit.memberId, me.kdfSalt, me.kdfParams)
                    } finally {
                        Wipe.wipe(oldPw)
                    }
                    try {
                        personalSk = KeyEnvelope.unwrapPersonalKey(oldKeys.wrapKey, kit.memberId, me.eWrapPersonalSk)
                            ?: return fail(OnboardingError.WrongCredentials)
                        if (me.adminSignWrap != null) {
                            adminSeed = KeyEnvelope.unwrapAdminSignSeed(oldKeys.wrapKey, kit.memberId, me.adminSignWrap)
                                ?: return fail(OnboardingError.CorruptedKeys("admin_sign_wrap を開けない"))
                        }
                    } finally {
                        oldKeys.wipe()
                    }
                }
                is ResetSource.UnlockedDevice -> {
                    personalSk = source.personalSecretKey
                    adminSeed = source.adminSignSeed
                    if (b64(SealedBox.publicKeyOf(source.personalSecretKey)) != me.member.personalPkB64) {
                        return fail(OnboardingError.CorruptedKeys("端末の個人鍵がメンバーの公開鍵と一致しない"))
                    }
                    if (me.adminSignWrap != null && adminSeed == null) return fail(OnboardingError.InvalidInput("admin_sign_seed"))
                }
            }
            val salt = random.nextBytes(Kdf.SALT_BYTES)
            val keys = Kdf.deriveAccountKeys(newPw, sk, kit.memberId, salt, kdfParams)
            try {
                val authKp = Signer.keyPairFromSeed(keys.authSeed)
                Wipe.wipe(authKp.secretKey)
                val update = CredentialUpdate(
                    memberId = kit.memberId,
                    kdfSalt = salt,
                    kdfParams = kdfParams,
                    accountAuthPk = authKp.publicKey,
                    eWrapPersonalSk = KeyEnvelope.wrapPersonalKey(keys.wrapKey, kit.memberId, personalSk!!, random),
                    adminSignWrap = adminSeed?.let { KeyEnvelope.wrapAdminSignSeed(keys.wrapKey, kit.memberId, it, random) },
                )
                return when (val r = port.replaceCredentials(update, signer)) {
                    is ApiResult.Failure -> fail(r.error.toOnboarding(CLIENT_PROTO))
                    is ApiResult.Ok -> OnboardingResult.Ok(Unit)
                }
            } finally {
                keys.wipe()
            }
        } finally {
            if (owned) {
                personalSk?.let { Wipe.wipe(it) }
                adminSeed?.let { Wipe.wipe(it) }
            }
        }
    }
}
