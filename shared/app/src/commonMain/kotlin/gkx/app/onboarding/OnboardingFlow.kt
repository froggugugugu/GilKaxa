package gkx.app.onboarding

/**
 * 導入フローの状態(UI が購読する)。[unrecoverableIfBothLost] は全状態で true:
 * 「キット(SK + 復旧コード)とマスターパスワードの両方をなくすと復旧できない」旨を導入の全画面で出せる(FR-009)。
 */
sealed interface OnboardingState {
    val unrecoverableIfBothLost: Boolean get() = true

    /** 招待 QR の読み取り待ち。 */
    data object AwaitingInvite : OnboardingState

    /**
     * 接続を固定し規約を確認済み。マスターパスワードの入力待ち。
     * [registrationUnconfirmed] が true なら、登録の応答を失って成否を確かめられていない(鍵は保持中)。
     * UI は「通信を確認して再試行」を出し、[OnboardingFlow.retryRegistration] を呼ぶ。
     */
    data class Connected(val invite: InviteQr, val registrationUnconfirmed: Boolean = false) : OnboardingState

    /** 登録済み。キットの保存確認中([save] が [KitSaveState.Confirmed] になるまで次へ進めない)。 */
    data class SavingKit(val memberId: String, val role: InviteRole, val status: String, val save: KitSaveState) : OnboardingState

    /** 導入完了。 */
    data class Done(val memberId: String, val role: InviteRole, val status: String) : OnboardingState
}

/**
 * 導入の順序(招待 QR → 接続固定 → マスターパスワード → 登録 → キット保存確認 → 完了)を守る状態機械。
 *
 * ```
 * AwaitingInvite --scanInvite(ok)--> Connected --submitPassword(ok)--> SavingKit --next(保存確認済みのみ)--> Done
 *       ^                               |  (失敗は状態を変えずエラーを返す)          (キット側の遷移は KitSaveFlow)
 *       +----------- back -------------+
 * ```
 * 登録(redeem)後は先頭へ戻れない(アカウントは作成済み)。[back] は SavingKit ではキットの保存確認を一段戻す。
 * 登録の応答を失った場合は Connected のまま保留し([OnboardingState.Connected.registrationUnconfirmed])、[retryRegistration] で確かめる。
 * その間は [back] / 招待の読み直しを受けない(保留中の鍵を捨てないため。捨てるのは明示的な [cancel] だけ)。
 */
class OnboardingFlow(private val enroll: EnrollUseCase) {
    private var session: EnrollSession? = null
    private var registered: EnrollRegistration? = null
    private var kitFlow: KitSaveFlow? = null
    private var done = false
    private var handedOver = false

    val state: OnboardingState
        get() {
            val reg = registered
            val kf = kitFlow
            return when {
                reg != null && kf != null && done -> OnboardingState.Done(reg.account.memberId, reg.account.role, reg.account.status)
                reg != null && kf != null -> OnboardingState.SavingKit(reg.account.memberId, reg.account.role, reg.account.status, kf.state)
                session != null -> OnboardingState.Connected(session!!.invite, session!!.registrationUnconfirmed)
                else -> OnboardingState.AwaitingInvite
            }
        }

    suspend fun scanInvite(qrText: String): OnboardingResult<Unit> {
        if (registered != null) return fail(OnboardingError.InvalidInput("state"))
        if (session?.registrationUnconfirmed == true) return fail(OnboardingError.RegistrationUnconfirmed)
        return when (val r = enroll.connect(qrText)) {
            is OnboardingResult.Err -> r
            is OnboardingResult.Ok -> {
                session?.close() // 読み直し
                session = r.value
                OnboardingResult.Ok(Unit)
            }
        }
    }

    suspend fun submitPassword(displayName: String, deviceName: String, masterPassword: String): OnboardingResult<Unit> {
        val s = session
        if (s == null || registered != null) return fail(OnboardingError.InvalidInput("state"))
        return accept(s, enroll.register(s, displayName, deviceName, masterPassword))
    }

    /** 応答を失った登録の成否を確かめて続行する(保留中でなければ何もしない)。 */
    suspend fun retryRegistration(): OnboardingResult<Unit> {
        val s = session
        if (s == null || registered != null || !s.registrationUnconfirmed) return fail(OnboardingError.InvalidInput("state"))
        return accept(s, enroll.resume(s))
    }

    private fun accept(s: EnrollSession, r: OnboardingResult<EnrollRegistration>): OnboardingResult<Unit> = when (r) {
        is OnboardingResult.Err -> r
        is OnboardingResult.Ok -> {
            registered = r.value
            kitFlow = KitSaveFlow(r.value.kit)
            s.close() // SK のバイト列と接続を閉じる(表示形式はキットに残る)
            session = null
            OnboardingResult.Ok(Unit)
        }
    }

    fun markKitSaved(method: KitSaveMethod) { kitFlow?.takeUnless { done }?.markSaved(method) }
    fun confirmKit(enteredSecretKey: String, enteredRecoveryCode: String) {
        kitFlow?.takeUnless { done }?.confirm(enteredSecretKey, enteredRecoveryCode)
    }
    fun restartKit() { kitFlow?.takeUnless { done }?.restart() }

    fun back() {
        when {
            done -> Unit
            kitFlow != null -> kitFlow!!.back()
            session?.registrationUnconfirmed == true -> Unit // 保留中の鍵を捨てない
            session != null -> { session!!.close(); session = null }
        }
    }

    /** 次へ。キットの保存確認が済んでいるときだけ進む(戻り値 true)。それ以外は何もしない。 */
    fun next(): Boolean {
        val kf = kitFlow ?: return false
        if (done) return false
        if (!kf.proceed()) return false
        done = true
        return true
    }

    /**
     * 導入完了後に鍵を受け取る。受け取った側が Keychain 等へ保管して `wipe()` する。完了前は null。
     * 一度でも受け取ったら、鍵の所有は呼び出し側へ移る([cancel] はゼロ化しない)。
     */
    fun account(): EnrolledAccount? = if (done) registered?.account?.also { handedOver = true } else null

    /** 導入完了後の SK(キットの表示形)。端末に置いて、パスワードでの解錠で入力させないために使う。完了前は null。 */
    internal fun secretKeyDisplay(): String? = if (done) registered?.kit?.secretKeyDisplay else null

    /**
     * フローを捨てる(接続を閉じ、SK と、まだ渡していない鍵をゼロ化する)。
     * 登録済みで [account] を受け取る前に捨てると、その端末では鍵を失う(キットがあれば新端末登録・復旧で戻せる)。
     * 登録の応答を保留中に捨てると、登録済みだった場合そのアカウントは誰も開けなくなる(UI は警告すること)。
     */
    fun cancel() {
        try {
            session?.close()
        } finally {
            session = null
            if (!handedOver) registered?.account?.wipe()
        }
    }
}
