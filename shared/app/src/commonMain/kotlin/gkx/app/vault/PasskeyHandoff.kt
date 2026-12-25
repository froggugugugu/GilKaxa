package gkx.app.vault

import gkx.app.passkey.PasskeyInbox
import gkx.app.passkey.PasskeyInboxEntry
import gkx.crypto.Wipe
import gkx.domain.ItemSchema
import gkx.domain.ItemContent
import gkx.domain.LoginItem
import gkx.domain.PasskeyItem
import gkx.domain.VaultKey
import gkx.platform.Clock
import gkx.storage.LocalDb

/** 受け渡し領域にあり、まだ保管庫のアイテムになっていないパスキー。[item] の秘密鍵は呼び出し側がゼロ化する。 */
class PendingPasskey(val vaultId: String, val itemId: String, val item: PasskeyItem) {
    override fun toString(): String = "PendingPasskey($vaultId/$itemId)"
}

/**
 * 受け渡し領域にあり、まだ保管庫に入っていないログイン(FR-047)。[isUpdate] が true なら、保管庫にあるアイテム [itemId] の
 * 新しい値(パスワードの更新)。false なら新しいログイン。
 */
class PendingLogin(val vaultId: String, val itemId: String, val item: LoginItem, val isUpdate: Boolean) {
    override fun toString(): String = "PendingLogin($vaultId/$itemId, update=$isUpdate)"
}

/**
 * 取り込みの結果。[imported] は保管庫のアイテムにした数、[remaining] は取り込めずに受け渡し領域に残した数
 * (形が違う・大きすぎる・鍵が合わない・この端末の個人保管庫のものでない・規則に合わない・件数の上限を超えた。消さない)。
 * 取り込みは済んだがサーバーへまだ届いていないために置いてあるファイルは [remaining] に数えない(届けば消える)。
 */
data class PendingPasskeyImport(val imported: Int, val remaining: Int)

/**
 * 直近の取り込みのあとに、受け渡し領域に残っているものの状態(画面が「取り込めていないパスキーがある」と知らせるため)。
 * [remaining] は取り込めずに残っているファイルの数(その端末にしか無く、同期されない。取り込み済みで送信を待っているだけの
 * ファイルは数えない)。[failed] は取り込み自体ができなかった(個人保管庫がまだ無い・その鍵が開けない・置き場が読めない)。
 * 件数とフラグだけで、中身は持たない。
 */
data class PasskeyImportStatus(val remaining: Int, val failed: Boolean) {
    /** 利用者に知らせることがあるか。 */
    val needsAttention: Boolean get() = remaining > 0 || failed

    companion object {
        val NONE = PasskeyImportStatus(0, false)
    }
}

/**
 * 拡張で作ったパスキーの受け渡し(ADR-018 (f))。
 *
 * - 拡張: [stage] で受け渡し領域に置く(端末の DB には書かない)。[pending] で、置いたばかりのものも読める(登録の直後に使えるように)
 * - 本体: [importAll] で保管庫のアイテムにする(同じアイテム ID のまま。送信待ちに積む)。ファイルは、そのアイテムの版がサーバーに
 *   届いた(`seq` が付いた)後の回に消す。端末の DB への書き込みは電源断で失われうる(iOS は WAL + `synchronous=NORMAL`)ので、
 *   サイトに登録済みの鍵の写しを、サーバーに届く前に 1 つにしない
 *
 * 置き先は個人保管庫だけ(新しいアイテムの保存先は常に個人。FR-021)。鍵は [UnlockedSession] から借りる。
 */
