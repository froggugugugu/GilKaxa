package gkx.app.wiring

import gkx.app.admin.AdminApi
import gkx.app.admin.AdminError
import gkx.app.admin.AdminResult
import gkx.app.admin.MemberState
import gkx.app.admin.DeviceAdmin
import gkx.app.admin.MemberAdmin
import gkx.app.admin.RestoreAdmin
import gkx.app.admin.RosterPublisher
import gkx.app.admin.ServerIdentity
import gkx.app.device.DeviceRequestSigner
import gkx.app.device.RandomNonceSource
import gkx.app.device.restoreGuard
import gkx.app.importer.ExistingItem
import gkx.app.importer.ImportFailure
import gkx.app.importer.ImportPlan
import gkx.app.importer.ImportPlanResult
import gkx.app.importer.ImportPlanner
import gkx.app.importer.ImportedItem
import gkx.app.onboarding.DeviceEnrollUseCase
import gkx.app.onboarding.EnrollUseCase
import gkx.app.onboarding.EnrolledAccount
import gkx.app.onboarding.InviteRole
import gkx.app.onboarding.OnboardingError
import gkx.app.onboarding.OnboardingFlow
import gkx.app.onboarding.OnboardingResult
import gkx.app.onboarding.PasswordUnlockUseCase
import gkx.app.onboarding.RecoverUseCase
import gkx.app.onboarding.RecoveryKit
import gkx.app.onboarding.OnboardingApi
import gkx.app.recovery.FamilyRecoveryCompleted
import gkx.app.recovery.FamilyRecoveryNewDevice
import gkx.app.recovery.FamilyRecoveryOverview
import gkx.app.recovery.FamilyRecoveryRecord
import gkx.app.recovery.FamilyRecoverySetup
import gkx.app.recovery.FamilyRecoveryStatus
import gkx.app.recovery.FamilyRecoveryTicket
import gkx.app.recovery.FamilyRecoveryWatch
import gkx.app.recovery.PendingRecoveryStore
import gkx.app.recovery.RecoveryApi
import gkx.app.recovery.RecoveryApprovalPreview
import gkx.app.recovery.RecoveryError
import gkx.app.recovery.RecoveryResult
import gkx.domain.RosterStatus
import gkx.sync.SignedCaller
import gkx.app.vault.FamilyMember
import gkx.app.vault.SharingError
import gkx.app.vault.SharingResult
import gkx.app.vault.VaultAppearance
import gkx.app.vault.VaultSharing
import gkx.app.vault.VaultSummary
import gkx.app.vault.ConflictChoice
import gkx.app.vault.ItemConflict
import gkx.app.vault.ItemConflictCopier
import gkx.app.vault.ItemNotFoundException
import gkx.app.search.ItemSearchIndex
import gkx.app.vault.TrashedItem
import gkx.app.vault.ItemPayloadRebaser
import gkx.app.vault.ItemRepository
import gkx.app.vault.ItemView
import gkx.app.vault.NoPersonalVaultException
import gkx.app.vault.PasskeyHandoff
import gkx.app.vault.PasskeyImportStatus
import gkx.app.vault.PasswordChangeReview
import gkx.app.vault.PendingPasskeyImport
import gkx.app.vault.PreRestoreVersion
import gkx.app.vault.PreRestoreVersionNotFoundException
import gkx.app.vault.RejectedChange
import gkx.app.vault.RestoreMarkedItem
import gkx.app.vault.ReviewLogin
import gkx.app.vault.SessionLockedException
import gkx.app.vault.VaultPasswordReview
import gkx.app.vault.VaultPermissionException
import gkx.app.vault.LocalSyncStore
import gkx.app.vault.RestoreResyncPlanner
import gkx.app.vault.UnlockedSession
import gkx.crypto.SealedBox
import gkx.crypto.SecretKeyCodec
import gkx.crypto.Signer
import gkx.crypto.Wipe
import gkx.domain.LoginItem
import gkx.domain.PasskeyItem
import gkx.domain.UrlMatch
import gkx.domain.KeepBothOnConflict
import gkx.domain.KeyHierarchy
import gkx.domain.MemberRole
import gkx.domain.PersonalKeys
import gkx.domain.VaultRole
import gkx.platform.SystemClock
import gkx.platform.Clock
import gkx.storage.LocalDb
import gkx.sync.ApiClient
import gkx.sync.CLIENT_PROTO
import gkx.sync.ResealPlanner
import gkx.sync.RosterSync
import gkx.sync.RosterVerifier
import gkx.sync.SyncEngine
import gkx.sync.SyncReport
import gkx.sync.SyncStatus
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * アプリの状態(画面の切り替えに使う)。遷移:
 * ```
 * NotEnrolled --導入の完了 / キットで新端末登録--> Unlocked
 * Locked --解錠(パスワード + SK / 生体)--> Unlocked --lock / 自動ロック--> Locked
 * (どこからでも) --AppRuntime.close--> Closed
 * ```
 */
sealed interface AppState {
    /** 未導入(接続情報が無い)。[setup] で導入する。 */
    class NotEnrolled(val setup: AppSetup) : AppState

    /** 導入済みでロック中。[gate] で解錠する。 */
    class Locked(val gate: UnlockGate) : AppState

    /** 解錠中。 */
    class Unlocked(val vault: UnlockedVault) : AppState

    /**
     * 接続情報はあるが端末鍵が無い(Keychain の消去・別の端末への復元など)。この端末では解錠できない。
     * 利用者はキットで新端末登録をやり直す(本タスクではこの状態から導入へ戻す操作は用意していない。データの上書きを伴うため)。
     */
    class DeviceKeyMissing(val memberId: String, val deviceId: String) : AppState

    /** [AppRuntime.close] の後。 */
    data object Closed : AppState
}

/** 組み立て系の操作の結果(Swift では `AppResultOk` / `AppResultErr` を `as?` で見分ける)。 */
sealed interface AppResult<out T> {
    data class Ok<T>(val value: T) : AppResult<T>
    data class Err(val error: AppError) : AppResult<Nothing>
}

sealed interface AppError {
    /** 導入・解錠のユースケースの失敗(パスワード違い・通信・指紋の不一致など。文言は [OnboardingError] で選ぶ)。 */
    data class Onboarding(val error: OnboardingError) : AppError

    /** 生体の解錠が使えない(未設定・鍵を預けていない)。 */
    data object BiometricUnavailable : AppError

    /** 生体認証の取り消し・失敗・生体登録の変更で鍵が無効になった。 */
    data object BiometricCancelled : AppError

    /** 生体の口が返した鍵が、この端末の個人公開鍵・信頼の起点と一致しない。 */
    data object BiometricKeyMismatch : AppError

    /** 今の状態ではできない操作(導入の途中で完了を呼んだ・ロック中でない、など)。 */
    data class InvalidState(val detail: String) : AppError

    /** 保存の失敗など、利用者の入力では直らない失敗。[detail] は固定の文言。 */
    data class Internal(val detail: String) : AppError

    // ---- アイテム操作([UnlockedVault] の書き込みの口) ----

    /** ロック中(自動ロックを含む)。解錠し直す。 */
    data object Locked : AppError

    /** 個人保管庫がまだ無い(導入直後で初回の同期が済んでいない)。 */
    data object NoPersonalVault : AppError

    /** 書き込めない保管庫(閲覧のみのメンバー、またはメンバーでない)。 */
    data object ReadOnly : AppError

    /** アイテム(または印の付いた復元前の版)が無い・削除済み。 */
    data object NotFound : AppError

    /** 取り込みの入力が上限を超えた(全体を取り込まない)。 */
    data class ImportTooLarge(val reason: ImportFailure) : AppError

    /** 入力が `ItemSchema` の検証に通らない。 */
    data class InvalidItem(val issues: List<ItemFormIssue>) : AppError

    /** 内容を開けない(復元前の版を復号できない、保管庫の鍵が無い)。何も書いていない。 */
    data object Unreadable : AppError
}

/**
 * 起動後の状態を持ち、遷移させる(1 アプリに 1 つ)。[state] を購読して画面を切り替える。
 * 端末の DB はこれが所有し、[close] で閉じる。
 */
