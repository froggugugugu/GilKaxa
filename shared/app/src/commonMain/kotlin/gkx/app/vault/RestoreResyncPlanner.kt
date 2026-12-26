package gkx.app.vault

import gkx.domain.ItemOpenResult
import gkx.domain.ItemSchema
import gkx.domain.KeyHierarchy
import gkx.platform.Clock
import gkx.storage.ItemVersionRecord
import gkx.storage.LocalDb
import gkx.storage.OrphanState
import gkx.storage.OutboxKind
import gkx.storage.RestoreOrphanRecord
import gkx.sync.PayloadRebaser
import gkx.sync.PendingChange
import gkx.sync.PendingKind
import gkx.sync.RebaseResult
import gkx.sync.ReplanResult
import gkx.sync.ResyncPlanner

/**
 * 送り直しの計画(ARCH 付録 B.3a「巻き戻しと送り直し」の 3)。同期エンジンが pull の完了後・push の前に呼ぶ。
 * 未処理([OrphanState.Pending])の退避が残るアイテムごとに、次のどれか 1 つを 1 トランザクションで行う。
 *
 * 用語: 土台 = 退避より前の最後の確定版(退避の最小の版番号 − 1。0 なら「アイテムなし」)、
 * サーバーの最新版 = pull が済んだ後のローカルの確定版の最大の版番号(無ければ 0)。
 *
 * 1. **未送信の変更がある** → その変更(同じアイテムの後続も順に)をサーバーの最新版を土台に作り直す(暗号文は版番号に
 *    束縛されるので再暗号化する)。退避は「送り直しで置き換えた」([OrphanState.Resent])にする。409 は push の LWW に任せる。
 *    (土台を付け替えないと、復元後のサーバーに無い版を土台にした送信が 404 / 409 になる。新しいアイテムは 404 で恒久拒否になる)
 *    自分の暗号文を開けず作り直せた変更が 1 つも無いときは、その変更を「送れなかった変更」に回し、退避は印にして残す。
 * 2. **未送信が無く、サーバーの最新版が土台のまま、最も新しい退避の作成者が自分** → その内容を `土台 + 1` の版として
 *    再暗号化して Outbox に入れる(削除の版なら DELETE。サーバーにアイテムが無ければ削除は送らない)。途中の版は送らない。
 *    退避は [OrphanState.Resent]。
 * 3. **サーバーの最新版が土台と違う**(復元後に誰かが先に書いた)→ 送らない。退避は「復元前の版」として残し印を付ける
 *    ([OrphanState.Marked])。利用者は [ItemRepository.preRestoreVersions] から選んで戻せる。
 * 4. **最も新しい退避の作成者が他人** → M1 は送らずに印(3 と同じ)。M1 は個人の保管庫だけなので通常は入らない。
 *    他人の版の送り直しは M2 で決める(付録 B.3a)。
 *
 * 退避した版の暗号文は、版番号・保管庫・アイテムを AD に含むので、元の版番号で開く。開けない(改ざん・鍵が無い)ときは
 * 送らずに印を付ける(データは消さない)。ロック中は [ReplanResult.Locked] を返し、何も書かない(処理済みのアイテムは残る)。
 */