class PasskeyHandoff(
    private val db: LocalDb,
    private val session: UnlockedSession,
    private val items: ItemRepository,
    private val inbox: PasskeyInbox,
    private val clock: Clock,
    private val newId: () -> String = ::randomUuid,
) {
    /**
     * [item] を個人保管庫の鍵で封じて受け渡し領域に置き、(保管庫 ID, アイテム ID) を返す。書き終えてから戻る。
     * 個人保管庫が無ければ [NoPersonalVaultException]、鍵が開けなければ [VaultPermissionException]、[item] が規則に合わなければ
     * [IllegalArgumentException]。書けなければ例外(何も残らない)。
     */
    fun stage(item: PasskeyItem): Pair<String, String> {
        session.ensureUnlocked()
        val errors = ItemSchema.validate(item)
        require(errors.isEmpty()) { "パスキーが規則に合わない: ${errors.size} 件" }
        val vaultId = items.personalVaultId()
        val vk = session.vaultKeyFrom(db, vaultId) ?: throw VaultPermissionException("保管庫の鍵が開けない: $vaultId")
        val itemId = newId()
        inbox.put(vk, vaultId, itemId, item, clock.nowEpochMillis() / 1000)
        return vaultId to itemId
    }

    /**
     * 新しいログインを個人保管庫の鍵で封じて受け渡し領域に置き、(保管庫 ID, アイテム ID) を返す(FR-047。保管庫には書かない)。
     * 失敗の例外は [stage] と同じ。
     */
    fun stageLogin(item: LoginItem): Pair<String, String> {
        session.ensureUnlocked()
        val errors = ItemSchema.validate(item)
        require(errors.isEmpty()) { "ログインが規則に合わない: ${errors.size} 件" }
        val vaultId = items.personalVaultId()
        val vk = session.vaultKeyFrom(db, vaultId) ?: throw VaultPermissionException("保管庫の鍵が開けない: $vaultId")
        val itemId = newId()
        inbox.putItem(vk, vaultId, itemId, 1, item, clock.nowEpochMillis() / 1000)
        return vaultId to itemId
    }

    /**
     * 個人保管庫のログイン [itemId] のパスワードの更新を受け渡し領域に置く(ADR-018 改訂 判断 3)。変えるのはパスワードだけで、
     * ほかの項目は、いま見えている最新の値(未取り込みの更新があればその値)をそのまま入れる。版は「見えている最新の版 + 1」。
     * まだ取り込まれていない新しいログインなら、版 1 のまま置き直す。相手が無い・削除済み・ログインでない・個人保管庫のものでないは false
     * (何も置かない)。個人保管庫が無い・鍵が開けない・書けないは例外([stage] と同じ)。
     */
    fun stageLoginUpdate(vaultId: String, itemId: String, password: String): Boolean {
        session.ensureUnlocked()
        if (vaultId != items.personalVaultId()) return false
        val vk = session.vaultKeyFrom(db, vaultId) ?: throw VaultPermissionException("保管庫の鍵が開けない: $vaultId")
        val staged = pendingLogins().firstOrNull { it.itemId == itemId }
        val stored = items.get(vaultId, itemId)
        val (base, version) = when {
            stored != null -> (staged?.item ?: stored.content as? LoginItem ?: return false) to stored.version + 1
            staged != null && !staged.isUpdate -> staged.item to 1L
            else -> return false
        }
        val next = base.copy(password = password)
        require(ItemSchema.validate(next).isEmpty()) { "ログインが規則に合わない" }
        inbox.putItem(vk, vaultId, itemId, version, next, clock.nowEpochMillis() / 1000)
        return true
    }

    /**
     * 受け渡し領域にあって、まだ保管庫に入っていないログイン(新規と更新。アイテム ID 順)。[importAll] が取り込めるものだけを返す
     * (条件は [openImportableContent])。拡張は、これを保管庫の値に重ねて候補と値を出す(保存の直後から新しい値で自動入力できる)。
     * 個人保管庫がまだ無い・その鍵が開けないときは空。
     */
    fun pendingLogins(): List<PendingLogin> {
        session.ensureUnlocked()
        val vaultId = try {
            items.personalVaultId()
        } catch (e: NoPersonalVaultException) {
            return emptyList()
        }
        val entries = inbox.scan { isImported(vaultId, it) }.entries
        if (entries.isEmpty()) return emptyList()
        val vk = session.vaultKeyFrom(db, vaultId) ?: return emptyList()
        return entries.mapNotNull { e ->
            when (val c = openImportableContent(e, vaultId, vk)) {
                is LoginItem -> PendingLogin(e.vaultId, e.itemId, c, e.isUpdate)
                is PasskeyItem -> null.also { Wipe.wipe(c.privateKey) }
                else -> null
            }
        }
    }

    /**
     * 受け渡し領域の 1 件を「この端末の個人保管庫へ取り込めるもの」として開く。取り込めないものは null。
     * 条件: 個人保管庫あて・個人保管庫の鍵で置かれた版として開ける・[ItemSchema.validate] に通る・中身が
     * パスキー(新しいアイテムだけ)かログイン(新しいアイテムか更新)。拡張が重ねて読むのも、本体が取り込むのも、ここを通ったものだけ。
     */
    private fun openImportableContent(entry: PasskeyInboxEntry, personalVaultId: String, vk: VaultKey): ItemContent? {
        if (entry.vaultId != personalVaultId) return null
        val content = inbox.openContent(vk, entry) ?: return null
        val ok = ItemSchema.validate(content).isEmpty() && when (content) {
            is PasskeyItem -> !entry.isUpdate
            is LoginItem -> true
            else -> false
        }
        if (!ok) {
            (content as? PasskeyItem)?.let { Wipe.wipe(it.privateKey) }
            return null
        }
        return content
    }

    /**
     * 受け渡し領域の 1 件を「この端末の個人保管庫へ取り込めるパスキー」として開く。取り込めないものは null。
     * 拡張が候補に出す([pending])のも、本体が保管庫へ入れる([importAll])のも、ここを通ったものだけにする
     * (条件が食い違うと「本体は取り込まないのに拡張では使えるパスキー」ができ、同期されないまま端末と一緒に失われる)。
     * 条件: 個人保管庫あて・個人保管庫の鍵で開ける・中身がパスキー・[ItemSchema.validate] に通る。
     */
    private fun openImportable(entry: PasskeyInboxEntry, personalVaultId: String, vk: VaultKey): PasskeyItem? {
        if (entry.isUpdate) return null
        return openImportableContent(entry, personalVaultId, vk) as? PasskeyItem
    }

    /**
     * 受け渡し領域にあって、まだ保管庫のアイテムになっていないパスキー(アイテム ID 順)。[importAll] が取り込めるものだけを返す。
     * すでに保管庫にあるアイテム ID のもの(取り込みは済み、サーバーへ届くまでファイルを置いてある)は含めない(候補に 2 回出さない)。
     * 取り込めないものは黙って飛ばす(消さない)。個人保管庫がまだ無い・その鍵が開けないときは空。途中で例外が出たら、
     * それまでに開いた秘密鍵をゼロ化してから投げ直す。
     */
    fun pending(): List<PendingPasskey> {
        session.ensureUnlocked()
        val vaultId = try {
            items.personalVaultId()
        } catch (e: NoPersonalVaultException) {
            return emptyList()
        }
        val entries = inbox.scan { isImported(vaultId, it) }.entries
        if (entries.isEmpty()) return emptyList()
        val vk = session.vaultKeyFrom(db, vaultId) ?: return emptyList()
        val out = ArrayList<PendingPasskey>()
        wipingOnFailure(out) {
            for (e in entries) {
                val item = openImportable(e, vaultId, vk) ?: continue
                out += PendingPasskey(e.vaultId, e.itemId, item)
            }
        }
        return out
    }

    /**
     * 受け渡し領域のパスキーを個人保管庫のアイテムにする。1 件ごとに「開いて検証 → 同じアイテム ID で作成(版と送信待ちを 1 つの
     * トランザクションで)」。ファイルはここでは消さず、そのアイテムにサーバーへ届いた版(`seq` あり。削除の版を含む)ができた後の回に消す。
     * それまでは、同じアイテム ID の版がすでにあるので作らない(重複しない・削除したパスキーが復活しない)。端末の DB から版が
     * 失われていたら(電源断)、残っているファイルからもう一度作る。
     * 開けない・規則に合わない・別の保管庫のものは消さずに残す。個人保管庫がまだ無ければ [NoPersonalVaultException](何も消さない)。
     */
    fun importAll(): PendingPasskeyImport {
        session.ensureUnlocked()
        val vaultId = try {
            items.personalVaultId()
        } catch (e: NoPersonalVaultException) {
            // 置いてあるものが無ければ、個人保管庫がまだ無くても失敗にしない(導入の直後の解錠)
            val scan = inbox.scan()
            if (scan.entries.isEmpty()) return PendingPasskeyImport(0, scan.unreadable)
            throw e
        }
        val scan = inbox.scan { isImported(vaultId, it) }
        for (id in scan.alreadyImported) if (db.itemHistory(vaultId, id).any { it.seq != null }) inbox.remove(id)
        if (scan.entries.isEmpty()) return PendingPasskeyImport(0, scan.unreadable)
        val vk = session.vaultKeyFrom(db, vaultId) ?: throw VaultPermissionException("保管庫の鍵が開けない: $vaultId")
        var imported = 0
        var remaining = scan.unreadable
        for (e in scan.entries) {
            when (val content = openImportableContent(e, vaultId, vk)) {
                is PasskeyItem -> try {
                    if (items.createWithId(vaultId, e.itemId, content)) imported++
                } finally {
                    Wipe.wipe(content.privateKey)
                }
                // ログインの更新(FR-047): 端末の DB に書けたらファイルを消す(送信待ちが引き継ぐ。ADR-018 改訂 判断 5)
                is LoginItem -> if (e.isUpdate) {
                    when (items.applyStagedPassword(vaultId, e.itemId, content)) {
                        ItemRepository.StagedUpdate.UPDATED, ItemRepository.StagedUpdate.CREATED -> {
                            imported++
                            inbox.remove(e.itemId)
                        }
                        ItemRepository.StagedUpdate.SAME -> inbox.remove(e.itemId)
                        ItemRepository.StagedUpdate.UNREADABLE -> remaining++
                    }
                } else if (items.createWithId(vaultId, e.itemId, content)) imported++
                else -> remaining++
            }
        }
        return PendingPasskeyImport(imported, remaining)
    }

    /** 個人保管庫に、そのアイテム ID の版(未送信・削除の版を含む)がすでにあるか。 */
    private fun isImported(personalVaultId: String, itemId: String): Boolean = db.itemHistory(personalVaultId, itemId).isNotEmpty()
}

/** [block] が例外で終わったら、それまでに [opened] に入った秘密鍵をゼロ化してから投げ直す(開いた鍵を例外の経路に残さない)。 */
internal inline fun wipingOnFailure(opened: List<PendingPasskey>, block: () -> Unit) {
    try {
        block()
    } catch (e: Throwable) {
        for (p in opened) Wipe.wipe(p.item.privateKey)
        throw e
    }
}
