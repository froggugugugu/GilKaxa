package gkx.app.wiring

import gkx.app.device.DeviceKeyVault
import gkx.app.vault.UnlockedSession
import gkx.crypto.Hashes
import gkx.crypto.KdfParams
import gkx.crypto.RandomSource
import gkx.crypto.SystemRandom
import gkx.platform.Clock
import gkx.platform.SystemClock
import gkx.storage.LocalDb
import gkx.storage.createSqlDriver
import kotlinx.coroutines.CoroutineDispatcher

/** 起動のどの段で失敗したか(ARCH §11.2 の順)。 */
enum class LaunchStage {
    /** libsodium の初期化(版の確認を含む)。 */
    CRYPTO,

    /** 端末の DB(`LocalDb.open`。移行を含む)。 */
    STORAGE,

    /** 導入済みかの判定(接続情報の読み込み・端末鍵の有無)。 */
    ACCOUNT,
}

/** 起動の失敗。Swift では `throws` になる(`@Throws`)。[message] は表示用で、秘密を含まない。 */
class LaunchException(val stage: LaunchStage, message: String, cause: Throwable? = null) : Exception(message, cause)

/** 組み立てに使う部品の束(テストで差し替える)。 */
internal class Wiring(
    val dataDirectory: String,
    val deviceKeys: DeviceKeyVault,
    val links: ServerLinks,
    val biometrics: BiometricUnlock,
    val clock: Clock,
    val random: RandomSource,
    val kdfParams: KdfParams,
    val acceptKdf: (KdfParams) -> Boolean,
    val dispatcher: CoroutineDispatcher,
    /** 解錠中の無操作で自動ロックするまでの時間(次の解錠から使う。[AppFactory.autoLockAfterMillis] で変える)。 */
    var autoLockAfterMillis: Long,
    /** 解錠中の自動同期の間隔。null なら自動同期しない(JVM の既定と、きっかけごとの動作を見ない既存のテスト)。 */
    val autoSync: AutoSyncTiming? = autoSyncDispatcher?.let { AutoSyncTiming() },
    /** 自動同期を走らせる dispatcher(iOS はメインスレッド。テストは仮想時間の dispatcher)。 */
    val autoSyncOn: CoroutineDispatcher = autoSyncDispatcher ?: dispatcher,
    /** この端末に置く SK(パスワードでの解錠で SK を入力させない)。本番は [platformSecretKeyStore]。 */
    val secretKeys: SecretKeyStore = InMemorySecretKeyStore(),
) {
    val accountPath: String get() = "$dataDirectory/${AccountRecord.FILE_NAME}"
}

/**
 * iOS アプリ(L5)が使う、Kotlin 側の組み立ての入口(ARCH §11.2)。順序は固定:
 * Platform(このクラスの生成: 端末鍵の保管先・HTTP エンジン)→ [prepareCrypto](libsodium)→ [openStorage](端末の DB)
 * → [launch](導入済みかの判定と、状態ごとのユースケースの生成)。Sync(PinnedTls・ApiClient・SyncEngine)は解錠のたびに組み立てる
 * (同期エンジンは解錠中の鍵で作り直しの計画を行うため)。
 *
 * 各段は何度呼んでもよく、[launch] は足りない段を自分で行う。Swift の `AppContainer` は段ごとに呼んで、失敗した段を表示する。
 * スレッド: 1 つの呼び出し元(メインスレッド)から使う。
 *
 * @param dataDirectory アプリのディレクトリ(端末の DB `gilkaxa.db` と接続情報 `account.json` を置く。無ければ作る)。
 */
class AppFactory internal constructor(private val w: Wiring) {
    /** 本番の既定(端末鍵は iOS が Keychain の仮実装・JVM がメモリ、生体の解錠は無し)。 */
    constructor(dataDirectory: String) : this(dataDirectory, platformDeviceKeyVault(), NoBiometricUnlock)

    /** 端末鍵の保管先と生体の口を差し替える(T32 の Secure Enclave 実装・T52 の Face ID 実装を入れる口)。 */
    constructor(dataDirectory: String, deviceKeys: DeviceKeyVault, biometrics: BiometricUnlock) : this(
        Wiring(
            dataDirectory, deviceKeys, PinnedServerLinks, biometrics, SystemClock, SystemRandom, KdfParams.DEFAULT, KdfParams::isAcceptable,
            callbackDispatcher, UnlockedSession.DEFAULT_AUTO_LOCK_MILLIS, secretKeys = platformSecretKeyStore(),
        ),
    )

