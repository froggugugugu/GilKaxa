package gkx.app.vault

import gkx.domain.ItemOpenResult
import gkx.domain.ItemSchema
import gkx.domain.ItemVersion
import gkx.domain.KeyHierarchy
import gkx.domain.withConflictOf
import gkx.crypto.Wipe
import gkx.storage.LocalDb
import gkx.sync.ConflictCopier
import gkx.sync.ConflictCopy
import gkx.sync.PayloadRebaser
import gkx.sync.PendingChange
import gkx.sync.RebaseResult

/**
 * 409 で最新を取り込んだあとの再投稿用に、未送信の変更を「復号 → 新しい版番号で再暗号化」する。
 * アイテムの AEAD の AD に版番号が入る(付録 A.3)ため、版が変わると暗号文を作り直す必要がある。
 *
 * 例外は投げない(同期を止めない。ARCH §6.3「ロック中でも同期は維持できる」):
 * - ロック中は [RebaseResult.Locked](変更はキューに残り、解除後の同期で作り直す)。
 * - 保管庫の鍵が開けない・自分の暗号文を開けないときは [RebaseResult.Failed](「送れなかった変更」に回る)。
 */
class ItemPayloadRebaser(
    private val db: LocalDb,
    private val session: UnlockedSession,
    private val keys: KeyHierarchy = KeyHierarchy(),
) : PayloadRebaser {
    override fun rebase(change: PendingChange, newVersion: Long): RebaseResult {
        if (session.isLocked) return RebaseResult.Locked
        val generation = db.getVault(change.vaultId)?.keyGeneration ?: return RebaseResult.Failed("no_vault_key")
        val (oldKey, newKey) = try {
            // 未送信の暗号文は、積んだときの世代の鍵で封じてある。作り直しは保管庫の今の世代の鍵で行う(ADR-020 判断 4)
            session.vaultKeyFor(db, change.vaultId, change.keyGeneration) to session.vaultKeyFor(db, change.vaultId, generation)
        } catch (e: SessionLockedException) {
            return RebaseResult.Locked
        }
        if (oldKey == null || newKey == null) return RebaseResult.Failed("no_vault_key")
        // 未送信の暗号文は「土台 + 1」の版で封印されている。
        return when (val opened = keys.openItem(oldKey, change.vaultId, change.itemId, change.baseVersion + 1, ItemSchema.CURRENT, change.payload)) {
            is ItemOpenResult.Opened ->
                RebaseResult.Rebased(keys.sealItem(newKey, change.vaultId, change.itemId, newVersion, opened.content).blob, generation)
            is ItemOpenResult.Failed -> RebaseResult.Failed("cannot_open_pending")
        }
    }
}

/**
 * 衝突の両方保持(FR-024。ADR-008 改訂)の実体: 409 に当たった未送信の編集を、衝突の写し(新しいアイテム ID。暗号文の中に
 * 元のアイテムの ID `conflict_of` を持つ)の版 1, 2, … として、保管庫の今の世代の鍵で封じ直す。
 * 自分の最後の編集の内容がサーバーの最新版と同じなら、写しを作らない(2 台が同じ選択をしたときに写しが増えない)。
 * 例外は投げない(ロック中は [ConflictCopy.Locked]、鍵が無い・開けないは [ConflictCopy.Failed])。
 */
class ItemConflictCopier(
    private val db: LocalDb,
    private val session: UnlockedSession,
    private val keys: KeyHierarchy = KeyHierarchy(),
    private val newId: () -> String = ::randomUuid,
) : ConflictCopier {
    override fun copy(chain: List<PendingChange>, latest: ItemVersion): ConflictCopy {
        if (session.isLocked) return ConflictCopy.Locked
        val first = chain.firstOrNull() ?: return ConflictCopy.Failed("empty")
        try {
            val generation = db.getVault(first.vaultId)?.keyGeneration ?: return ConflictCopy.Failed("no_vault_key")
            val newKey = session.vaultKeyFor(db, first.vaultId, generation) ?: return ConflictCopy.Failed("no_vault_key")
            val contents = chain.map { ch ->
                val old = session.vaultKeyFor(db, ch.vaultId, ch.keyGeneration) ?: return ConflictCopy.Failed("no_vault_key")
                when (val o = keys.openItem(old, ch.vaultId, ch.itemId, ch.baseVersion + 1, ItemSchema.CURRENT, ch.payload)) {
                    is ItemOpenResult.Opened -> o.content
                    is ItemOpenResult.Failed -> return ConflictCopy.Failed("cannot_open_pending")
                }
            }
            // 相手の版を開けなければ比べない(写しを作る側に倒す。自分の編集を失わない)
            val theirs = session.vaultKeyFor(db, first.vaultId, latest.keyGeneration)?.let {
                (keys.openItem(it, first.vaultId, first.itemId, latest.version, ItemSchema.CURRENT, latest.blob) as? ItemOpenResult.Opened)?.content
            }
            if (theirs != null && same(contents.last(), theirs)) return ConflictCopy.SameAsLatest
            val copyId = newId()
            // 元が写しだったとき(写しを 2 台が別々に編集した)も、印は大元のアイテムを指したままにする
            val payloads = contents.mapIndexed { i, content ->
                keys.sealItem(newKey, first.vaultId, copyId, i + 1L, content.withConflictOf(content.conflictOf ?: first.itemId)).blob
            }
            return ConflictCopy.Copied(copyId, payloads, generation)
        } catch (e: SessionLockedException) {
            return ConflictCopy.Locked
        }
    }

    private fun same(a: gkx.domain.ItemContent, b: gkx.domain.ItemContent): Boolean {
        val x = ItemSchema.encode(a)
        val y = ItemSchema.encode(b)
        try {
            return x.contentEquals(y)
        } finally {
            Wipe.wipe(x)
            Wipe.wipe(y)
        }
    }
}

/** 保管庫の今の世代の鍵を開く(キャッシュと受け入れの規則は [UnlockedSession.vaultKeyFor])。 */
internal fun UnlockedSession.vaultKeyFrom(db: LocalDb, vaultId: String) = vaultKeyFor(db, vaultId)