class AppRuntime internal constructor(
    internal val w: Wiring,
    private val db: LocalDb,
    record: AccountRecord?,
    deviceKeyPresent: Boolean,
) {
    private val _state = MutableStateFlow(
        when {
            record == null -> AppState.NotEnrolled(AppSetup(this))
            !deviceKeyPresent -> AppState.DeviceKeyMissing(record.memberId, record.deviceId)
            else -> AppState.Locked(UnlockGate(this, record))
        },
    )
    private var link: ServerLink? = null
    private var unlocked: UnlockedVault? = null

    /** 導入済みの接続情報(未導入なら null)。家族リカバリーの見張りは、ロック中でもこれと端末鍵だけで動く。 */
    private var account: AccountRecord? = record

    val state: StateFlow<AppState> get() = _state

    /** 今の状態([state] の値)。Swift から `StateFlow` を経由せずに読む。 */
    val currentState: AppState get() = _state.value

    var isClosed: Boolean = false
        private set

    /** [state] の変化をコールバックで受け取る(最初に現在の値が届く)。不要になったら [Watch.cancel]。 */
    fun watchState(onChange: (AppState) -> Unit): Watch = _state.watch(w.dispatcher, onChange)

    /** ロックしてから DB と接続を閉じる。何度呼んでもよい。 */
    fun close() {
        if (isClosed) return
        unlocked?.lock()
        isClosed = true
        link?.close()
        link = null
        db.close()
        _state.value = AppState.Closed
    }

    // ---- 遷移(AppSetup / UnlockGate / UnlockedVault から呼ぶ) ----

    /**
     * 導入・新端末登録の完了: 系統を DB に入れ(同期の前に。付録 B.3a)、接続情報を書いて(以後の起動は「導入済み」)、解錠中にする。
     * 鍵の所有は [account] から解錠中のセッションへ移る。
     * あわせて、確かめ済みの [secretKey] を端末に置き([Wiring.secretKeys])、[enableBiometrics] なら鍵を生体の口に預ける
     * (導入の直後から Face ID で戻れるようにする)。
     */
    internal fun completeEnrollment(account: EnrolledAccount, secretKey: String?, enableBiometrics: Boolean): AppResult<UnlockedVault> {
        val ak = account.trustedAdminSignPk
        if (ak == null || ak.size != Signer.PUBLIC_KEY_BYTES) {
            account.wipe()
            return AppResult.Err(AppError.Internal("信頼の起点(管理者の署名公開鍵)が無い"))
        }
        val record = AccountRecord(
            account.memberId, account.deviceId, account.role, account.serverUrl, account.fingerprint, account.serverId,
            ak.copyOf(), account.personalPublicKey.copyOf(), account.personalVaultId, w.clock.nowEpochMillis() / 1000,
        )
        try {
            account.restoreLineage?.applyTo(db)
            writeAppFileAtomically(w.accountPath, record.toJson())
            DeviceRevokedMark.clear(w.dataDirectory) // 新しい端末として登録し直した(前の端末の無効化の印は要らない)
        } catch (e: Exception) {
            account.wipe()
            return AppResult.Err(AppError.Internal("接続情報を保存できない"))
        }
        secretKey?.let { saveSecretKey(record.memberId, it) }
        if (enableBiometrics) w.biometrics.save(record.memberId, account.personalSecretKey, account.adminSignSeed)
        return openVault(record, PersonalKeys(account.personalPublicKey, account.personalSecretKey), account.adminSignSeed, account.role)
    }

    /**
     * 解錠した鍵から、セッション・アイテム・同期エンジン・(管理者なら)管理系を組み立てる。鍵の所有はここへ移る。
     * 同期エンジンは T74 の申し送りどおり、復元の宣言の検証([restoreGuard])と送り直しの計画([RestoreResyncPlanner])を付けて作る。
     */
    internal fun openVault(record: AccountRecord, personal: PersonalKeys, adminSeed: ByteArray?, role: InviteRole): AppResult<UnlockedVault> {
        fun discard(e: AppError): AppResult.Err {
            personal.wipe()
            adminSeed?.let { Wipe.wipe(it) }
            return AppResult.Err(e)
        }
        if (isClosed) return discard(AppError.InvalidState("closed"))
        account = record
        val guard = try {
            restoreGuard(record.serverId, record.trustedAdminSignPk)
        } catch (e: IllegalArgumentException) {
            return discard(AppError.Internal("server_id の形式が不正"))
        }
        val link = link ?: try {
            w.links.open(record.serverUrl, record.fingerprint).also { link = it }
        } catch (e: Exception) {
            return discard(AppError.Internal("接続を用意できない"))
        }
        val keys = KeyHierarchy(w.random)
        val session = UnlockedSession(record.memberId, personal, w.clock, w.autoLockAfterMillis, keys)
        val signer = DeviceRequestSigner(record.deviceId, w.deviceKeys)
        val nonces = RandomNonceSource(w.random)
        val api = ApiClient(link.transport, signer, nonces, w.clock, CLIENT_PROTO, link.isPinFailure)
        val store = LocalSyncStore(db, record.memberId, w.clock, onVaultDropped = { session.forgetVault(it) })
        val items = ItemRepository(db, session, w.clock, keys)
        // 名簿は、固定済みの server_id と管理者署名公開鍵で検証できたものだけを受け入れる(ADR-020 判断 3)
        val trustedAdminPk = record.trustedAdminSignPk.copyOf()
        val rosterVerifier = RosterVerifier { it.verify(record.serverId, trustedAdminPk) }
        val engine = SyncEngine(
            api, store, w.clock, ItemPayloadRebaser(db, session, keys), guard,
            planner = RestoreResyncPlanner(db, session, w.clock, keys),
            rosterVerifier = rosterVerifier,
            resealPlanner = ResealPlanner { items.planReseals() },
            // 衝突は両方を残す(FR-024。ADR-008 改訂): 409 で相手の版を上書きせず、自分の編集を写しとして送る
            policy = KeepBothOnConflict,
            conflictCopier = ItemConflictCopier(db, session, keys),
        )
        val rosterSync = RosterSync(api, store, record.serverId, rosterVerifier)
        val sharing = VaultSharing(db, session, api, rosterSync, keys, w.random)
        val seed = if (role == InviteRole.ADMIN) adminSeed else adminSeed?.let { Wipe.wipe(it); null }
        val admin = seed?.let {
            val adminApi = AdminApi(link.transport, signer, nonces, w.clock, CLIENT_PROTO, link.isPinFailure)
            val publisher = RosterPublisher(
                adminApi, db, rosterSync, record.memberId, record.personalPublicKey.copyOf(), it, trustedAdminPk, record.serverId,
            )
            val members = MemberAdmin(adminApi, MemberRole.ADMIN, it, ServerIdentity(record.serverUrl, record.fingerprint, record.serverId), publisher)
            AdminTools(
                members,
                DeviceAdmin(adminApi, MemberRole.ADMIN),
                RestoreAdmin(adminApi, MemberRole.ADMIN, it, record.serverId, store, w.clock, engine),
                ServerHealthMonitor(w.autoSyncOn, w.clock, { session.isLocked }) { members.serverHealth() },
            )
        }
        val onboardingApi = OnboardingApi(link.transport, nonces, w.clock, CLIENT_PROTO, link.isPinFailure)
        val recovery = FamilyRecoverySetup(
            RecoveryApi(onboardingApi, signer), db, session, rosterSync, record.deviceId, record.serverId,
            me = { onboardingApi.me(signer) },
            serverAdminIds = { store.members.filter { it.role == "admin" }.map { it.id }.toSet() },
            random = w.random, acceptKdf = w.acceptKdf,
        )
        val vault = UnlockedVault(
            record.memberId, record.deviceId, if (role == InviteRole.ADMIN) MemberRole.ADMIN else MemberRole.MEMBER,
            session, items, engine, admin, seed, w.dispatcher,
            PasskeyHandoff(db, session, items, passkeyInboxAt(w.dataDirectory), w.clock),
            sharing,
            rosterMissing = { db.roster().version == 0L },
            recovery = recovery,
            savedSecretKey = { savedSecretKey(record.memberId) },
            connectQrFor = { memberId ->
                db.roster().members.firstOrNull { it.memberId == memberId && it.status == RosterStatus.ACTIVE.wire }?.let {
                    RecoveryKit(record.serverUrl, record.fingerprint, record.serverId, memberId, "", "", record.trustedAdminSignPk.copyOf()).connectQrPayload()
                }
            },
            serverUrl = record.serverUrl,
            onSynced = { status -> noteRevocation(record.deviceId, status) },
            clock = w.clock,
        )
        vault.autoSync = w.autoSync?.let { timing ->
            AutoSync(w.autoSyncOn, timing, { engine.status.value }, { vault.isLocked }) { vault.syncNow().status }
        }
        session.onLocked = { onVaultLocked(vault, record) }
        unlocked = vault
        vault.importPendingPasskeys() // 拡張で作ったパスキーを先に保管庫へ入れる(画面が一覧を読む前に)
        _state.value = AppState.Unlocked(vault)
        vault.autoSync?.requestNow() // 解錠・導入の直後に同期する
        refreshServerHealth(vault) // 管理者なら、サーバーの異常を「開いたとき」に知る(FR-028 #3)
        return AppResult.Ok(vault)
    }

    /**
     * 確かめ済みの SK を表示形にそろえて端末に置く。置けなくても解錠・導入は止めない(次のパスワードでの解錠で SK を入力すればよい)。
     * 形式が読めない値は置かない。
     */
    internal fun saveSecretKey(memberId: String, secretKey: String) {
        val bytes = SecretKeyCodec.decode(secretKey) ?: return
        val display = try {
            SecretKeyCodec.encode(bytes)
        } finally {
            Wipe.wipe(bytes)
        }
        runCatching { w.secretKeys.save(memberId, display) }
    }

    /** 端末に置いた SK。無い・読めない・形式が壊れていれば null(SK を入力してもらう)。 */
    internal fun savedSecretKey(memberId: String): String? =
        runCatching { w.secretKeys.load(memberId) }.getOrNull()?.takeIf { s ->
            SecretKeyCodec.decode(s)?.also { Wipe.wipe(it) } != null
        }

    /** 自動ロックの時間を、解錠中のセッションにも反映する([AppFactory.autoLockAfterMillis])。 */
    internal fun applyAutoLock(millis: Long) {
        unlocked?.takeUnless { it.isLocked }?.session?.autoLockAfterMillis = millis
    }

    /**
     * アプリが前面に戻った(iOS の scenePhase `.active`)。解錠中なら、拡張で作ったパスキーを取り込んでから同期する。
     * ロック中・未導入なら何もしない。
     * 自動ロックの期限を過ぎていれば、ここでロックされる(同期はしない)。
     */
    fun onForeground() {
        val vault = unlocked?.takeUnless { it.isLocked } ?: return
        vault.importPendingPasskeys() // 裏にいるあいだに拡張で作ったパスキー
        vault.autoSync?.requestNow()
        refreshServerHealth(vault)
    }

    /** 自動で読むのは、自動同期が有効な組み立てのときだけ(JVM の既定では、利用者の操作なしに通信しない)。管理者でなければ何もしない。 */
    private fun refreshServerHealth(vault: UnlockedVault) {
        if (w.autoSync != null) vault.admin?.health?.refresh()
    }

    /** 接続が戻った(iOS の `NWPathMonitor` が使える経路を見つけた)。解錠中なら同期する。 */
    fun onNetworkAvailable() {
        unlocked?.takeUnless { it.isLocked }?.autoSync?.requestNow()
    }

    private fun onVaultLocked(vault: UnlockedVault, record: AccountRecord) {
        vault.autoSync?.stop()
        vault.admin?.health?.stop()
        vault.wipeAdminSeed()
        if (unlocked === vault) unlocked = null
        if (!isClosed) _state.value = AppState.Locked(UnlockGate(this, record))
    }

    // ---- 家族リカバリーの見張り(ADR-004 改訂 判断 8。端末署名だけで足りる。ロック中でも使える) ----

    /**
     * 同期の結果から、無効化の印([DeviceRevokedMark])をそろえる: 401 `device_revoked` なら残し、同期が通ったら消す
     * (サーバーがこの端末を受け付けている。古いバックアップからの復元で無効化が巻き戻ったときなど)。
     */
    private fun noteRevocation(deviceId: String, status: SyncStatus) {
        when {
            status is SyncStatus.AuthFailed && status.code == SyncStatusInfo.CODE_DEVICE_REVOKED -> DeviceRevokedMark.set(w.dataDirectory, deviceId)
            status is SyncStatus.Idle && DeviceRevokedMark.exists(w.dataDirectory) -> DeviceRevokedMark.clear(w.dataDirectory)
        }
    }

    /** 見張りの応答が「無効化された端末」なら印を残す(ロック中・同期の前でも、起動時の見張りで知ることがある)。 */
    private fun <T> RecoveryResult<T>.alsoNoteRevocation(): RecoveryResult<T> {
        if (this is RecoveryResult.Err && error == RecoveryError.DeviceRevoked) account?.let { DeviceRevokedMark.set(w.dataDirectory, it.deviceId) }
        return this
    }

    private fun recoveryWatch(): FamilyRecoveryWatch? {
        val record = account ?: return null
        // Keychain を読めないときも「見張れない」として返す(起動時・前面への復帰で自動で呼ばれる。例外を Swift へ出さない)
        if (isClosed || !runCatching { w.deviceKeys.contains(record.deviceId) }.getOrDefault(false)) return null
        val link = link ?: try {
            w.links.open(record.serverUrl, record.fingerprint).also { link = it }
        } catch (e: Exception) {
            return null
        }
        val caller = SignedCaller(link.transport, RandomNonceSource(w.random), w.clock, CLIENT_PROTO, link.isPinFailure)
        return FamilyRecoveryWatch(
            RecoveryApi(caller, DeviceRequestSigner(record.deviceId, w.deviceKeys)), record.memberId, record.deviceId,
            isAdmin = record.role == InviteRole.ADMIN,
            displayNames = { db.roster().members.associate { it.memberId to it.displayName } },
            acceptKdf = w.acceptKdf,
        )
    }

    /**
     * 家族リカバリーの要求の状態を読む。**起動時・前面への復帰・バックグラウンド更新で呼ぶ**(ロック中でも、同期が止まっていても、
     * 端末が無効化された後でも呼べる。解錠は要らない)。`alert` が非 null なら、自分への要求が進行中(端末内の通知と「止める」を出す)。
     * `undo` が非 null なら、自分のアカウントが家族リカバリーで復旧された(心当たりが無ければ [undoFamilyRecovery]。`undo` は取り消せる
     * 完了のうちいちばん新しいもので、すべては `undos`)。無効化された本人の端末でも、条件がそろえば読めて取り消せる。
     * 未導入・端末鍵が無いときは [RecoveryError.NotEnrolled]。無効化された端末で見張る要求が無ければ [RecoveryError.DeviceRevoked]。
     */
    suspend fun familyRecoveryStatus(): RecoveryResult<FamilyRecoveryStatus> =
        recoveryWatch()?.status()?.alsoNoteRevocation() ?: RecoveryResult.Err(RecoveryError.NotEnrolled)

    /** 復旧の要求を止める(本人・その要求の承認者・管理者)。ロック中でも、無効化された本人の端末からでも呼べる。 */
    suspend fun cancelFamilyRecovery(requestId: String): RecoveryResult<Unit> =
        recoveryWatch()?.cancel(requestId)?.alsoNoteRevocation() ?: RecoveryResult.Err(RecoveryError.NotEnrolled)

    /**
     * 家族リカバリーの完了を取り消す(30 日以内。復旧の前から有った端末だけ)。[oldPassword] は**復旧の前の**マスターパスワード。
     * [secretKey] が空なら端末に置いた SK(復旧の前の SK)を使う。成功したら、資格情報は復旧の前に戻り、復旧で登録された端末は
     * 無効になる。その後、パスワードを変え、復旧コードを作り直すよう案内する。
     */
    suspend fun undoFamilyRecovery(secretKey: String, oldPassword: String): RecoveryResult<Unit> = undoRecovery(null, secretKey, oldPassword)

    /**
     * 取り消す完了を選んで取り消す([requestId] は [familyRecoveryStatus] の `undos` の `requestId`)。30 日のあいだに復旧が
     * 2 度以上あったとき用。その完了より後の完了も、まとめて無かったことになる。[oldPassword] は**選んだ完了の直前の**
     * マスターパスワード。一覧に無い ID は [RecoveryError.UndoNotAvailable]。ほかは [undoFamilyRecovery] と同じ。
     */
    suspend fun undoFamilyRecoveryOf(requestId: String, secretKey: String, oldPassword: String): RecoveryResult<Unit> =
        undoRecovery(requestId, secretKey, oldPassword)

    private suspend fun undoRecovery(requestId: String?, secretKey: String, oldPassword: String): RecoveryResult<Unit> {
        val record = account ?: return RecoveryResult.Err(RecoveryError.NotEnrolled)
        val sk = if (secretKey.isNotBlank()) secretKey else savedSecretKey(record.memberId) ?: return RecoveryResult.Err(RecoveryError.InvalidSecretKey)
        // 取り消せても無効化は解けないので、印は消さない(断られたときは残す)
        return recoveryWatch()?.undo(sk, oldPassword, requestId)?.alsoNoteRevocation() ?: RecoveryResult.Err(RecoveryError.NotEnrolled)
    }

    internal fun newFamilyRecoveryNewDevice() = FamilyRecoveryNewDevice(
        w.links.asConnector(w.clock, w.random), w.deviceKeys,
        object : PendingRecoveryStore {
            override fun save(text: String) = w.secretKeys.save(PENDING_RECOVERY_KEY, text)
            override fun load(): String? = w.secretKeys.load(PENDING_RECOVERY_KEY)
            override fun clear() = w.secretKeys.remove(PENDING_RECOVERY_KEY)
        },
        w.random, w.kdfParams, w.clock,
    )

    private companion object {
        /** 始めた家族リカバリー(一時秘密鍵を含む)を、SK と同じ置き場(iOS は Keychain)に置くときの名前。 */
        const val PENDING_RECOVERY_KEY = "family-recovery-pending"
    }

    internal fun newEnrollUseCase() = EnrollUseCase(w.links.asConnector(w.clock, w.random), w.deviceKeys, w.random, w.kdfParams, w.clock)

    internal fun newDeviceEnrollUseCase() =
        DeviceEnrollUseCase(w.links.asConnector(w.clock, w.random), w.deviceKeys, w.random, w.acceptKdf, w.clock)

    internal fun newRecoverUseCase() = RecoverUseCase(w.links.asConnector(w.clock, w.random), w.deviceKeys, w.random, w.kdfParams, w.clock)

    internal fun newPasswordUnlockUseCase() = PasswordUnlockUseCase(w.links.asConnector(w.clock, w.random), w.deviceKeys, w.acceptKdf)
}

