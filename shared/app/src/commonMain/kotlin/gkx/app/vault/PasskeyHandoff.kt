package gkx.app.vault

import gkx.app.passkey.PasskeyInbox
import gkx.app.passkey.PasskeyInboxEntry
import gkx.crypto.Wipe
import gkx.domain.ItemSchema
import gkx.domain.PasskeyItem
import gkx.domain.VaultKey
import gkx.platform.Clock
import gkx.storage.LocalDb

/** 受け渡し領域にあり、まだ保管庫のアイテムになっていないパスキー。[item] の秘密鍵は呼び出し側がゼロ化する。 */
class PendingPasskey(val vaultId: String, val itemId: String, val item: PasskeyItem) {
    override fun toString(): String = "PendingPasskey($vaultId/$itemId)"
}

/**
 * 取り込みの結果。[imported] は保管庫のアイテムにした数、[remaining] は受け渡し領域に残した数
 * (形が違う・大きすぎる・鍵が合わない・この端末の個人保管庫のものでない・規則に合わない・件数の上限を超えた。消さない)。
 */
data class PendingPasskeyImport(val imported: Int, val remaining: Int)

/**
 * 直近の取り込みのあとに、受け渡し領域に残っているものの状態(画面が「取り込めていないパスキーがある」と知らせるため)。
 * [remaining] は残っているファイルの数(取り込めないもの。その端末にしか無く、同期されない)。[failed] は取り込み自体が
 * できなかった(個人保管庫がまだ無い・その鍵が開けない・置き場が読めない)。件数とフラグだけで、中身は持たない。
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
 * - 本体: [importAll] で保管庫のアイテムにする(同じアイテム ID のまま。送信待ちに積む)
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
     * 受け渡し領域の 1 件を「この端末の個人保管庫へ取り込めるパスキー」として開く。取り込めないものは null。
     * 拡張が候補に出す([pending])のも、本体が保管庫へ入れる([importAll])のも、ここを通ったものだけにする
     * (条件が食い違うと「本体は取り込まないのに拡張では使えるパスキー」ができ、同期されないまま端末と一緒に失われる)。
     * 条件: 個人保管庫あて・個人保管庫の鍵で開ける・中身がパスキー・[ItemSchema.validate] に通る。
     */
    private fun openImportable(entry: PasskeyInboxEntry, personalVaultId: String, vk: VaultKey): PasskeyItem? {
        if (entry.vaultId != personalVaultId) return null
        val item = inbox.open(vk, entry) ?: return null
        if (ItemSchema.validate(item).isNotEmpty()) {
            Wipe.wipe(item.privateKey)
            return null
        }
        return item
    }

    /**
     * 受け渡し領域にあって、まだ保管庫のアイテムになっていないパスキー(アイテム ID 順)。[importAll] が取り込めるものだけを返す。
     * すでに保管庫にあるアイテム ID のもの(取り込みは済んだがファイルが残った)は含めない。取り込めないものは黙って飛ばす(消さない)。
     * 個人保管庫がまだ無い・その鍵が開けないときは空。途中で例外が出たら、それまでに開いた秘密鍵をゼロ化してから投げ直す。
     */
    fun pending(): List<PendingPasskey> {
        session.ensureUnlocked()
        val entries = inbox.scan().entries
        if (entries.isEmpty()) return emptyList()
        val vaultId = try {
            items.personalVaultId()
        } catch (e: NoPersonalVaultException) {
            return emptyList()
        }
        val vk = session.vaultKeyFrom(db, vaultId) ?: return emptyList()
        val out = ArrayList<PendingPasskey>()
        wipingOnFailure(out) {
            for (e in entries) {
                if (db.itemHistory(e.vaultId, e.itemId).isNotEmpty()) continue
                val item = openImportable(e, vaultId, vk) ?: continue
                out += PendingPasskey(e.vaultId, e.itemId, item)
            }
        }
        return out
    }

    /**
     * 受け渡し領域のパスキーを個人保管庫のアイテムにする。1 件ごとに「開いて検証 → 同じアイテム ID で作成(版と送信待ちを 1 つの
     * トランザクションで)→ ファイルを消す」。作成の後・削除の前に落ちても、次の回はアイテムがあるのでファイルを消すだけ(重複しない)。
     * 開けない・規則に合わない・別の保管庫のものは消さずに残す。個人保管庫がまだ無ければ [NoPersonalVaultException](何も消さない)。
     */
    fun importAll(): PendingPasskeyImport {
        session.ensureUnlocked()
        val scan = inbox.scan()
        if (scan.entries.isEmpty()) return PendingPasskeyImport(0, scan.unreadable)
        val vaultId = items.personalVaultId()
        val vk = session.vaultKeyFrom(db, vaultId) ?: throw VaultPermissionException("保管庫の鍵が開けない: $vaultId")
        var imported = 0
        var remaining = scan.unreadable
        for (e in scan.entries) {
            val item = openImportable(e, vaultId, vk)
            if (item == null) {
                remaining++
                continue
            }
            try {
                if (items.createWithId(vaultId, e.itemId, item)) imported++
                inbox.remove(e.itemId)
            } finally {
                Wipe.wipe(item.privateKey)
            }
        }
        return PendingPasskeyImport(imported, remaining)
    }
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
