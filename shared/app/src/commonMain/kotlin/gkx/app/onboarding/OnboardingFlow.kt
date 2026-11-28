package gkx.app.onboarding

/**
 * 導入フローの状態(UI が購読する)。[unrecoverableIfBothLost] は全状態で true:
 * 「キット(SK + 復旧コード)とマスターパスワードの両方をなくすと復旧できない」旨を導入の全画面で出せる(FR-009)。
 */
sealed interface OnboardingState {
    val unrecoverableIfBothLost: Boolean get() = true

    /** 招待 QR の読み取り待ち。 */
    data object AwaitingInvite : OnboardingState

    /** 接続を固定し規約を確認済み。マスターパスワードの入力待ち。 */
    data class Connected(val invite: InviteQr) : OnboardingState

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
 */
class OnboardingFlow(private val enroll: EnrollUseCase) {
    private var session: EnrollSession? = null
    private var registered: EnrollRegistration? = null
    private var kitFlow: KitSaveFlow? = null
    private var done = false

    val state: OnboardingState
        get() {
            val reg = registered
            val kf = kitFlow
            return when {
                reg != null && kf != null && done -> OnboardingState.Done(reg.account.memberId, reg.account.role, reg.account.status)
                reg != null && kf != null -> OnboardingState.SavingKit(reg.account.memberId, reg.account.role, reg.account.status, kf.state)
                session != null -> OnboardingState.Connected(session!!.invite)
                else -> OnboardingState.AwaitingInvite
            }
        }

    suspend fun scanInvite(qrText: String): OnboardingResult<Unit> {
        if (registered != null) return fail(OnboardingError.InvalidInput("state"))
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
        return when (val r = enroll.register(s, displayName, deviceName, masterPassword)) {
            is OnboardingResult.Err -> r
            is OnboardingResult.Ok -> {
                registered = r.value
                kitFlow = KitSaveFlow(r.value.kit)
                s.close() // SK のバイト列と接続を閉じる(表示形式はキットに残る)
                session = null
                OnboardingResult.Ok(Unit)
            }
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

    /** 導入完了後に鍵を受け取る。受け取った側が Keychain 等へ保管して `wipe()` する。完了前は null。 */
    fun account(): EnrolledAccount? = if (done) registered?.account else null

    /** フローを捨てる(接続を閉じ SK をゼロ化)。 */
    fun cancel() {
        session?.close()
        session = null
    }
}
