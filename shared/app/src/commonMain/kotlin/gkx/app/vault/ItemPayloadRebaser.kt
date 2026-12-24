package gkx.app.vault

import gkx.domain.ItemOpenResult
import gkx.domain.ItemSchema
import gkx.domain.KeyHierarchy
import gkx.storage.LocalDb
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

/** 保管庫の今の世代の鍵を開く(キャッシュと受け入れの規則は [UnlockedSession.vaultKeyFor])。 */
internal fun UnlockedSession.vaultKeyFrom(db: LocalDb, vaultId: String) = vaultKeyFor(db, vaultId)
