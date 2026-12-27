package gkx.app.vault

import gkx.domain.KeyHierarchy
import gkx.domain.PersonalKeys
import gkx.domain.VaultKey
import gkx.platform.Clock
import gkx.domain.RosterStatus
import gkx.domain.VaultKeyV2Open
import gkx.domain.WrapSenderDecision
import gkx.domain.WrapSenderRule
import gkx.storage.KeyWrapRecord
import gkx.storage.LocalDb
import gkx.storage.VaultKind
import gkx.storage.VaultRecord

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
    /**
     * 共有の保管庫の包みを初めて使うとき、受け入れた送り主を DB に記録するか(ADR-020)。DB を読むだけの組み立て(自動入力拡張)は
     * false にする: その場合、まだ受け入れていない包みは使わない(本体が受け入れた世代だけを開く)。
     */
    private val recordWrapAcceptance: Boolean = true,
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
     * 保管庫 [vaultId] の鍵 VK を返す(開いたものはキャッシュする)。自分宛ての**匿名の**封筒([wraps] のうち送り主なし。
     * M1 の個人の保管庫の包み)を、世代の大きい方から開く。開けなければ null(自分宛てでない = FR-004)。
     * 返した VK は [lock] でゼロ化される。共有の保管庫(送り主つきの包み)は [vaultKeyFor] を使う。
     */
    fun vaultKey(vaultId: String, wraps: List<KeyWrapRecord>): VaultKey? {
        ensureUnlocked() // 鍵を開くだけでは期限を延ばさない(延ばすのは利用者の操作の入口)
        val p = personal ?: throw SessionLockedException()
        for (w in wraps.filter { it.wrappedBy == null }.sortedByDescending { it.keyGeneration }) {
            vaultKeys[cacheKey(vaultId, w.keyGeneration)]?.let { return it }
            val vk = keys.openVaultKey(w.wrappedVk, p) ?: continue
            vaultKeys[cacheKey(vaultId, w.keyGeneration)] = vk
            return vk
        }
        return null
    }

    private fun cacheKey(vaultId: String, generation: Long) = "$vaultId#$generation"

    /**
     * 保管庫 [vaultId] の世代 [generation](省略は保管庫の今の世代)の鍵を返す。開けなければ null。期限は延ばさない。
     *
     * - 個人の保管庫: 匿名の包み(M1。送り主なし)だけを開く。
     * - 共有の保管庫: 送り主つきの包みだけを開く(匿名の包みは使わない: サーバーが自分で作った鍵を差し込めるため)。
     *   送り主の公開鍵は、保存済みの(検証できた)名簿のその人のもの。使ってよいかは `WrapSenderRule` で決める(ADR-020):
     *   受け入れ済みの世代は当時と同じ送り主だけ、まだ受け入れていない世代は今の持ち主(名簿で `active`)か、過去の世代に限り
     *   名簿で `disabled` の人。開けて、中の保管庫 ID と世代が合ったときに、受け入れた送り主を記録する。
     */
    fun vaultKeyFor(db: LocalDb, vaultId: String, generation: Long? = null): VaultKey? {
        ensureUnlocked()
        val vault = db.getVault(vaultId) ?: return null
        val gen = generation ?: vault.keyGeneration
        vaultKeys[cacheKey(vaultId, gen)]?.let { return it }
        val p = personal ?: throw SessionLockedException()
        val wrap = db.listKeyWraps(vaultId, memberId).firstOrNull { it.keyGeneration == gen } ?: return null
        val vk = if (vault.kind == VaultKind.Personal) {
            if (wrap.wrappedBy != null) null else keys.openVaultKey(wrap.wrappedVk, p)
        } else {
            openSharedWrap(db, vault, wrap, p)
        } ?: return null
        vaultKeys[cacheKey(vaultId, gen)] = vk
        return vk
    }

    private fun openSharedWrap(db: LocalDb, vault: VaultRecord, wrap: KeyWrapRecord, p: PersonalKeys): VaultKey? {
        val sender = wrap.wrappedBy ?: return null
        val entry = db.roster().members.firstOrNull { it.memberId == sender }
        val accepted = db.acceptedWrapSender(vault.id, wrap.keyGeneration)
        val decision = WrapSenderRule.decide(
            wrapGeneration = wrap.keyGeneration,
            vaultGeneration = vault.keyGeneration,
            senderStatus = entry?.let { RosterStatus.fromWire(it.status) },
            senderIsOwner = sender == vault.ownerMember,
            acceptedSenderSame = accepted?.let { it == sender },
        )
        if (decision is WrapSenderDecision.Reject || entry == null) return null
        if (decision == WrapSenderDecision.Accept && !recordWrapAcceptance) return null
        val opened = keys.openVaultKeyV2(wrap.wrappedVk, vault.id, wrap.keyGeneration, entry.personalPk, p) as? VaultKeyV2Open.Opened ?: return null
        if (decision == WrapSenderDecision.Accept) db.recordWrapAcceptance(vault.id, wrap.keyGeneration, sender)
        return opened.key
    }

    /** 保管庫の鍵のキャッシュを捨てる(自分が保管庫から外れた・鍵を捨てるとき)。 */
    fun forgetVault(vaultId: String) {
        val prefix = "$vaultId#"
        for (k in vaultKeys.keys.filter { it.startsWith(prefix) }) vaultKeys.remove(k)?.wipe()
    }

    /** 自分の個人鍵を使う処理(送り主つきの包みを作る)。ロック中は [SessionLockedException]。鍵は外に持ち出さないこと。 */
    internal fun <T> withPersonalKeys(block: (PersonalKeys) -> T): T {
        ensureUnlocked()
        return block(personal ?: throw SessionLockedException())
    }

    companion object {
        /** 【仮定】既定は 5 分(設定画面で変えられる想定。T53)。 */
        const val DEFAULT_AUTO_LOCK_MILLIS: Long = 5 * 60 * 1000L
    }
}