/**
 * 未導入のときの操作。招待 QR → パスワード → キット保存は [onboarding](既存の状態機械)を画面が直接進め、
 * `onboarding.next()` が true になったら [finishOnboarding] を呼ぶ。キットを持つ人の新端末登録は [enrollWithKit]。
 */
class AppSetup internal constructor(private val rt: AppRuntime) {
    val onboarding: OnboardingFlow = OnboardingFlow(rt.newEnrollUseCase())

    /** 導入の完了(キットの保存確認まで済んだ後)。生体の口には預けない(`finishOnboarding(enableBiometrics)` を参照)。 */
    fun finishOnboarding(): AppResult<UnlockedVault> = finishOnboarding(enableBiometrics = false)

    /**
     * 導入の完了(キットの保存確認まで済んだ後)。接続情報と系統と SK を保存し、解錠中の状態にする。
     * [enableBiometrics] なら鍵を生体の口に預ける(次のロックから Face ID で解錠できる)。
     */
    fun finishOnboarding(enableBiometrics: Boolean): AppResult<UnlockedVault> {
        if (rt.isClosed || (rt.currentState as? AppState.NotEnrolled)?.setup !== this) return AppResult.Err(AppError.InvalidState("not_enrolling"))
        val secretKey = onboarding.secretKeyDisplay()
        val account = onboarding.account() ?: return AppResult.Err(AppError.InvalidState("onboarding_not_done"))
        return rt.completeEnrollment(account, secretKey, enableBiometrics)
    }

