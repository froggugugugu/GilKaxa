package gkx.app.vault

import gkx.domain.ItemOpenResult
import gkx.domain.ItemSchema
import gkx.domain.KeyHierarchy
import gkx.storage.LocalDb
import gkx.sync.PayloadRebaser
import gkx.sync.PendingChange

/**
 * 409 で最新を取り込んだあとの再投稿用に、未送信の変更を「復号 → 新しい版番号で再暗号化」する。
 * アイテムの AEAD の AD に版番号が入る(付録 A.3)ため、版が変わると暗号文を作り直す必要がある。
 *
 * 解除済みの鍵が必要。ロック中は [SessionLockedException](同期は解除中に動かす)。
 * 復号できない場合は [IllegalStateException](自分が封印した暗号文なので通常は起きない)。
 */
class ItemPayloadRebaser(
    private val db: LocalDb,
    private val session: UnlockedSession,
    private val keys: KeyHierarchy = KeyHierarchy(),
) : PayloadRebaser {
    override fun rebase(change: PendingChange, newVersion: Long): ByteArray {
        val vk = session.vaultKeyFrom(db, change.vaultId)
            ?: throw IllegalStateException("保管庫 ${change.vaultId} の鍵が開けない")
        // 未送信の暗号文は「土台 + 1」の版で封印されている。
        val opened = keys.openItem(vk, change.vaultId, change.itemId, change.baseVersion + 1, ItemSchema.CURRENT, change.payload)
        val content = (opened as? ItemOpenResult.Opened)?.content
            ?: throw IllegalStateException("未送信の暗号文を開けない: ${(opened as ItemOpenResult.Failed).reason}")
        return keys.sealItem(vk, change.vaultId, change.itemId, newVersion, content).blob
    }
}

/** 自分宛ての鍵の封筒を [LocalDb] から取って VK を開く(キャッシュは [UnlockedSession])。 */
internal fun UnlockedSession.vaultKeyFrom(db: LocalDb, vaultId: String) =
    vaultKey(vaultId, db.listKeyWraps(vaultId, memberId))