class RestoreResyncPlanner(
    private val db: LocalDb,
    private val session: UnlockedSession,
    private val clock: Clock,
    private val keys: KeyHierarchy = KeyHierarchy(),
    private val rebaser: PayloadRebaser = ItemPayloadRebaser(db, session, keys),
) : ResyncPlanner {

    private sealed interface Plan {
        /** 未送信の変更を作り直す(分岐 1)。 */
        class Rebase(
            val changes: List<Pair<Long, Long>>,
            val payloads: Map<Long, ByteArray>,
            val failed: Map<Long, String>,
            /** 作り直した変更を封じた鍵の世代(作り直さなかった変更は元の世代のまま)。 */
            val generations: Map<Long, Long> = emptyMap(),
        ) : Plan

        /** 自分の最新の退避を送り直す(分岐 2)。[blob] は版 [version] 用の暗号文。[kind] が null なら送るものが無い。 */
        class Resend(val version: Long, val kind: OutboxKind?, val blob: ByteArray, val keyGeneration: Long = 1) : Plan

        /** 送らずに印(分岐 3 / 4、または開けない)。 */
        data object Mark : Plan
        data object Locked : Plan
    }

    override fun replan(): ReplanResult {
        if (session.isLocked) return ReplanResult.Locked
        val byItem = db.restoreOrphans().filter { it.state == OrphanState.Pending }.groupBy { it.vaultId to it.itemId }
        var resent = 0
        var marked = 0
        var rebased = 0
        for ((key, orphans) in byItem) {
            val (vaultId, itemId) = key
            val plan = try {
                planFor(vaultId, itemId, orphans)
            } catch (e: SessionLockedException) {
                Plan.Locked
            }
            when (plan) {
                Plan.Locked -> return ReplanResult.Locked
                Plan.Mark -> {
                    db.transaction { for (o in orphans) db.setRestoreOrphanState(o.id, OrphanState.Marked) }
                    marked++
                }
                is Plan.Resend -> {
                    db.transaction {
                        if (plan.kind != null) {
                            val now = nowSeconds()
                            db.putItemVersion(
                                ItemVersionRecord(
                                    vaultId, itemId, plan.version, null, plan.blob, plan.kind == OutboxKind.ItemDelete, session.memberId, now, plan.keyGeneration,
                                ),
                            )
                            db.outbox.enqueue(plan.kind, vaultId, itemId, plan.version - 1, plan.blob, now, plan.keyGeneration)
                        }
                        for (o in orphans) db.setRestoreOrphanState(o.id, OrphanState.Resent)
                    }
                    resent++
                }
                is Plan.Rebase -> {
                    db.transaction {
                        for ((id, reason) in plan.failed) db.outbox.markFailed(id, reason)
                        val entries = db.outbox.all().associateBy { it.id }
                        for ((id, newBase) in plan.changes) {
                            val e = entries[id] ?: continue
                            val payload = plan.payloads[id] ?: ByteArray(0)
                            val gen = plan.generations[id] ?: e.keyGeneration
                            db.outbox.rebase(id, newBase, payload, gen)
                            db.putItemVersion(
                                ItemVersionRecord(
                                    vaultId, itemId, newBase + 1, null, payload, e.kind == OutboxKind.ItemDelete, session.memberId, nowSeconds(), gen, e.resealed,
                                ),
                            )
                        }
                        // 作り直せた変更が 1 つも無ければ(自分の暗号文を開けない)、退避は印にして残す
                        val state = if (plan.changes.isEmpty()) OrphanState.Marked else OrphanState.Resent
                        for (o in orphans) db.setRestoreOrphanState(o.id, state)
                    }
                    if (plan.changes.isEmpty()) marked++ else rebased++
                }
            }
        }
        return ReplanResult.Done(resent = resent, marked = marked, rebased = rebased)
    }

    /** 書き込みの前に、復号・再暗号化まで済ませて計画を立てる(途中でロックに当たっても半端に書かない)。 */
    private fun planFor(vaultId: String, itemId: String, orphans: List<RestoreOrphanRecord>): Plan {
        val confirmed = db.itemHistory(vaultId, itemId).filter { it.seq != null }
        val serverHead = confirmed.maxOfOrNull { it.version } ?: 0L
        val headDeleted = confirmed.maxByOrNull { it.version }?.deleted ?: false
        val base = orphans.minOf { it.version } - 1
        val latest = orphans.maxBy { it.version }

        // 1. 未送信の変更がある: サーバーの最新版の上に作り直す
        val pending = db.outbox.all().filter { it.vaultId == vaultId && it.itemId == itemId && it.lastError == null }
        if (pending.isNotEmpty()) {
            val changes = ArrayList<Pair<Long, Long>>()
            val payloads = HashMap<Long, ByteArray>()
            val failed = HashMap<Long, String>()
            val generations = HashMap<Long, Long>()
            var newBase = serverHead
            for (e in pending) {
                val kind = if (e.kind == OutboxKind.ItemPut) PendingKind.PUT else PendingKind.DELETE
                if (kind == PendingKind.PUT) {
                    val change = PendingChange(e.id, kind, e.vaultId, e.itemId, e.baseVersion, e.payload, e.attempts, e.keyGeneration, e.resealed)
                    when (val r = if (e.baseVersion == newBase) RebaseResult.Rebased(e.payload) else rebaser.rebase(change, newBase + 1)) {
                        is RebaseResult.Rebased -> {
                            payloads[e.id] = r.payload
                            if (e.baseVersion != newBase) generations[e.id] = r.keyGeneration
                        }
                        RebaseResult.Locked -> return Plan.Locked
                        is RebaseResult.Failed -> {
                            failed[e.id] = "rebase_failed:${r.reason}"
                            continue
                        }
                    }
                }
                changes += e.id to newBase
                newBase++
            }
            return Plan.Rebase(changes, payloads, failed, generations)
        }

        // 3. サーバーの最新版が土台と違う(復元後に誰かが先に書いた)/ 4. 作成者が他人: 送らずに印
        if (serverHead != base) return Plan.Mark
        if (latest.authorMember != session.memberId) return Plan.Mark

        // 2. 自分の最新の退避を「土台 + 1」で送り直す
        val version = base + 1
        if (latest.deleted) {
            // サーバーにアイテムが無い(または削除済み)なら削除は送らない(削除のまま)
            return if (serverHead == 0L || headDeleted) Plan.Resend(version, null, ByteArray(0)) else Plan.Resend(version, OutboxKind.ItemDelete, ByteArray(0))
        }
        // 退避した版は当時の世代の鍵で開き、送り直しは保管庫の今の世代の鍵で封じる(ADR-020 判断 4)
        val generation = db.getVault(vaultId)?.keyGeneration ?: return Plan.Mark
        val oldKey = session.vaultKeyFor(db, vaultId, latest.keyGeneration) ?: return Plan.Mark
        val vk = session.vaultKeyFor(db, vaultId, generation) ?: return Plan.Mark
        val content = when (val o = keys.openItem(oldKey, vaultId, itemId, latest.version, ItemSchema.CURRENT, latest.blob)) {
            is ItemOpenResult.Opened -> o.content
            is ItemOpenResult.Failed -> return Plan.Mark
        }
        return Plan.Resend(version, OutboxKind.ItemPut, keys.sealItem(vk, vaultId, itemId, version, content).blob, generation)
    }

    private fun nowSeconds(): Long = clock.nowEpochMillis() / 1000
}