    /**
     * キットの接続情報 QR(`gkx://connect?...`)を解釈できればサーバーの URL を返す(画面で接続先を見せて確かめてもらうため)。
     * 解釈できなければ null。通信はしない(指紋の照合は登録・復旧のときに行う)。
     */
    fun connectQrServerUrl(connectQr: String): String? = RecoveryKit.parseConnectQr(connectQr)?.serverUrl

    /**
     * キット(接続情報 QR `gkx://connect?...`)・SK・マスターパスワードで、この端末を新しく登録する(FR-014)。
     * 成功したら接続情報と系統を保存し、解錠中の状態にする。
     */
    suspend fun enrollWithKit(connectQr: String, secretKey: String, masterPassword: String, deviceName: String): AppResult<UnlockedVault> =
        enrollWithKit(connectQr, secretKey, masterPassword, deviceName, enableBiometrics = false)

    /** [enrollWithKit] に加え、[enableBiometrics] なら鍵を生体の口に預ける。SK は端末に置く。 */
    suspend fun enrollWithKit(
        connectQr: String,
        secretKey: String,
        masterPassword: String,
        deviceName: String,
        enableBiometrics: Boolean,
    ): AppResult<UnlockedVault> {
        if (rt.currentState !is AppState.NotEnrolled || rt.isClosed) return AppResult.Err(AppError.InvalidState("not_enrolling"))
        val kit = RecoveryKit.parseConnectQr(connectQr) ?: return AppResult.Err(AppError.Onboarding(OnboardingError.InvalidInput("connect_qr")))
        return when (val r = rt.newDeviceEnrollUseCase().enroll(kit, secretKey, masterPassword, deviceName)) {
            is OnboardingResult.Err -> AppResult.Err(AppError.Onboarding(r.error))
            is OnboardingResult.Ok ->
                if (rt.currentState !is AppState.NotEnrolled || rt.isClosed) {
                    r.value.wipe()
                    AppResult.Err(AppError.InvalidState("not_enrolling"))
                } else {
                    rt.completeEnrollment(r.value, secretKey, enableBiometrics)
                }
        }
    }

    // ---- 家族リカバリー(FR-023。パスワードもキットも無いとき。ADR-004 改訂) ----

    private val familyRecovery: FamilyRecoveryNewDevice by lazy { rt.newFamilyRecoveryNewDevice() }

    /**
     * 家族リカバリーを始める。[connectQr] は、管理者か家族の端末が出した接続 QR(`UnlockedVault.connectQrForMember`)。
     * 「復旧の QR」と照合の文字列を返す(通信はしない)。承認者の端末に QR を読んでもらい、照合の文字列を 2 台で見比べる。
     * 始めた内容は端末に残る(アプリを開き直したら [pendingFamilyRecovery])。前に始めたものがあれば捨てて作り直す。
     */
    fun beginFamilyRecovery(connectQr: String): RecoveryResult<FamilyRecoveryTicket> {
        if (rt.currentState !is AppState.NotEnrolled || rt.isClosed) return RecoveryResult.Err(RecoveryError.InvalidInput("not_enrolling"))
        return familyRecovery.begin(connectQr)
    }

    /** 始めた家族リカバリー(無ければ null)。 */
    fun pendingFamilyRecovery(): FamilyRecoveryTicket? = familyRecovery.pending()

    /** 始めた家族リカバリーをやめる(承認済みの要求は、承認者か本人のほかの端末で止める)。 */
    fun abandonFamilyRecovery() = familyRecovery.abandon()

    /**
     * 承認から 48 時間が過ぎた後に呼ぶ: 断片を受け取り、名簿で確かめ、**新しい**マスターパスワードで完了する。
     * 成功したら接続情報と系統を保存して解錠中になり、新しいキット(新しい SK と新しい復旧コード)を返す。画面はキットの保存へ進む。
     * まだ受け取れなければ [RecoveryError.NotAvailableYet](待機中・止められた・失効のどれかは区別できない)。
     * 応答を失ったら [RecoveryError.CompletionUnconfirmed]。通信が戻ってからもう一度呼ぶと、完了の確認だけをやり直す。
     */
    suspend fun finishFamilyRecovery(newPassword: String, deviceName: String, enableBiometrics: Boolean): RecoveryResult<FamilyRecoveryDone> {
        if (rt.currentState !is AppState.NotEnrolled || rt.isClosed) return RecoveryResult.Err(RecoveryError.InvalidInput("not_enrolling"))
        val done: FamilyRecoveryCompleted = when (val r = familyRecovery.finish(newPassword, deviceName)) {
            is RecoveryResult.Err -> return r
            is RecoveryResult.Ok -> r.value
        }
        if (rt.currentState !is AppState.NotEnrolled || rt.isClosed) {
            done.account.wipe()
            return RecoveryResult.Err(RecoveryError.InvalidInput("not_enrolling"))
        }
        return when (val r = rt.completeEnrollment(done.account, done.kit.secretKeyDisplay, enableBiometrics)) {
            is AppResult.Ok -> RecoveryResult.Ok(FamilyRecoveryDone(r.value, done.kit))
            is AppResult.Err -> RecoveryResult.Err(RecoveryError.InvalidInput("save_account"))
        }
    }

    /**
     * マスターパスワードを忘れたときの復旧(FR-009 / FR-014。`ops/recovery-password.md`)。キット(接続情報 QR・SK・復旧コード RC)と
     * **新しい**マスターパスワードで、この端末を新しく登録し、サーバーの資格情報を置き換える。旧パスワードも既存の端末も要らない。
     * 成功したら接続情報と系統を保存し、解錠中の状態にする。RC の誤りなどは理由を区別せず [OnboardingError.RecoveryFailed]。
     * 成功は管理者の画面の「直近の復旧」に出る(承認は要らない)。
     */
    suspend fun recoverWithKit(
        connectQr: String,
        secretKey: String,
        recoveryCode: String,
        newPassword: String,
        deviceName: String,
    ): AppResult<UnlockedVault> = recoverWithKit(connectQr, secretKey, recoveryCode, newPassword, deviceName, enableBiometrics = false)

    /** [recoverWithKit] に加え、[enableBiometrics] なら鍵を生体の口に預ける。SK は端末に置く。 */
    suspend fun recoverWithKit(
        connectQr: String,
        secretKey: String,
        recoveryCode: String,
        newPassword: String,
        deviceName: String,
        enableBiometrics: Boolean,
    ): AppResult<UnlockedVault> {
        if (rt.currentState !is AppState.NotEnrolled || rt.isClosed) return AppResult.Err(AppError.InvalidState("not_enrolling"))
        val kit = RecoveryKit.parseConnectQr(connectQr) ?: return AppResult.Err(AppError.Onboarding(OnboardingError.InvalidInput("connect_qr")))
        return when (val r = rt.newRecoverUseCase().recover(kit, secretKey, recoveryCode, newPassword, deviceName)) {
            is OnboardingResult.Err -> AppResult.Err(AppError.Onboarding(r.error))
            is OnboardingResult.Ok ->
                if (rt.currentState !is AppState.NotEnrolled || rt.isClosed) {
                    r.value.wipe()
                    AppResult.Err(AppError.InvalidState("not_enrolling"))
                } else {
                    rt.completeEnrollment(r.value, secretKey, enableBiometrics)
                }
        }
    }
}

/** 家族リカバリーの完了の結果。[kit] は新しいキット(古いキットは無効)。保存の確認まで画面で持つ。 */
class FamilyRecoveryDone(val vault: UnlockedVault, val kit: RecoveryKit)

/**
 * 導入済みでロック中のときの解錠の口。M1 の今回の実装はマスターパスワード + SK(サーバーの `/v1/me` で E_wrap を得て開く)。
 * 生体の口([unlockWithBiometrics])はインターフェース([BiometricUnlock])だけで、実体は T52 / T32。
 */
class UnlockGate internal constructor(private val rt: AppRuntime, private val record: AccountRecord) {
    val memberId: String get() = record.memberId
    val deviceId: String get() = record.deviceId
    val isAdmin: Boolean get() = record.role == InviteRole.ADMIN
    val serverUrl: String get() = record.serverUrl

    /** 生体の解錠が使えるか(T52 までは常に false)。 */
    val isBiometricAvailable: Boolean get() = rt.w.biometrics.isAvailable(record.memberId)

    private fun isMine(): Boolean = (rt.currentState as? AppState.Locked)?.gate === this && !rt.isClosed

    /** この端末に SK が置いてあるか(あれば、パスワードでの解錠で SK を入力させない)。 */
    val hasSavedSecretKey: Boolean get() = rt.savedSecretKey(record.memberId) != null

    /**
     * マスターパスワードと SK で解錠する(通信が要る)。[enableBiometrics] が true なら、開いた鍵を生体の口に預ける(次回から生体で開ける)。
     * [secretKey] が空なら端末に置いた SK を使う(置いていなければ `OnboardingError.InvalidSecretKey`)。入力された SK で
     * 解錠できたら、それを端末に置く(以後は入力させない)。
     * パスワードか SK の誤りは `AppError.Onboarding(OnboardingError.WrongCredentials)`。
     */
    suspend fun unlockWithPassword(secretKey: String, masterPassword: String, enableBiometrics: Boolean): AppResult<UnlockedVault> {
        if (!isMine()) return AppResult.Err(AppError.InvalidState("not_locked"))
        val typed = secretKey.isNotBlank()
        val sk = if (typed) secretKey else rt.savedSecretKey(record.memberId)
            ?: return AppResult.Err(AppError.Onboarding(OnboardingError.InvalidSecretKey))
        val keys = when (
            val r = rt.newPasswordUnlockUseCase().unlock(record.connectInfo(), record.deviceId, sk, masterPassword, record.personalPublicKey)
        ) {
            is OnboardingResult.Err -> return AppResult.Err(AppError.Onboarding(r.error))
            is OnboardingResult.Ok -> r.value
        }
        if (!isMine()) {
            keys.wipe()
            return AppResult.Err(AppError.InvalidState("not_locked"))
        }
        if (typed) rt.saveSecretKey(record.memberId, secretKey)
        if (enableBiometrics) rt.w.biometrics.save(record.memberId, keys.personalSecretKey, keys.adminSignSeed)
        return rt.openVault(record, PersonalKeys(keys.personalPublicKey, keys.personalSecretKey), keys.adminSignSeed, keys.role)
    }

