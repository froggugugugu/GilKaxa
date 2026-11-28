package gkx.sync

import gkx.domain.ApplyOutcome
import gkx.domain.ConflictPolicy
import gkx.domain.ConflictResolution
import gkx.domain.ItemHistory
import gkx.domain.LastWriterWins
import gkx.platform.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class UpdateKind {
    /** 「アプリの更新が必要」(自分が古すぎる)。 */
    APP,

    /** 「サーバーの更新が必要」(自分が新しすぎる)。 */
    SERVER,
}

/** 同期の状態(UI が表示に使う)。[SyncEngine.syncOnce] が終わると(例外・キャンセルでも)[Syncing] 以外になる。 */
sealed interface SyncStatus {
    data object NeverSynced : SyncStatus
    data object Syncing : SyncStatus

    /** 同期が済み、送れていない変更は無い。 */
    data class Idle(val lastSyncedAtMillis: Long) : SyncStatus

    /**
     * 同期は済んだが、送れていない変更が残っている。
     * [rejected] は恒久的に拒否されてキューに残っている変更の数(利用者が再送か破棄を選ぶ。`ItemRepository.rejectedChanges`)。
     * [deferred] は今回は送れず次回に回した変更の数(ロック中で作り直せない・競合の再試行が上限に達した)。
     */
    data class Incomplete(val lastSyncedAtMillis: Long, val rejected: Int, val deferred: Int) : SyncStatus

    /** 自分がまだ承認されていない(403 `member_not_approved`)。変更はキューに残り、承認後の同期で送られる。 */
    data object AwaitingApproval : SyncStatus

    /** 自分が無効化されている(403 `member_disabled`)。変更はキューに残る(再有効化されれば送られる)。 */
    data object MemberDisabled : SyncStatus

    /** 通信できない・サーバーが一時的に応答しない。キューは残り、復帰後に送信される。 */
    data class Offline(val reason: String) : SyncStatus

    /** 規約バージョンが範囲外。同期はしていない(FR-013)。 */
    data class UpdateRequired(val kind: UpdateKind, val serverProto: Int, val minProto: Int) : SyncStatus

    /** 証明書の指紋が固定値と一致しない(FR-002)。 */
    data object TlsPinMismatch : SyncStatus
    data class AuthFailed(val code: String) : SyncStatus

    /** サーバーの seq が自分のカーソルより小さい(巻き戻し・復元の疑い)。 */
    data class RollbackSuspected(val reason: String) : SyncStatus

    /** 応答の形が契約と違う・内部の例外など、再試行しても直らない可能性が高い失敗。 */
    data class Failed(val message: String) : SyncStatus
}

class SyncReport(
    val status: SyncStatus,
    /** 適用した変更(版)の数。 */
    val pulled: Int = 0,
    val pushed: Int = 0,
    /** 409 を LWW で解決して再投稿した回数。 */
    val conflictsResolved: Int = 0,
    /** 今回、恒久的に拒否され(403 など)キューに残した変更の数。 */
    val rejected: Int = 0,
    /** 逆行検出などの警告(適用しなかった版)。 */
    val warnings: List<String> = emptyList(),
    /** 今回は送れず次回に回した変更の数(ロック中・競合の再試行の上限・承認待ち)。 */
    val deferred: Int = 0,
    /** 恒久的に拒否されてキューに残っている変更の総数(過去の同期の分も含む)。 */
    val rejectedTotal: Int = 0,
)

/**
 * 同期エンジン(pull → 適用 → push、409 → 最新取り込み + 再投稿)。暗号文のまま扱い、復号しない。
 * 1 回の [syncOnce] は直列(同時実行は待たせる)。
 *
 * 送信の失敗の扱い:
 * - 一時的(通信・承認待ち・無効化・ロック中・競合の再試行の上限): キューに残し、次の同期で送る。
 * - 恒久的(`viewer_cannot_write` / `not_member` / 404 / 4xx): 「送れなかった変更」に退避する(再送・破棄は L4 の API)。
 */