    /**
     * **DEBUG・テスト専用**: 通信の代わりにプロセス内の模擬サーバー [loopback] を使う(本番のアプリから使わない)。
     * Swift のテストと XCUITest(T55)が、本物の組み立て(DB・鍵・同期・管理)を通信なしで動かすための口。
     * 端末鍵と SK はメモリ([InMemoryDeviceKeyVault] / [InMemorySecretKeyStore])、生体の解錠は無し。KDF は Argon2id の下限(1 回・8 KiB)にして速くする
     * (本番の方針上の下限より弱いので、この組み立てで作った鍵を本番に持ち込まない)。招待 QR は [LoopbackServer.issueInvite] で作る。
     */
    constructor(dataDirectory: String, loopback: LoopbackServer) : this(dataDirectory, loopback, NoBiometricUnlock)

    /**
     * **DEBUG・テスト専用**: [loopback] の組み立てに、生体の口 [biometrics] を差し込む(XCUITest が Face ID の解錠を通すため。T55)。
     * それ以外は上の `loopback` だけを取るコンストラクタと同じ。
     */
    constructor(dataDirectory: String, loopback: LoopbackServer, biometrics: BiometricUnlock) : this(
        Wiring(
            dataDirectory, InMemoryDeviceKeyVault(), loopback.links(), biometrics, SystemClock, SystemRandom, LOOPBACK_KDF,
            { !it.exceedsPolicyMaximum() }, callbackDispatcher, UnlockedSession.DEFAULT_AUTO_LOCK_MILLIS,
        ),
    )

    /**
     * 解錠中の無操作で自動ロックするまでの時間(ミリ秒。既定 5 分)。iOS の設定(`gkx.autoLockSeconds`)を渡す。
     * 次の解錠から使い、解錠中なら今のセッションにもすぐ反映する。0 以下は既定に戻す
     * (iOS の 0 は「背面に移ったらすぐロック」で、前面の無操作の時間ではないため。背面のロックは iOS 側の `AutoLockController`)。
     */
    var autoLockAfterMillis: Long
        get() = w.autoLockAfterMillis
        set(value) {
            val v = if (value > 0) value else UnlockedSession.DEFAULT_AUTO_LOCK_MILLIS
            w.autoLockAfterMillis = v
            runtime?.takeUnless { it.isClosed }?.applyAutoLock(v)
        }

    private var cryptoReady = false
    private var db: LocalDb? = null
    private var runtime: AppRuntime? = null

    /** libsodium を初期化する(静的リンクした版の確認を含む)。 */
    @Throws(LaunchException::class)
    fun prepareCrypto() {
        if (cryptoReady) return
        try {
            Hashes.sha256(ByteArray(0)) // 公開 API の最初の呼び出しで sodium_init と版の確認が走る
        } catch (t: Throwable) {
            throw LaunchException(LaunchStage.CRYPTO, "暗号ライブラリを初期化できない", t)
        }
        cryptoReady = true
    }

    /** 端末の DB を開く(新規なら作り、古ければ移行前に複製してから前進移行する)。 */
    @Throws(LaunchException::class)
    fun openStorage() {
        prepareCrypto()
        if (db != null || runtime?.isClosed == false) return
        val driver = try {
            createSqlDriver(w.dataDirectory, DB_FILE_NAME)
        } catch (t: Throwable) {
            throw LaunchException(LaunchStage.STORAGE, "端末の DB を開けない", t)
        }
        db = try {
            LocalDb.open(driver, { v -> "${w.dataDirectory}/$DB_FILE_NAME.v$v.bak" })
        } catch (t: Throwable) {
            runCatching { driver.close() }
            throw LaunchException(LaunchStage.STORAGE, "端末の DB を開けない(移行の失敗を含む)", t)
        }
    }

    /**
     * 導入済みかを判定し、状態に応じたユースケースを持つ [AppRuntime] を返す。開いている [AppRuntime] があればそれを返す。
     * 判定: 接続情報が無い → [AppState.NotEnrolled] / ある・端末鍵もある → [AppState.Locked] / 端末鍵が無い → [AppState.DeviceKeyMissing]。
     */
    @Throws(LaunchException::class)
    fun launch(): AppRuntime {
        runtime?.takeUnless { it.isClosed }?.let { return it }
        openStorage()
        val opened = checkNotNull(db)
        val record: AccountRecord?
        val keyPresent: Boolean
        try {
            record = readAppFile(w.accountPath)?.let { AccountRecord.parse(it) }
            keyPresent = record != null && w.deviceKeys.contains(record.deviceId)
        } catch (t: Throwable) {
            throw LaunchException(LaunchStage.ACCOUNT, "端末の接続情報を読めない", t)
        }
        db = null // 所有は AppRuntime へ移る(close で閉じる)
        return AppRuntime(w, opened, record, keyPresent).also { runtime = it }
    }

    companion object {
        const val DB_FILE_NAME: String = "gilkaxa.db"

        /** [LoopbackServer] の組み立てで使う KDF(Argon2id の下限)。 */
        private val LOOPBACK_KDF = KdfParams(1UL, 8192L)
    }
}