    /** 生体で解錠する(通信は要らない)。預けた鍵が端末の個人公開鍵・信頼の起点と一致することを確かめる。 */
    suspend fun unlockWithBiometrics(): AppResult<UnlockedVault> {
        if (!isMine()) return AppResult.Err(AppError.InvalidState("not_locked"))
        if (!isBiometricAvailable) return AppResult.Err(AppError.BiometricUnavailable)
        val secrets = rt.w.biometrics.load(record.memberId) ?: return AppResult.Err(AppError.BiometricCancelled)
        val pk = SealedBox.publicKeyOf(secrets.personalSecretKey)
        val seedOk = secrets.adminSignSeed?.let { seed ->
            val kp = Signer.keyPairFromSeed(seed)
            Wipe.wipe(kp.secretKey)
            kp.publicKey.contentEquals(record.trustedAdminSignPk)
        } ?: true
        if (!pk.contentEquals(record.personalPublicKey) || !seedOk || !isMine()) {
            secrets.wipe()
            return AppResult.Err(if (isMine()) AppError.BiometricKeyMismatch else AppError.InvalidState("not_locked"))
        }
        val role = if (secrets.adminSignSeed != null) InviteRole.ADMIN else InviteRole.MEMBER
        return rt.openVault(record, PersonalKeys(pk, secrets.personalSecretKey), secrets.adminSignSeed, role)
    }
}

/** 管理者のときだけ返る管理系のユースケース。 */
class AdminTools internal constructor(
    val members: MemberAdmin,
    val devices: DeviceAdmin,
    val restore: RestoreAdmin,
    /** サーバーのセルフチェックの見張り(一覧の「管理」の入口の印と、管理画面の警告の元)。 */
    val health: ServerHealthMonitor,
)

/**
 * 解錠中の部品の束。[lock](または [session] の自動ロック)で鍵をゼロ化し、状態は [AppState.Locked] に戻る。
 * ロック後はこの束を使わない(次の解錠で作り直す)。
 */