class SyncEngine(
    private val api: ApiClient,
    private val store: SyncStore,
    private val clock: Clock,
    private val rebaser: PayloadRebaser,
    private val policy: ConflictPolicy = LastWriterWins,
    private val maxConflictRetries: Int = 5,
    private val pageLimit: Int = 200,
    private val clientProto: Int = CLIENT_PROTO,
) {
    private val mutex = Mutex()
    private val _status = MutableStateFlow<SyncStatus>(SyncStatus.NeverSynced)
    val status: StateFlow<SyncStatus> get() = _status

    /**
     * 1 回同期する。例外は投げない(キャンセルを除く): 内部の例外は [SyncStatus.Failed] に写す。
     * どの経路で抜けても状態は [SyncStatus.Syncing] のまま残らない(キャンセルなら同期前の状態へ戻す)。
     */
    suspend fun syncOnce(): SyncReport = mutex.withLock {
        val before = _status.value
        _status.value = SyncStatus.Syncing
        val c = Counters()
        var final: SyncStatus = before
        try {
            final = run(c)
            c.report(final, rejectedTotal())
        } catch (e: CancellationException) {
            final = before
            throw e
        } catch (e: Exception) {
            // メッセージは写さない(下の層の例外の文面に ID などが入りうる)。種類だけ残す。
            final = SyncStatus.Failed("internal_error:${e::class.simpleName ?: "unknown"}")
            c.report(final, runCatching { rejectedTotal() }.getOrDefault(0))
        } finally {
            _status.value = final
        }
    }

    private fun rejectedTotal(): Int = store.rejectedCount()

    private class Counters {
        var pulled = 0
        var pushed = 0
        var conflicts = 0
        var rejected = 0
        var deferred = 0
        val warnings = ArrayList<String>()
        fun report(status: SyncStatus, rejectedTotal: Int) =
            SyncReport(status, pulled, pushed, conflicts, rejected, warnings.toList(), deferred, rejectedTotal)
    }

    private suspend fun run(c: Counters): SyncStatus {
        // 1) 規約バージョンの確認。範囲外なら同期しない。
        when (val n = ProtocolNegotiator.negotiate(api, clientProto)) {
            is ApiResult.Failure -> return statusFor(n.error)
            is ApiResult.Ok -> when (val d = n.value) {
                ProtocolNegotiator.Decision.Compatible -> Unit
                is ProtocolNegotiator.Decision.AppUpdateRequired -> return SyncStatus.UpdateRequired(UpdateKind.APP, d.serverProto, d.minProto)
                is ProtocolNegotiator.Decision.ServerUpdateRequired -> return SyncStatus.UpdateRequired(UpdateKind.SERVER, d.serverProto, d.minProto)
            }
        }
        // 2) pull
        pull(c)?.let { return it }
        // 3) push
        push(c)?.let { return it }
        val now = clock.nowEpochMillis()
        val rejected = rejectedTotal()
        return if (rejected > 0 || c.deferred > 0) SyncStatus.Incomplete(now, rejected, c.deferred) else SyncStatus.Idle(now)
    }

    /** 失敗なら中断理由の状態、成功なら null。 */
    private suspend fun pull(c: Counters): SyncStatus? {
        var cursor = store.cursor()
        while (true) {
            val page = when (val r = api.sync(cursor, pageLimit)) {
                is ApiResult.Failure -> return statusFor(r.error)
                is ApiResult.Ok -> r.value
            }
            if (page.headSeq < cursor) {
                return SyncStatus.RollbackSuspected("サーバーの seq(${page.headSeq})が自分のカーソル($cursor)より小さい")
            }
            if (page.cursor < cursor || (page.hasMore && page.cursor == cursor)) {
                return SyncStatus.Failed("カーソルが進まない(cursor=${page.cursor}, since=$cursor)")
            }
            val since = cursor
            malformedPage(page, since)?.let { return SyncStatus.Failed("応答が契約と違う: $it") }
            store.transaction {
                for (ch in page.changes) apply(ch, since, c)
                if (page.members.isNotEmpty()) store.putMembers(page.members)
                store.setCursor(page.cursor, clock.nowEpochMillis())
            }
            cursor = page.cursor
            if (!page.hasMore) return null
        }
    }

    /**
     * ページの seq の整合(付録 B.3)。違反の説明を返す(問題なければ null)。1 つでも違反があればページ全体を適用しない。
     * - `cursor` は `head_seq` を超えない。
     * - 各変更の seq は `(since, cursor]` に入る(範囲外の seq でカーソルを飛ばさせない・古い seq を混ぜさせない)。
     * - アイテムの変更は、変更の seq と版の seq が同じ。
     */
    private fun malformedPage(page: SyncPage, since: Long): String? {
        if (page.cursor > page.headSeq) return "cursor(${page.cursor})が head_seq(${page.headSeq})を超えている"
        for (ch in page.changes) {
            if (ch.seq <= since || ch.seq > page.cursor) return "変更の seq(${ch.seq})が範囲 ($since, ${page.cursor}] の外"
            if (ch is SyncChange.Item && ch.item.version.seq != ch.seq) return "変更の seq(${ch.seq})と版の seq(${ch.item.version.seq})が違う"
        }
        return null
    }

    private fun history(vaultId: String, itemId: String): ItemHistory {
        val h = ItemHistory()
        for (v in store.itemHistory(vaultId, itemId)) h.offer(v, 0L)
        return h
    }

    private fun apply(ch: SyncChange, since: Long, c: Counters) {
        when (ch) {
            is SyncChange.Vault -> store.putVault(ch.info)
            is SyncChange.Membership -> store.putMembership(ch.info)
            is SyncChange.KeyWrap -> store.putKeyWrap(ch.info)
            is SyncChange.Item -> when (val o = history(ch.item.vaultId, ch.item.itemId).offer(ch.item.version, since)) {
                ApplyOutcome.Applied -> putConfirmed(ch.item.vaultId, ch.item.itemId, ch.item.version, c)?.let { c.pulled++ }
                ApplyOutcome.Duplicate -> Unit
                is ApplyOutcome.RollbackWarning -> c.warnings += "${ch.item.itemId}: ${o.reason}"
            }
        }
    }

    /** 確定版を保存する。保存できたら Unit、seq の衝突などで保存しなかったら null(警告を足す)。 */
    private fun putConfirmed(vaultId: String, itemId: String, v: gkx.domain.ItemVersion, c: Counters): Unit? =
        when (val r = store.putItemVersion(vaultId, itemId, v)) {
            PutVersionResult.Stored -> Unit
            is PutVersionResult.SeqCollision -> {
                c.warnings += "$itemId: seq ${v.seq} は別の版(${r.existing})がすでに使っている(巻き戻し・すり替えの疑い)"
                null
            }
        }

    private fun key(ch: PendingChange) = "${ch.vaultId}/${ch.itemId}"

    private suspend fun push(c: Counters): SyncStatus? {
        val pending = store.pendingChanges().toMutableList()
        // 今回は送らないアイテム(先行の変更を次回に回したので、後続も順序を保って残す)
        val deferredItems = HashSet<String>()
        // 作り直しに失敗して退避した後続の変更
        val dropped = HashSet<Long>()
        var idx = 0
        while (idx < pending.size) {
            var change = pending[idx]
            idx++
            if (change.id in dropped) continue
            if (key(change) in deferredItems) {
                c.deferred++
                continue
            }
            var tries = 0
            while (true) {
                val r = when (change.kind) {
                    PendingKind.PUT -> api.putItem(change.vaultId, change.itemId, change.baseVersion, change.payload)
                    PendingKind.DELETE -> api.deleteItem(change.vaultId, change.itemId, change.baseVersion)
                }
                when (r) {
                    is ApiResult.Ok -> {
                        store.transaction {
                            store.confirmLocalVersion(change.vaultId, change.itemId, r.value.version, r.value.seq, r.value.createdAt)
                            store.ack(change.id)
                        }
                        c.pushed++
                        break
                    }
                    is ApiResult.Failure -> when (val e = r.error) {
                        is ApiError.Conflict -> {
                            val current = change
                            val exceeded = ++tries > maxConflictRetries
                            val next = store.transaction { resolveConflict(current, e.latest, exceeded, pending, idx, deferredItems, dropped, c) }
                            if (next == null) break
                            change = next
                        }
                        is ApiError.Forbidden -> when (e.code) {
                            // 一時的: キューに残して打ち切る。承認(再有効化)後の同期で送られる。
                            CODE_NOT_APPROVED -> { c.deferred += pending.size - (idx - 1); return SyncStatus.AwaitingApproval }
                            CODE_DISABLED -> { c.deferred += pending.size - (idx - 1); return SyncStatus.MemberDisabled }
                            else -> {
                                store.markFailed(change.id, e.code)
                                c.rejected++
                                break
                            }
                        }
                        is ApiError.BadRequest -> {
                            store.markFailed(change.id, e.code)
                            c.rejected++
                            break
                        }
                        ApiError.NotFound -> {
                            if (change.kind == PendingKind.DELETE) store.ack(change.id) // すでに無い
                            else {
                                store.markFailed(change.id, "not_found")
                                c.rejected++
                            }
                            break
                        }
                        else -> return statusFor(e) // 通信失敗・認証失敗・426 など: 以降は送らない(キューは残る)
                    }
                }
            }
        }
        return null
    }

    /**
     * 409 の処理(1 トランザクション)。再投稿するなら作り直した変更、この変更の処理を終えるなら null。
     * 1. 最新版を履歴として取り込む(上書きされる側の版は履歴に残る。FR-008)。
     * 2. 自分の変更がすでに確定していれば(応答を失った PUT / DELETE の再送)、確定済みとして外す。
     * 3. 再試行が上限なら、キューに残して次回に回す(恒久退避にはしない)。
     * 4. 未送信の変更(同じアイテムの後続も)を新しい版番号で作り直す。ロック中で作り直せなければ次回に回す。
     */
    private fun resolveConflict(
        change: PendingChange,
        latest: gkx.domain.ItemVersion,
        retriesExceeded: Boolean,
        pending: MutableList<PendingChange>,
        nextIdx: Int,
        deferredItems: MutableSet<String>,
        dropped: MutableSet<Long>,
        c: Counters,
    ): PendingChange? {
        val h = history(change.vaultId, change.itemId)
        val outcome = h.absorbLatest(latest, store.cursor())
        if (outcome is ApplyOutcome.RollbackWarning) {
            c.warnings += "${change.itemId}: ${outcome.reason}"
            store.markFailed(change.id, "conflict_latest_rejected")
            c.rejected++
            return null
        }
        if (outcome == ApplyOutcome.Applied && putConfirmed(change.vaultId, change.itemId, latest, c) == null) {
            store.markFailed(change.id, "conflict_latest_rejected")
            c.rejected++
            return null
        }
        // 応答を失った送信の再送: 自分の送った内容が版「土台 + 1」として確定済みなら、もう 1 版作らない。
        // 暗号文は送信ごとに乱数の nonce を含むので、一致するのは自分の送信だけ。
        val mine = h.all.firstOrNull { it.version == change.baseVersion + 1 }
        val alreadyConfirmed = when (change.kind) {
            PendingKind.PUT -> mine != null && !mine.deleted && mine.blob.contentEquals(change.payload)
            PendingKind.DELETE -> latest.deleted
        }
        if (alreadyConfirmed) {
            store.ack(change.id)
            if (change.kind == PendingKind.PUT) c.pushed++
            return null
        }
        if (retriesExceeded) {
            deferredItems += key(change)
            c.deferred++
            return null
        }
        val newBase = when (val res = policy.onConflict(latest)) {
            is ConflictResolution.RebaseOnLatest -> res.newBaseVersion
        }
        // 先に全部作り直してから書く(途中でロックに当たっても、キューを半端に書き換えない)。
        class Planned(val index: Int, val change: PendingChange, val newBase: Long, val payload: ByteArray)
        val plan = ArrayList<Planned>()
        var base = newBase
        val chain = listOf(nextIdx - 1) + (nextIdx until pending.size).filter {
            val n = pending[it]
            n.id !in dropped && n.vaultId == change.vaultId && n.itemId == change.itemId
        }
        for (i in chain) {
            val n = pending[i]
            val payload = if (n.kind == PendingKind.PUT) {
                when (val rb = rebaser.rebase(n, base + 1)) {
                    is RebaseResult.Rebased -> rb.payload
                    RebaseResult.Locked -> {
                        deferredItems += key(change)
                        c.deferred++
                        return null
                    }
                    is RebaseResult.Failed -> {
                        store.markFailed(n.id, "rebase_failed:${rb.reason}")
                        c.rejected++
                        if (n.id == change.id) return null
                        dropped += n.id
                        continue
                    }
                }
            } else ByteArray(0)
            plan += Planned(i, n, base, payload)
            base++
        }
        var rebased: PendingChange? = null
        for (p in plan) {
            store.rebasePending(p.change.id, p.newBase, p.payload)
            val n = PendingChange(p.change.id, p.change.kind, p.change.vaultId, p.change.itemId, p.newBase, p.payload, p.change.attempts)
            pending[p.index] = n
            if (n.id == change.id) rebased = n
        }
        c.conflicts++
        return rebased
    }

    private fun statusFor(e: ApiError): SyncStatus = when (e) {
        is ApiError.ProtoUnsupported -> when (val d = ProtocolNegotiator.fromError(clientProto, e)) {
            is ProtocolNegotiator.Decision.AppUpdateRequired -> SyncStatus.UpdateRequired(UpdateKind.APP, d.serverProto, d.minProto)
            is ProtocolNegotiator.Decision.ServerUpdateRequired -> SyncStatus.UpdateRequired(UpdateKind.SERVER, d.serverProto, d.minProto)
            else -> SyncStatus.Failed("プロトコル版の不整合(${e.code})")
        }
        ApiError.TlsPinMismatch -> SyncStatus.TlsPinMismatch
        is ApiError.Network -> SyncStatus.Offline(e.message)
        is ApiError.Unauthorized -> SyncStatus.AuthFailed(e.code)
        is ApiError.RateLimited -> SyncStatus.Offline("rate_limited")
        is ApiError.Server -> SyncStatus.Offline("server_error_${e.status}")
        is ApiError.MalformedResponse -> SyncStatus.Failed(e.message)
        is ApiError.Forbidden -> when (e.code) {
            CODE_NOT_APPROVED -> SyncStatus.AwaitingApproval
            CODE_DISABLED -> SyncStatus.MemberDisabled
            else -> SyncStatus.Failed("forbidden:${e.code}")
        }
        is ApiError.BadRequest -> SyncStatus.Failed("bad_request:${e.code}")
        ApiError.NotFound -> SyncStatus.Failed("not_found")
        is ApiError.Conflict -> SyncStatus.Failed("unexpected_conflict")
    }

    private companion object {
        const val CODE_NOT_APPROVED = "member_not_approved"
        const val CODE_DISABLED = "member_disabled"
    }
}
