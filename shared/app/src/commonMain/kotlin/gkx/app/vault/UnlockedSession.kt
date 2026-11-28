package gkx.app.vault

import gkx.domain.KeyHierarchy
import gkx.domain.PersonalKeys
import gkx.domain.VaultKey
import gkx.platform.Clock
import gkx.storage.KeyWrapRecord

/** ロック中(または自動ロック後)に復号を伴う操作をした。UI は解除画面へ誘導する。 */
class SessionLockedException : IllegalStateException("ロック中です。マスターパスワードで解除してください")

/**
 * 解除済みの鍵をメモリにだけ持つ(NFR: 復号済みの鍵を永続化しない)。個人秘密鍵と、開いた保管庫の鍵 VK を保持し、
 * [lock] で両方をゼロ化して破棄する。
 *
 * 自動ロック: 操作(鍵の取得・[touch])から [autoLockAfterMillis] 以上たってから次の操作が来たら、その場でロックして
 * [SessionLockedException] にする。時刻は注入した [clock] で判定する(NFR-010)。画面側のタイマーから
 * [checkAutoLock] を呼べば、操作が無くてもロックできる。単一スレッド(単一ライター)前提。
 */
class UnlockedSession(
    val memberId: String,
    personalKeys: PersonalKeys,
    private val clock: Clock,
    autoLockAfterMillis: Long = DEFAULT_AUTO_LOCK_MILLIS,
    private val keys: KeyHierarchy = KeyHierarchy(),
) {
    init {
        require(autoLockAfterMillis > 0) { "autoLockAfterMillis は正" }
    }

    /** 自動ロックまでの無操作の時間(ミリ秒。正)。解錠中に変えると、次の判定から新しい値で判定する(最後の操作の時刻は変えない)。 */
    var autoLockAfterMillis: Long = autoLockAfterMillis
        set(value) {
            require(value > 0) { "autoLockAfterMillis は正" }
            field = value
        }

    private var personal: PersonalKeys? = personalKeys
    private val vaultKeys = HashMap<String, VaultKey>()
    private var lastActivityMillis = clock.nowEpochMillis()

    /** ロックしたとき(手動・自動とも)に 1 回呼ばれる。画面側の復号済み表示の破棄に使う。 */
    var onLocked: (() -> Unit)? = null

    /** ロック済みか。自動ロックの期限を過ぎていればここでロックする。 */
    val isLocked: Boolean
        get() {
            checkAutoLock()
            return personal == null
        }

    /** 期限を過ぎていればロックする。ロックしたら true(すでにロック済みなら false)。 */
    fun checkAutoLock(): Boolean {
        if (personal == null) return false
        if (clock.nowEpochMillis() - lastActivityMillis >= autoLockAfterMillis) {
            lock()
            return true
        }
        return false
    }

    /** 操作があったことを記録して自動ロックの期限を延ばす。ロック済みなら [SessionLockedException]。 */
    fun touch() {
        ensureUnlocked()
        lastActivityMillis = clock.nowEpochMillis()
    }

    /**
     * 解錠中であることだけを確かめる(期限は延ばさない)。ロック済み・期限切れなら [SessionLockedException]。
     * 同期(409 の作り直し)や、同期のたびの一覧の読み直しのように、利用者の操作ではない処理はこちらを使う。
     */
    fun ensureUnlocked() {
        checkAutoLock()
        if (personal == null) throw SessionLockedException()
    }

    /** 個人秘密鍵と保管庫の鍵をゼロ化して破棄する。何度呼んでもよい。 */
    fun lock() {
        val was = personal != null
        personal?.wipe()
        personal = null
        for (vk in vaultKeys.values) vk.wipe()
        vaultKeys.clear()
        if (was) onLocked?.invoke()
    }

    /**
     * 保管庫 [vaultId] の鍵 VK を返す(開いたものはキャッシュする)。自分宛ての封筒([wraps])のうち、
     * 世代の大きい方から開く。開けなければ null(自分宛てでない = FR-004)。返した VK は [lock] でゼロ化される。
     */
    fun vaultKey(vaultId: String, wraps: List<KeyWrapRecord>): VaultKey? {
        ensureUnlocked() // 鍵を開くだけでは期限を延ばさない(延ばすのは利用者の操作の入口)
        vaultKeys[vaultId]?.let { return it }
        val p = personal ?: throw SessionLockedException()
        for (w in wraps.sortedByDescending { it.keyGeneration }) {
            val vk = keys.openVaultKey(w.wrappedVk, p) ?: continue
            vaultKeys[vaultId] = vk
            return vk
        }
        return null
    }

    companion object {
        /** 【仮定】既定は 5 分(設定画面で変えられる想定。T53)。 */
        const val DEFAULT_AUTO_LOCK_MILLIS: Long = 5 * 60 * 1000L
    }
}