class UnlockedVault internal constructor(
    val memberId: String,
    val deviceId: String,
    val role: MemberRole,
    val session: UnlockedSession,
    val items: ItemRepository,
    val sync: SyncEngine,
    /** 管理者のときだけ非 null。 */
    val admin: AdminTools?,
    private var adminSeed: ByteArray?,
    private val dispatcher: CoroutineDispatcher,
    private val passkeyHandoff: PasskeyHandoff,
    private val sharing: VaultSharing,
    private val rosterMissing: () -> Boolean,
    /** 家族リカバリーの操作(組み立てない構成 = テストでは null。そのときは `RecoveryError.InvalidInput`)。 */
    private val recovery: FamilyRecoverySetup? = null,
    private val savedSecretKey: () -> String? = { null },
    private val connectQrFor: (String) -> String? = { null },
    /** 接続先の URL(接続登録 QR の値。秘密ではない)。 */
    val serverUrl: String = "",
    /** 同期を 1 回終えるたびに呼ぶ(無効化の印をそろえる)。 */
    private val onSynced: (SyncStatus) -> Unit = {},
    /** 端末の時計(表示の残り時間に使う。版の順序の判定には使わない)。 */
    private val clock: Clock = SystemClock,
) {
    private fun <T> noRecovery(): RecoveryResult<T> = RecoveryResult.Err(RecoveryError.InvalidInput("recovery"))

    val isAdmin: Boolean get() = admin != null

    /** 自動同期(解錠の直後・書き込みの後・前面への復帰・接続の復帰・失敗の再試行)。ロックで止まる。 */
    internal var autoSync: AutoSync? = null

    /** 鍵をゼロ化して破棄したか(自動ロックの期限切れもここで判定する)。 */
    val isLocked: Boolean get() = session.isLocked

    val syncStatus: StateFlow<SyncStatus> get() = sync.status

    /** 今の同期の状態(平坦な形)。 */
    val currentSyncStatus: SyncStatusInfo get() = SyncStatusInfo.of(sync.status.value)

    /**
     * 今の同期の状態に対する、つながらないときの案内(FR-030。「Tailscale を開く」を出すか)。[deviceOnline] は端末の回線の有無
     * (iOS は `NetworkMonitor`)。
     */
    fun connectionHint(deviceOnline: Boolean): ConnectionHint = currentSyncStatus.connectionHint(serverUrl, deviceOnline)

    /** 同期の状態の変化をコールバックで受け取る(最初に現在の値が届く)。不要になったら [Watch.cancel]。 */
    fun watchSyncStatus(onChange: (SyncStatusInfo) -> Unit): Watch = sync.status.watch(dispatcher) { onChange(SyncStatusInfo.of(it)) }

    // ---- アイテム(Swift 向けの口。例外を投げず、失敗は AppResult / 空の一覧で返す) ----

    /** 個人保管庫の ID。まだ無い(初回の同期の前)・ロック中なら null。 */
    fun personalVaultIdOrNull(): String? = if (isLocked) null else try {
        items.personalVaultId()
    } catch (e: NoPersonalVaultException) {
        null
    }

    /** 最新版が削除でないアイテム(全保管庫)。ロック中は空。 */
    fun listItems(): List<ItemView> = readOr(emptyList()) { items.list() }

    /** 最新版(削除済み・無ければ null)。ロック中も null。 */
    fun item(vaultId: String, itemId: String): ItemView? = readOr(null) { items.get(vaultId, itemId) }

    /** 履歴(新しい版が先頭。削除の版も含む)。ロック中は空。 */
    fun itemHistory(vaultId: String, itemId: String): List<ItemView> = readOr(emptyList()) { items.history(vaultId, itemId) }

    /** 版の内容を平坦な形にする。削除の版・開けない版は null。 */
    fun itemForm(view: ItemView): ItemForm? = view.content?.let { ItemForm.of(it) }

    // ---- 保管庫と共有(FR-020 / FR-021 / FR-022。ADR-020) ----

    /** 端末が知っている保管庫(個人が先)。名前・メンバー・自分の権限・「持ち主が変わった」の印を含む。ロック中は空。 */
    fun vaults(): List<VaultSummary> = readOr(emptyList()) { sharing.vaults() }

    /** 保管庫 1 つ(無い・ロック中は null)。 */
    fun vault(vaultId: String): VaultSummary? = readOr(null) { sharing.vault(vaultId) }

    /** 家族(管理者が署名した名簿の人)。名簿がまだ無い・ロック中は空。 */
    fun family(): List<FamilyMember> = readOr(emptyList()) { sharing.family() }

    /** 保管庫に足せる人(名簿で有効・自分以外・まだメンバーでない)。 */
    fun shareCandidates(vaultId: String): List<FamilyMember> = readOr(emptyList()) { sharing.shareCandidates(vaultId) }

    /** 「持ち主が変わりました」を知らせた後に呼ぶ(印を消す)。 */
    fun acknowledgeVaultOwnerChange(vaultId: String) {
        if (!isLocked) runCatching { sharing.acknowledgeOwnerChange(vaultId) }
    }

    /** 共有の保管庫を作る(自分が持ち主)。成功なら保管庫の ID。 */
    suspend fun createSharedVault(name: String): SharingResult<String> = sharing.createSharedVault(name).afterSharing()

    /**
     * 共有の保管庫を、色とアイコンを選んで作る(FR-021 の 1 つ目)。[color] は [vaultColorChoices]、[icon] は [vaultIconChoices] の
     * 値か null(選ばない)。一覧に無い値は `SharingError.InvalidInput`(`color` / `icon`)。選んだ値は保管庫の情報(暗号文)に入り、
     * メンバー全員の端末で同じに見える([VaultSummary] の `color` / `icon`)。作成の後からは変えられない。
     */
    suspend fun createSharedVault(name: String, color: String?, icon: String?): SharingResult<String> =
        sharing.createSharedVault(name, color, icon).afterSharing()

    /** 共有の保管庫の作成で選べる色の ID(並びは表示の順。画面は ID から実際の色を決める。知らない ID は選択肢に出さない)。 */
    fun vaultColorChoices(): List<String> = VaultAppearance.colors

    /** 共有の保管庫の作成で選べるアイコンの ID(並びは表示の順。画面は ID から絵を決める。知らない ID は選択肢に出さない)。 */
    fun vaultIconChoices(): List<String> = VaultAppearance.icons

    /** 保管庫にメンバーを足す(持ち主だけ)。[canEdit] が false なら見るだけ。名簿で有効な人にだけ鍵を包む。 */
    suspend fun addVaultMember(vaultId: String, memberId: String, canEdit: Boolean): SharingResult<Unit> =
        sharing.addMember(vaultId, memberId, if (canEdit) VaultRole.EDITOR else VaultRole.VIEWER).afterSharing()

    /** メンバーの権限を変える(持ち主だけ)。 */
    suspend fun changeVaultMemberRole(vaultId: String, memberId: String, canEdit: Boolean): SharingResult<Unit> =
        sharing.changeRole(vaultId, memberId, if (canEdit) VaultRole.EDITOR else VaultRole.VIEWER).afterSharing()

    /** メンバーを外す(持ち主だけ)。鍵を作り直し、残りのメンバーへ包み直す。アイテムの封じ直しは続く同期で行う。 */
    suspend fun removeVaultMember(vaultId: String, memberId: String): SharingResult<Unit> = sharing.removeMember(vaultId, memberId).afterSharing()

    /** 自分から保管庫を抜ける(持ち主は抜けられない)。この端末からその保管庫を消す。 */
    suspend fun leaveVault(vaultId: String): SharingResult<Unit> = sharing.leave(vaultId).afterSharing()

    /** 保管庫の鍵を作り直す(持ち主だけ)。 */
    suspend fun rotateVaultKey(vaultId: String): SharingResult<Unit> = sharing.rotate(vaultId).afterSharing()

    // ---- 管理者: 家族の削除と、持ち主の居ない保管庫の指名(FR-022 / FR-023。ADR-020 判断 6) ----

    private fun notAdmin(): AdminResult.Err = AdminResult.Err(AdminError.NotAdmin)

    /**
     * 家族の一覧を、削除の確認に出す内容で返す(管理者だけ。並びはサーバーの順)。削除できる相手かどうかはここで決める
     * (画面で役割や状態を比べない)。保管庫の数は、この端末が入っている保管庫の範囲だけ([FamilyRemovalPreview])。
     */
    suspend fun familyRemovalPreviews(): AdminResult<List<FamilyRemovalPreview>> {
        val tools = admin ?: return notAdmin()
        val members = when (val r = tools.members.members()) {
            is AdminResult.Ok -> r.value
            is AdminResult.Err -> return r
        }
        // 端末の数は補助の情報。読めなければ 0 として出す(削除そのものは止めない)
        val devices = (tools.devices.devices() as? AdminResult.Ok)?.value.orEmpty()
        val shared = vaults().filter { !it.isPersonal }
        return AdminResult.Ok(
            members.map { m ->
                val blocked = when {
                    m.role == "admin" -> FamilyRemovalBlock.ADMIN
                    m.state == MemberState.DISABLED -> FamilyRemovalBlock.ALREADY_REMOVED
                    else -> null
                }
                FamilyRemovalPreview(
                    m.id, m.displayName, blocked == null, blocked,
                    activeDeviceCount = devices.count { it.device.memberId == m.id && it.device.active },
                    knownSharedVaultCount = shared.count { v -> v.members.any { it.memberId == m.id } },
                    knownOwnedVaultCount = shared.count { it.ownerMemberId == m.id },
                )
            },
        )
    }

    /** [memberId] の 1 人ぶん([familyRemovalPreviews] と同じ内容)。居なければ [AdminError.NotFound]。 */
    suspend fun familyRemovalPreview(memberId: String): AdminResult<FamilyRemovalPreview> = when (val r = familyRemovalPreviews()) {
        is AdminResult.Ok -> r.value.firstOrNull { it.memberId == memberId }?.let { AdminResult.Ok(it) } ?: AdminResult.Err(AdminError.NotFound)
        is AdminResult.Err -> r
    }

    /**
     * 家族を削除する(管理者だけ。**取り消せない**。画面は [familyRemovalPreview] の内容で確認を取ってから呼ぶ)。
     * その人の全端末が使えなくなり、入っていた共有の保管庫から外れる。名簿は削除と同時に新しい版に置き換わる(その人は無効で残る)。
     * 続けて 1 回同期し、この端末が持ち主の保管庫の鍵を作り直す(ほかの人が持ち主の保管庫は、その人の端末が次の同期で作り直す)。
     * 持ち主が居なくなった保管庫は結果の `ownerlessVaults` に入る([appointVaultOwner] で指名する)。
     * 管理者は削除できない([AdminError.CannotDisableAdmin])。
     */
    suspend fun removeFromFamily(memberId: String): AdminResult<FamilyRemovalDone> {
        val tools = admin ?: return notAdmin()
        val removed = when (val r = tools.members.removeFromFamily(memberId)) {
            is AdminResult.Ok -> r.value
            is AdminResult.Err -> return r
        }
        syncAndMaintain()
        return when (val r = ownerlessVaults()) {
            is AdminResult.Ok -> AdminResult.Ok(FamilyRemovalDone(removed, r.value, ownerlessUnknown = false))
            is AdminResult.Err -> AdminResult.Ok(FamilyRemovalDone(removed, emptyList(), ownerlessUnknown = true))
        }
    }

    /**
     * 持ち主の居ない共有の保管庫の一覧(管理者だけ。無ければ空)。メンバーが 1 人も残っていない保管庫は出ない。
     * 管理者の画面を開いたときと、家族の削除の後に読む。
     */
    suspend fun ownerlessVaults(): AdminResult<List<OwnerlessVaultView>> {
        val tools = admin ?: return notAdmin()
        val list = when (val r = tools.members.ownerlessVaults()) {
            is AdminResult.Ok -> r.value
            is AdminResult.Err -> return r
        }
        if (list.isEmpty()) return AdminResult.Ok(emptyList())
        val members = when (val r = tools.members.members()) {
            is AdminResult.Ok -> r.value.associateBy { it.id }
            is AdminResult.Err -> return r
        }
        return AdminResult.Ok(
            list.map { v ->
                OwnerlessVaultView(
                    v.vaultId, vault(v.vaultId)?.name,
                    v.memberIds.mapNotNull { id -> members[id]?.takeIf { it.state == MemberState.ACTIVE } }
                        .map { VaultOwnerCandidate(it.id, it.displayName, it.id == memberId) }
                        .sortedWith(compareBy({ it.displayName }, { it.memberId })),
                )
            },
        )
    }

    /**
     * 持ち主の居ない共有の保管庫に持ち主を指名する(管理者だけ。相手は [OwnerlessVaultView.candidates] の人)。
     * 指名された人は編集できる権限になり、その人の端末が次の同期で鍵を作り直す。続けて 1 回同期する(自分を指名したときは、
     * この端末が作り直す)。
     */
    suspend fun appointVaultOwner(vaultId: String, memberId: String): AdminResult<Unit> {
        val tools = admin ?: return notAdmin()
        val r = tools.members.appointVaultOwner(vaultId, memberId)
        if (r is AdminResult.Ok) syncAndMaintain()
        return r
    }

    private fun <T> SharingResult<T>.afterSharing(): SharingResult<T> {
        if (this is SharingResult.Ok) autoSync?.requestSoon()
        return this
    }

    /** 保管庫 [vaultId] に作る(共有の保管庫へ直接作るとき。既定の保存先は個人: [createItem])。成功なら作ったアイテムの ID。 */
    fun createItemIn(vaultId: String, form: ItemForm): AppResult<String> = write(form) { items.create(form.toContent(), vaultId) }.afterWrite()

    /**
     * アイテムを別の保管庫へ移す(移動先に新しく作り、元を削除する)。成功なら移動先でのアイテムの ID。
     * 画面は、共有へ移す前に「誰に見えるようになるか」を確かめること(FR-021)。
     */
    fun moveItem(vaultId: String, itemId: String, toVaultId: String): AppResult<String> = guarded { items.move(vaultId, itemId, toVaultId) }.afterWrite()

    /** 個人保管庫に作る。成功なら作ったアイテムの ID。 */
    fun createItem(form: ItemForm): AppResult<String> = write(form) {
        val vaultId = items.personalVaultId()
        items.create(form.toContent(), vaultId)
    }.afterWrite()

    /** 新しい版として保存する。削除済み・存在しなければ [AppError.NotFound]。 */
    fun updateItem(vaultId: String, itemId: String, form: ItemForm): AppResult<Unit> = write(form) {
        items.update(vaultId, itemId, form.toContent(), keepTags = form.tagsUnspecified)
    }.afterWrite()

    // ---- 階層タグと検索(FR-026。端末の中だけで行う。サーバーに問い合わせない) ----

    /**
     * タグだけを付け替える(どの種類でも。パスキーも)。入力は正規形にそろえる(`" 銀行 / メイン"` → `銀行/メイン`)。
     * いまと同じなら `Ok(false)`。保存できないタグ(長すぎる・多すぎる)は `InvalidItem`。
     */
    fun setItemTags(vaultId: String, itemId: String, tags: List<String>): AppResult<Boolean> =
        guarded { items.setTags(vaultId, itemId, tags) }.afterWrite()

    /**
     * 検索の索引(いまの一覧から作る。メモリの中だけ)。同期の状態が変わったら作り直す。打鍵ごとの検索は
     * [ItemSearchIndex.search] を呼ぶ(復号し直さない)。ロック中は空の索引。
     */
    fun searchIndex(): ItemSearchIndex = ItemSearchIndex(listItems())

    /** 削除する(削除の版を積む。履歴は残る)。 */
    fun deleteItem(vaultId: String, itemId: String): AppResult<Unit> = guarded { items.delete(vaultId, itemId) }.afterWrite()

    // ---- 自動入力(FR-019) ----

    /**
     * OS の候補ストアに載せる一覧(URL のあるログイン。端末が鍵を持つすべての保管庫から)。パスワードは含まない。
     * 順序は保管庫・アイテムの ID 順(同じ中身なら同じ一覧)。ロック中は空(呼び出し側はロック中に候補を消さないこと)。
     */
    fun autoFillIdentities(): List<AutoFillIdentity> = readOr(emptyList()) {
        items.list().mapNotNull { v ->
            val login = v.content as? LoginItem ?: return@mapNotNull null
            val url = login.url?.takeIf { UrlMatch.parse(it) != null } ?: return@mapNotNull null
            AutoFillIdentity(AutoFillIdentity.recordId(v.vaultId, v.itemId), url, login.username, login.hasOneTimeCode())
        }.sortedBy { it.recordId }
    }

    /**
     * OS の候補ストアに載せるパスキーの一覧(端末が鍵を持つすべての保管庫から)。秘密鍵は含まない。
     * 順序は保管庫・アイテムの ID 順。ロック中は空(呼び出し側はロック中に候補を消さないこと)。
     */
    fun passkeyIdentities(): List<PasskeyIdentity> = readOr(emptyList()) {
        items.list().mapNotNull { v ->
            val passkey = v.content as? PasskeyItem ?: return@mapNotNull null
            PasskeyIdentity(AutoFillIdentity.recordId(v.vaultId, v.itemId), passkey.relyingParty, passkey.username, passkey.credentialId, passkey.userHandle)
        }.sortedBy { it.recordId }
    }

    // ---- 拡張で作ったパスキーの取り込み(FR-017。ADR-018 (f)) ----

    /**
     * 自動入力拡張が受け渡し領域に置いたパスキーを、個人保管庫のアイテムにする(送信待ちに積み、ほかの編集と同じ自動同期で送る)。
     * 解錠の直後と前面への復帰で自動的に呼ばれる。同じものを繰り返し取り込んでも増えない。開けないファイルは消さずに残し、
     * その数を [PendingPasskeyImport.remaining] で返す。個人保管庫がまだ無ければ [AppError.NoPersonalVault](何も消さない)。
     */
    fun importPendingPasskeys(): AppResult<PendingPasskeyImport> = guarded { passkeyHandoff.importAll() }.also {
        when (it) {
            is AppResult.Ok -> {
                passkeyImportStatus = PasskeyImportStatus(it.value.remaining, failed = false)
                if (it.value.imported > 0) autoSync?.requestSoon()
            }
            // ロック中は何もしていないので、前の状態のまま。それ以外の失敗は捨てずに残す(解錠・前面への復帰の呼び出しは戻り値を見ない)
            is AppResult.Err -> if (it.error != AppError.Locked) passkeyImportStatus = passkeyImportStatus.copy(failed = true)
        }
    }

    /**
     * 直近の [importPendingPasskeys] のあとに受け渡し領域に残っているものの状態。まだ取り込みを試していなければ [PasskeyImportStatus.NONE]。
     * 画面は [PasskeyImportStatus.needsAttention] のときに「取り込めていないパスキーがある」と知らせる(中身は読めないので件数だけ)。
     */
    var passkeyImportStatus: PasskeyImportStatus = PasskeyImportStatus.NONE
        private set

    /** 拡張と同じ手順で、受け渡し領域にパスキーを 1 件置く(保管庫には書かない)。[LoopbackServer.stageSamplePasskey] 専用。 */
    internal fun stagePasskeyLikeTheExtension(item: PasskeyItem): Pair<String, String> = passkeyHandoff.stage(item)

    // ---- 他のアプリからの取り込み(FR-027) ----

    /**
     * 取り込みの計画を作る(まだ何も書かない)。取り込み先は個人保管庫で、すでにそこにあるものは取り込まない([ImportPlan.alreadyPresent])。
     * 画面はこの計画を見せ、利用者が承認したら [applyImport] に渡す。
     */
    fun planImport(input: List<ImportedItem>): AppResult<ImportPlan> = guarded { importPlan(input) }.let { r ->
        when (r) {
            is AppResult.Err -> r
            is AppResult.Ok -> when (val p = r.value) {
                is ImportPlanResult.Planned -> AppResult.Ok(p.plan)
                is ImportPlanResult.Failed -> AppResult.Err(AppError.ImportTooLarge(p.reason))
            }
        }
    }

    private fun importPlan(input: List<ImportedItem>): ImportPlanResult {
        val vaultId = items.personalVaultId()
        val existing = items.list(vaultId).mapNotNull { v -> v.content?.let { ExistingItem(v.itemId, it) } }
        return ImportPlanner.plan(input, existing)
    }

    /**
     * 承認された計画を個人保管庫に書く。成功なら書いた件数。書き込みは送信待ちに積まれ、ほかの編集と同じ自動同期で送られる。
     * 途中で失敗すると、そこまでの分は書かれている。同じ取り込みをやり直せば、書けた分は [ImportPlan.alreadyPresent] になり重複しない。
     */
    fun applyImport(plan: ImportPlan): AppResult<Int> = guarded {
        val vaultId = items.personalVaultId()
        var written = 0
        for (item in plan.items) {
            items.create(item.content, vaultId)
            written++
        }
        written
    }.also { if (it is AppResult.Ok && it.value > 0) autoSync?.requestSoon() }

    /** ゴミ箱(FR-025): 削除から 30 日以内のアイテム(新しい削除が先頭)。ロック中は空。 */
    fun trash(): List<TrashedItem> = readOr(emptyList()) { items.trash() }

    /**
     * ゴミ箱のアイテムを元の保管庫へ戻す。ゴミ箱に無ければ `NotFound`、見るだけの保管庫は `ReadOnly`、内容を開けなければ `Unreadable`。
     * 使うのは端末の写しだけ: サーバーが削除から 30 日で前の版を消した後でも、端末に残っていれば戻せる。削除の版しか端末に無い
     * (`TrashedItem.canRestore` が false)ときは `NotFound`。
     */
    fun restoreFromTrash(vaultId: String, itemId: String): AppResult<Unit> = guarded { items.restoreFromTrash(vaultId, itemId) }.afterWrite()

    /**
     * 履歴の版に戻す([itemHistory] の `ItemView.version`)。その版の内容が新しい版になり、あいだの版は履歴に残る。
     * いまと同じ内容なら何も書かず `Ok(false)`。
     */
    fun restoreItemVersion(vaultId: String, itemId: String, version: Long): AppResult<Boolean> =
        guarded { items.restoreVersion(vaultId, itemId, version) }.afterWrite()

    /**
     * 選択を待っている衝突(FR-024): 同じ版からの別々の編集がぶつかり、あとから届いた側の編集が「写し」として残っているもの。
     * 写しは一覧にもふつうのアイテムとして出る(`ItemView.conflictOf` が元のアイテムの ID)。同期の状態が変わるたびに読み直す。ロック中は空。
     */
    fun conflicts(): List<ItemConflict> = readOr(emptyList()) { items.conflicts() }

    /**
     * 衝突の写し [copyItemId] について、どちらを残すかを決める(利用者が選んだときだけ呼ぶ)。選ばれなかった側は履歴に残る。
     * 結果は同期で全端末に届く。写しでない・もう無いなら `NotFound`、見るだけの保管庫なら `ReadOnly`。
     */
    fun resolveConflict(vaultId: String, copyItemId: String, choice: ConflictChoice): AppResult<Unit> =
        guarded { items.resolveConflict(vaultId, copyItemId, choice) }.afterWrite()

    /** 恒久的に拒否されて送れなかった変更(古い順)。ロック中は空。 */
    fun rejectedChanges(): List<RejectedChange> = readOr(emptyList()) { items.rejectedChanges() }

    /** 拒否された変更を送信待ちに戻す。拒否された変更でなければ `Ok(false)`。 */
    fun retryRejected(id: Long): AppResult<Boolean> = guarded { items.retryRejected(id) }.afterWrite()

    /** 拒否された変更を破棄する(利用者が明示的に選んだときだけ)。拒否された変更でなければ `Ok(false)`。 */
    fun discardRejected(id: Long): AppResult<Boolean> = guarded { items.discardRejected(id) }

    /** 復元の印の付いたアイテム。ロック中は空。 */
    fun restoreMarkedItems(): List<RestoreMarkedItem> = readOr(emptyList()) { items.restoreMarkedItems() }

    /** アイテムの「復元前の版」(新しい版が先頭)。ロック中は空。 */
    fun preRestoreVersions(vaultId: String, itemId: String): List<PreRestoreVersion> =
        readOr(emptyList()) { items.preRestoreVersions(vaultId, itemId) }

    /** 「現在の版のままにする」。消した件数。 */
    fun keepCurrentVersion(vaultId: String, itemId: String): AppResult<Int> = guarded { items.keepCurrentVersion(vaultId, itemId) }.afterWrite()

    /** 「復元前の版を新しい版として送る」。印の付いた版でなければ [AppError.NotFound]、開けなければ [AppError.Unreadable]。 */
    fun restorePreRestoreVersion(orphanId: Long): AppResult<Unit> = guarded { items.restorePreRestoreVersion(orphanId) }.afterWrite()

    /**
     * 「パスワード変更を促す一覧」(FR-011。[PasswordChangeReview])。自分の個人保管庫のログインだけを名前順で返し、パスワードは含めない。
     * 管理者が端末を無効化したあと、本人がこの端末で開く(管理者の案内 `RevocationNotices.passwordChangePrompt` が指す一覧)。
     * 個人保管庫がまだ無い(初回の同期の前)・ロック中は空。
     */
    fun passwordChangeReview(): List<ReviewLogin> = readOr(emptyList()) {
        try {
            PasswordChangeReview.forPersonalVault(items)
        } catch (e: NoPersonalVaultException) {
            emptyList()
        }
    }

    /**
     * 共有の保管庫 [vaultId] の「パスワード変更を促す一覧」(FR-022 の 3 つ目。[VaultPasswordReview])。メンバーが外れた
     * (外した・自分から抜けた・家族から削除された)後と、鍵を作り直した後に、そのとき保管庫にあったログインとパスキーを出す。
     * 対象かどうか・どのアイテムを出すかはここで決める(画面で世代や日時を比べない)。対象でなければ null
     * (個人の保管庫・自分が入っていない保管庫・1 度も鍵を作り直しておらず作り直し待ちでもない保管庫・ロック中)。
     * 対象で、変更がすべて済んでいれば `items` が空。保管庫のメンバーなら、見るだけの人にも出す。
     * 同期の状態が変わるたびに読み直す(自動ロックの期限は延ばさない)。
     */
    fun sharedVaultPasswordReview(vaultId: String): VaultPasswordReview? = readOr(null) {
        val v = sharing.vault(vaultId)?.takeIf { !it.isPersonal && (it.rotationPending || it.keyGeneration > 1) } ?: return@readOr null
        VaultPasswordReview(v.id, v.name, v.rotationPending, v.canEdit, items.rotationReview(v.id, v.keyGeneration, all = v.rotationPending))
    }

    /**
     * [sharedVaultPasswordReview] を、変更を促すアイテムが 1 件以上ある共有の保管庫ぶん返す(保管庫の名前の順。無ければ空)。
     * 一覧の画面の入口や印に使う。
     */
    fun sharedVaultPasswordReviews(): List<VaultPasswordReview> = readOr(emptyList()) {
        sharing.vaults().filter { !it.isPersonal }.mapNotNull { sharedVaultPasswordReview(it.id) }.filter { it.items.isNotEmpty() }
            .sortedWith(compareBy({ it.vaultName ?: "" }, { it.vaultId }))
    }

    // ---- 家族リカバリー(FR-023。ADR-004 改訂)。見張り・停止・取り消しは `AppRuntime`(ロック中でも使える) ----

    /**
     * 自分のアカウントが家族リカバリーで復旧された記録(直近の同期の値。復旧されたことが無い・まだ同期していない・ロック中は null)。
     * 同期の状態が変わるたびに読み直す。30 日を過ぎた後も「復旧されました」を出せ、取り消されていれば
     * ([FamilyRecoveryRecord.isUndone])「復旧は取り消されました」を出す。
     */
    val familyRecoveryRecord: FamilyRecoveryRecord?
        get() = if (isLocked) null else sync.familyRecoveredAt?.let { FamilyRecoveryRecord(it, sync.familyRecoveryUndoneAt) }

    /**
     * 家族のだれかの家族リカバリーが進行中か(直近の同期の値。ADR-004 改訂 判断 8: 家族の誰かが本人に声をかけられるよう、
     * 家族全員の端末に出す)。無い・まだ同期していない・ロック中は空。同期の状態が変わるたびに読み直す。
     * 自分への要求も入る([FamilyRecoveryInProgress.isSelf]。自分への要求の「止める」は、ロック中でも使える
     * `AppRuntime.familyRecoveryStatus` の `alert` と `cancelFamilyRecovery` で出す)。並びは始まった順。
     */
    val familyRecoveriesInProgress: List<FamilyRecoveryInProgress>
        get() = readOr(emptyList()) {
            val pending = sync.recoveryPending
            if (pending.isEmpty()) return@readOr emptyList()
            val names = sharing.family().associate { it.memberId to it.displayName }
            val now = clock.nowEpochMillis() / 1000
            pending.sortedWith(compareBy({ it.requestedAt }, { it.memberId })).map {
                FamilyRecoveryInProgress(
                    it.memberId, names[it.memberId], it.memberId == memberId, it.requestedAt, it.availableAt,
                    secondsUntilAvailable = (it.availableAt - now).coerceIn(0, it.availableAt - it.requestedAt),
                )
            }
        }

    /** 設定の画面の内容(自分の設定・選べる人・自分を承認者に選んでいる人)。 */
    suspend fun familyRecoveryOverview(): RecoveryResult<FamilyRecoveryOverview> = recovery?.overview() ?: noRecovery()

    /**
     * 導入の後半の案内(FR-031): 承認者の選択 → 自動入力の有効化 のうち、次に出す段。[autoFillEnabled] は OS に聞いた値。
     * サーバーに設定を問い合わせる(通信できなければ承認者の段は `UNKNOWN` で、自動入力へ進める)。
     */
    suspend fun setupGuide(autoFillEnabled: Boolean): SetupGuide = SetupGuide.of(familyRecoveryOverview(), autoFillEnabled)

    /**
     * 承認者を決めて家族リカバリーを設定する(設定し直しも同じ)。今のマスターパスワードが要る。[secretKey] が空なら端末に置いた SK を使う。
     * 選んだ人が管理者(`ApproverCandidate.isServerAdmin`)なら、画面は呼ぶ前に注意を出す(禁止はしない)。
     */
    suspend fun setFamilyRecoveryApprover(approverMemberId: String, secretKey: String, masterPassword: String): RecoveryResult<FamilyRecoveryOverview> {
        val sk = if (secretKey.isNotBlank()) secretKey else savedSecretKey() ?: return RecoveryResult.Err(RecoveryError.InvalidSecretKey)
        return recovery?.configure(approverMemberId, sk, masterPassword) ?: noRecovery()
    }

    /** 家族リカバリーの設定をやめる。 */
    suspend fun removeFamilyRecovery(): RecoveryResult<FamilyRecoveryOverview> = recovery?.remove() ?: noRecovery()

    /** 承認者の端末: 復旧の QR を読み、承認の前に出す内容(本人の名前と照合の文字列)を返す。 */
    suspend fun previewRecoveryApproval(recoveryQr: String): RecoveryResult<RecoveryApprovalPreview> = recovery?.previewApproval(recoveryQr) ?: noRecovery()

    /** 承認者の端末: 承認して復旧の要求を始める(48 時間の待機が始まる)。照合の文字列を見比べ、本人が目の前に居ることを確かめてから呼ぶ。 */
    suspend fun approveRecovery(recoveryQr: String): RecoveryResult<Unit> = recovery?.approve(recoveryQr) ?: noRecovery()

    /**
     * 家族リカバリーを始める人([memberId])の新しい端末に読ませる接続 QR(接続先・証明書の指紋・その人のメンバー ID・管理者署名公開鍵)。
     * 秘密は入らない。名簿で `active` の人だけ(居なければ null)。ロック中は null。
     */
    fun connectQrForMember(memberId: String): String? = readOr(null) {
        session.ensureUnlocked()
        connectQrFor(memberId)
    }

    /** 書き込みに成功したら、少し待って同期する(続けて書けば 1 回にまとまる)。 */
    private fun <T> AppResult<T>.afterWrite(): AppResult<T> {
        if (this is AppResult.Ok) autoSync?.requestSoon()
        return this
    }

    private inline fun <T> readOr(fallback: T, block: () -> T): T = if (isLocked) fallback else try {
        block()
    } catch (e: SessionLockedException) {
        fallback
    }

    private inline fun <T> write(form: ItemForm, block: () -> T): AppResult<T> {
        if (isLocked) return AppResult.Err(AppError.Locked)
        val issues = form.issues()
        if (issues.isNotEmpty()) return AppResult.Err(AppError.InvalidItem(issues))
        return guarded(block)
    }

    /** 書き込みの例外を [AppError] に写す(Swift は Kotlin の例外を受けられないため。順序はサブクラスが先)。 */
    private inline fun <T> guarded(block: () -> T): AppResult<T> {
        if (isLocked) return AppResult.Err(AppError.Locked)
        return try {
            AppResult.Ok(block())
        } catch (e: SessionLockedException) {
            AppResult.Err(AppError.Locked)
        } catch (e: NoPersonalVaultException) {
            AppResult.Err(AppError.NoPersonalVault)
        } catch (e: VaultPermissionException) {
            AppResult.Err(if (e.message?.startsWith("保管庫の鍵が開けない") == true) AppError.Unreadable else AppError.ReadOnly)
        } catch (e: ItemNotFoundException) {
            AppResult.Err(AppError.NotFound)
        } catch (e: PreRestoreVersionNotFoundException) {
            AppResult.Err(AppError.NotFound)
        } catch (e: IllegalArgumentException) {
            AppResult.Err(AppError.InvalidItem(emptyList()))
        } catch (e: IllegalStateException) {
            AppResult.Err(AppError.Unreadable)
        } catch (e: Exception) {
            AppResult.Err(AppError.Internal("item_operation_failed"))
        }
    }

    /**
     * 1 回同期する(例外は投げない。結果は [SyncReport.status])。同期が済んだら、共有の後始末を行う(ADR-020):
     * 管理者の端末は名簿がまだ無ければ登録し、持ち主の端末は「作り直し待ち」の保管庫の鍵を作り直す。何か行ったらもう 1 回同期する
     * (封じ直しを送り、自分の変更を取り込む)。
     */
    suspend fun syncNow(): SyncReport {
        return syncAndMaintain()
    }

    private var rosterPublishTried = false

    private suspend fun syncAndMaintain(): SyncReport {
        val report = sync.syncOnce()
        onSynced(report.status)
        if (isLocked || (report.status !is SyncStatus.Idle && report.status !is SyncStatus.Incomplete)) return report
        var changed = false
        // 名簿の登録は、解錠ごとに 1 度だけ試みる(名簿を受けないサーバーに、同期のたびに問い合わせ続けない)
        if (!rosterPublishTried && admin != null && rosterMissing()) {
            rosterPublishTried = true
            changed = (admin.members.publishRosterIfNeeded() as? gkx.app.admin.AdminResult.Ok)?.value == true
        }
        if (sharing.rotatePending() > 0) changed = true
        return if (changed && !isLocked) sync.syncOnce() else report
    }

    /** 鍵をゼロ化してロックする。何度呼んでもよい。 */
    fun lock() = session.lock()

    internal fun wipeAdminSeed() {
        adminSeed?.let { Wipe.wipe(it) }
        adminSeed = null
    }
}
