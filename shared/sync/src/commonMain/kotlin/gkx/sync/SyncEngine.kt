package gkx.sync

import gkx.domain.ApplyOutcome
import gkx.domain.ConflictPolicy
import gkx.domain.ConflictResolution
import gkx.domain.ItemHistory
import gkx.domain.LastWriterWins
import gkx.platform.Clock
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

/** 同期の状態(UI が表示に使う)。 */
sealed interface SyncStatus {
    data object NeverSynced : SyncStatus
    data object Syncing : SyncStatus
    data class Idle(val lastSyncedAtMillis: Long) : SyncStatus

    /** 通信できない・サーバーが一時的に応答しない。キューは残り、復帰後に送信される。 */
    data class Offline(val reason: String) : SyncStatus

    /** 規約バージョンが範囲外。同期はしていない(FR-013)。 */
    data class UpdateRequired(val kind: UpdateKind, val serverProto: Int, val minProto: Int) : SyncStatus

    /** 証明書の指紋が固定値と一致しない(FR-002)。 */
    data object TlsPinMismatch : SyncStatus
    data class AuthFailed(val code: String) : SyncStatus

    /** サーバーの seq が自分のカーソルより小さい(巻き戻し・復元の疑い)。 */
    data class RollbackSuspected(val reason: String) : SyncStatus

    /** 応答の形が契約と違うなど、再試行しても直らない可能性が高い失敗。 */
    data class Failed(val message: String) : SyncStatus
}

class SyncReport(
    val status: SyncStatus,
    /** 適用した変更(版)の数。 */
    val pulled: Int = 0,
    val pushed: Int = 0,
    /** 409 を LWW で解決して再投稿した回数。 */
    val conflictsResolved: Int = 0,
    /** 恒久的に拒否され(403 など)キューに残した変更の数。 */
    val rejected: Int = 0,
    /** 逆行検出などの警告(適用しなかった版)。 */
    val warnings: List<String> = emptyList(),
)

/**
 * 同期エンジン(pull → 適用 → push、409 → 最新取り込み + 再投稿)。暗号文のまま扱い、復号しない。
 * 1 回の [syncOnce] は直列(同時実行は待たせる)。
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

    suspend fun syncOnce(): SyncReport = mutex.withLock {
        _status.value = SyncStatus.Syncing
        val rep = run()
        _status.value = rep.status
        rep
    }

    private class Counters {
        var pulled = 0
        var pushed = 0
        var conflicts = 0
        var rejected = 0
        val warnings = ArrayList<String>()
        fun report(status: SyncStatus) = SyncReport(status, pulled, pushed, conflicts, rejected, warnings.toList())
    }

    private suspend fun run(): SyncReport {
        val c = Counters()
        // 1) 規約バージョンの確認。範囲外なら同期しない。
        when (val n = ProtocolNegotiator.negotiate(api, clientProto)) {
            is ApiResult.Failure -> return c.report(statusFor(n.error))
            is ApiResult.Ok -> when (val d = n.value) {
                ProtocolNegotiator.Decision.Compatible -> Unit
                is ProtocolNegotiator.Decision.AppUpdateRequired -> return c.report(SyncStatus.UpdateRequired(UpdateKind.APP, d.serverProto, d.minProto))
                is ProtocolNegotiator.Decision.ServerUpdateRequired -> return c.report(SyncStatus.UpdateRequired(UpdateKind.SERVER, d.serverProto, d.minProto))
            }
        }
        // 2) pull
        pull(c)?.let { return c.report(it) }
        // 3) push
        push(c)?.let { return c.report(it) }
        return c.report(SyncStatus.Idle(clock.nowEpochMillis()))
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
            store.transaction {
                for (ch in page.changes) apply(ch, since, c)
                if (page.members.isNotEmpty()) store.putMembers(page.members)
                store.setCursor(page.cursor, clock.nowEpochMillis())
            }
            cursor = page.cursor
            if (!page.hasMore) return null
        }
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
                ApplyOutcome.Applied -> {
                    store.putItemVersion(ch.item.vaultId, ch.item.itemId, ch.item.version)
                    c.pulled++
                }
                ApplyOutcome.Duplicate -> Unit
                is ApplyOutcome.RollbackWarning -> c.warnings += "${ch.item.itemId}: ${o.reason}"
            }
        }
    }

    private suspend fun push(c: Counters): SyncStatus? {
        val pending = store.pendingChanges().toMutableList()
        var idx = 0
        while (idx < pending.size) {
            var change = pending[idx]
            idx++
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
                            if (++tries > maxConflictRetries) {
                                store.markFailed(change.id, "conflict_retry_exceeded")
                                c.rejected++
                                break
                            }
                            val latest = e.latest
                            val outcome = history(change.vaultId, change.itemId).absorbLatest(latest, store.cursor())
                            if (outcome is ApplyOutcome.RollbackWarning) {
                                c.warnings += "${change.itemId}: ${outcome.reason}"
                                store.markFailed(change.id, "conflict_latest_rejected")
                                c.rejected++
                                break
                            }
                            // 上書きされる側の版(latest)は履歴に残る(FR-008)。
                            if (outcome == ApplyOutcome.Applied) store.putItemVersion(change.vaultId, change.itemId, latest)
                            if (change.kind == PendingKind.DELETE && latest.deleted) {
                                store.ack(change.id) // すでに削除済み
                                break
                            }
                            val res = policy.onConflict(latest) as ConflictResolution.RebaseOnLatest
                            change = rebase(change, res.newBaseVersion)
                            pending[idx - 1] = change
                            // 同じアイテムの後続の変更も、新しい版番号に付け替える
                            var prevVersion = res.newBaseVersion + 1
                            for (j in idx until pending.size) {
                                val n = pending[j]
                                if (n.vaultId == change.vaultId && n.itemId == change.itemId) {
                                    pending[j] = rebase(n, prevVersion)
                                    prevVersion++
                                }
                            }
                            c.conflicts++
                        }
                        is ApiError.Forbidden, is ApiError.BadRequest -> {
                            store.markFailed(change.id, if (e is ApiError.Forbidden) e.code else (e as ApiError.BadRequest).code)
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

    private fun rebase(change: PendingChange, newBase: Long): PendingChange {
        val payload = if (change.kind == PendingKind.PUT) rebaser.rebase(change, newBase + 1) else ByteArray(0)
        store.rebasePending(change.id, newBase, payload)
        return PendingChange(change.id, change.kind, change.vaultId, change.itemId, newBase, payload, change.attempts)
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
        is ApiError.Forbidden -> SyncStatus.Failed("forbidden:${e.code}")
        is ApiError.BadRequest -> SyncStatus.Failed("bad_request:${e.code}")
        ApiError.NotFound -> SyncStatus.Failed("not_found")
        is ApiError.Conflict -> SyncStatus.Failed("unexpected_conflict")
    }
}
