package gkx.sync

import gkx.domain.ApplyOutcome
import gkx.domain.ConflictPolicy
import gkx.domain.ConflictResolution
import gkx.domain.GenerationDecision
import gkx.domain.ItemHistory
import gkx.domain.KeyGenerationRule
import gkx.domain.LastWriterWins
import gkx.domain.RestoreAcceptance
import gkx.domain.RestoreDecision
import gkx.domain.RestoreDeclarationInput
import gkx.domain.RestoreLocalState
import gkx.domain.RestoreRejectReason
import gkx.domain.RestoreServerState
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

    /**
     * 巻き戻しの疑い(付録 B.3 / B.3a)。同期していない(何も適用・送信していない)。自動の再試行では解消しない。
     * [kind] で理由を区別する: [RestoreRejectReason.HEAD_SEQ_REGRESS] は宣言のない巻き戻し(サーバーの seq が
     * カーソル・受け入れた復元点より小さい)、それ以外は復元の宣言を受け入れられない理由(別のサーバー・別の復元・
     * 署名不正・再利用・未来の時刻・宣言より古い状態)。[reason] は表示・ログ用の説明(秘密を含まない)。
     */
    data class RollbackSuspected(val reason: String, val kind: RestoreRejectReason = RestoreRejectReason.HEAD_SEQ_REGRESS) : SyncStatus

    /**
     * サーバーの系統(`restore_id`)が変わったが、管理者の復元の宣言がまだ無い(付録 B.3a の 1)。
     * pull も push もしていない。ローカルの閲覧・編集は続けられ、変更は Outbox に溜まる。宣言が登録されれば次の同期で進む。
     */
    data object RestorePending : SyncStatus

    /** 応答の形が契約と違う・内部の例外など、再試行しても直らない可能性が高い失敗。 */
    data class Failed(val message: String) : SyncStatus
}

class SyncReport(
    val status: SyncStatus,
    /** 適用した変更(版)の数。 */
    val pulled: Int = 0,
    val pushed: Int = 0,
    /** 409 を解決した回数(LWW の再投稿、または衝突の写しへの付け替え)。 */
    val conflictsResolved: Int = 0,
    /** 今回、恒久的に拒否され(403 など)キューに残した変更の数。 */
    val rejected: Int = 0,
    /** 逆行検出などの警告(適用しなかった版)。 */
    val warnings: List<String> = emptyList(),
    /** 今回は送れず次回に回した変更の数(ロック中・競合の再試行の上限・承認待ち)。 */
    val deferred: Int = 0,
    /** 恒久的に拒否されてキューに残っている変更の総数(過去の同期の分も含む)。 */
    val rejectedTotal: Int = 0,
    /** 今回、復元の宣言を受け入れて「復元前の版」へ退避した確定版の数(付録 B.3a の 1)。 */
    val rewound: Int = 0,
    /** 今回の pull で、退避と同じ版が届いたので退避を取り消した数(付録 B.3a の 2)。 */
    val reclaimed: Int = 0,
    /** 残っている退避の総数。0 でなければ送り直しの計画(app 層)が要る。 */
    val orphansRemaining: Int = 0,
    /** 再同期の段階。[ResyncPhase.REPLAN] なら pull は済み、送り直しの計画が未完了。 */
    val resyncPhase: ResyncPhase = ResyncPhase.NONE,
    /** 今回の送り直しの計画で、自分の最新の退避を送り直しとして Outbox に入れたアイテムの数(付録 B.3a の 3)。 */
    val resent: Int = 0,
    /** 今回の送り直しの計画で、送らずに印を付けたアイテムの数(復元後に誰かが先に書いていた等)。 */
    val marked: Int = 0,
    /**
     * 名簿を受け入れなかった理由(`bad_signature` / `roster_rollback` / `roster_version_reused` など。ADR-020 判断 3)。
     * null なら問題なし。受け入れなかった名簿は保存しない(共有の操作は、受け入れ済みの名簿だけで判断する)。
     */
    val rosterRejected: String? = null,
    /** 今回、封じ直しの計画で Outbox に積んだ変更の数(ADR-020 判断 5)。 */
    val resealPlanned: Int = 0,
    /** 今回作った「衝突の写し」の数(FR-024。利用者がどちらを残すか選ぶ)。 */
    val conflictCopies: Int = 0,
)

/**
 * 同期エンジン(pull → 適用 → push、409 → 最新取り込み + 再投稿)。暗号文のまま扱い、復号しない。
 * 1 回の [syncOnce] は直列(同時実行は待たせる)。
 *
 * サーバーの復元(付録 B.3a): hello / sync の `restore_id` を保存値と比べ、違えば適用も送信もせずに宣言を取得し、
 * [RestoreAcceptance.decide] で判定する。確認待ちは [SyncStatus.RestorePending]、拒否は [SyncStatus.RollbackSuspected]、
 * 受け入れなら 1 トランザクションで巻き戻して(`seq > cut` を退避)から通常の pull に進む。署名検証は [restore] の差し込み口。
 *
 * 送信の失敗の扱い:
 * - 一時的(通信・承認待ち・無効化・ロック中・競合の再試行の上限): キューに残し、次の同期で送る。
 * - 恒久的(`viewer_cannot_write` / `not_member` / 404 / 4xx): 「送れなかった変更」に退避する(再送・破棄は L4 の API)。
 * - 新規作成(土台 0)の変更が、最新が削除のアイテムに 409 で当たったとき: 削除の上に封じ直さず、同じく退避する
 *   ([RejectReason.DELETED_ON_SERVER]。削除したアイテムを黙って復活させない。利用者が再送を選べば削除の次の版として送る)。
 *
 * 衝突の両方保持(FR-024。ADR-008 改訂。[policy] が `KeepBothOnConflict` で [conflictCopier] があるとき):
 * - 409 のとき、自分の編集で相手の版を上書きしない。同じアイテムへの未送信の編集を「衝突の写し」(別のアイテム)に付け替えて送る。
 *   内容が最新版と同じなら写しを作らず外す。衝突になるのは同じ土台からの別々の編集だけ(時刻は見ない)。
 * - 自分の削除が相手の編集に当たったら、削除を通さず退避する([RejectReason.EDITED_ON_SERVER])。
 * - 自分の編集が相手の削除に当たったら、土台が 0 でなくても復活させず退避する([RejectReason.DELETED_ON_SERVER])。
 *
 * 共有の保管庫と鍵の世代(ADR-020。規約バージョン 2):
 * - 保存先のカーソルが古い規約バージョンで作られていたら、1 度だけ `since=0` から取り直す(版 1 の応答には共有の変更が無いため)。
 * - 保管庫の世代が下がる変更は逆行として適用しない(警告)。未知の種類の変更は読み飛ばす。
 * - pull の後、`roster_version` が保存値より大きければ名簿を読み、[rosterVerifier] で検証できたものだけ保存する([RosterSync])。
 * - 途中から入った保管庫は、現行の版を `GET .../items` で取り直す。
 * - 送る前に、未送信の変更を保管庫の今の世代の鍵で封じ直す。それでも 409 `stale_key_generation` なら(別の端末が先に作り直した)、
 *   キューに残して次の同期(新しい世代の包みを受けた後)に回す。
 * - 封じ直しだけの変更([PendingChange.resealed])は、版の競合・拒否に当たったら捨てる(誰かの編集を自分の古い内容で上書きしない。
 *   必要なら次の [resealPlanner] が積み直す)。
 */
class SyncEngine(
    private val api: ApiClient,
    private val store: SyncStore,
    private val clock: Clock,
    private val rebaser: PayloadRebaser,
    private val restore: RestoreGuard,
    private val policy: ConflictPolicy = LastWriterWins,
    private val maxConflictRetries: Int = 5,
    private val pageLimit: Int = 200,
    private val clientProto: Int = CLIENT_PROTO,
    /**
     * 送り直しの計画(付録 B.3a の 3。app 層の実体)。段階が [ResyncPhase.REPLAN] なら pull の後・push の前に呼ぶ。
     * null なら呼ばない(段階は [ResyncPhase.REPLAN] のまま残り、push はそのまま行う。T73 までの動作)。
     */
    private val planner: ResyncPlanner? = null,
    /** 名簿の署名検証(ADR-020 判断 3)。null なら名簿を読まない(共有を使わない組み立て・テスト)。 */
    private val rosterVerifier: RosterVerifier? = null,
    /** 封じ直しの計画(ADR-020 判断 5。app 層の実体)。pull の後・push の前に呼ぶ。null なら呼ばない。 */
    private val resealPlanner: ResealPlanner? = null,
    /**
     * 衝突の写しを作る口(FR-024。app 層の実体)。[policy] が両方保持(`KeepBothOnConflict`)を選び、これが非 null のときだけ使う。
     * null なら LWW の再投稿に倒す。
     */
    private val conflictCopier: ConflictCopier? = null,
) {
    private val rosterSync: RosterSync? = rosterVerifier?.let { RosterSync(api, store, restore.serverId, it) }

    private val mutex = Mutex()
    private val _status = MutableStateFlow<SyncStatus>(SyncStatus.NeverSynced)
    val status: StateFlow<SyncStatus> get() = _status

    /**
     * 直近の同期でサーバーが知らせた、自分のアカウントの家族リカバリーの記録(復旧された時刻・取り消された時刻。どちらも Unix 秒)。
     * まだ同期していない・復旧されたことが無い・この項目の無いサーバーは null。メモリの中だけ(同期のたびに読み直す)。
     * 取り消しの時刻は、復旧の時刻があるときだけ意味を持つ。
     */
    var familyRecoveredAt: Long? = null
        private set
    var familyRecoveryUndoneAt: Long? = null
        private set

    /**
     * 直近の同期でサーバーが知らせた、家族の進行中の家族リカバリーの要求(自分への要求も含む)。無ければ空。メモリの中だけ
     * (同期のたびに読み直す。要求が止まる・完了する・失効すると、次の同期で消える)。
     */
    var recoveryPending: List<RecoveryPendingInfo> = emptyList()
        private set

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
            c.report(final, rejectedTotal(), store.orphanCount(), store.restoreState().phase)
        } catch (e: CancellationException) {
            final = before
            throw e
        } catch (e: Exception) {
            // メッセージは写さない(下の層の例外の文面に ID などが入りうる)。種類だけ残す。
            final = SyncStatus.Failed("internal_error:${e::class.simpleName ?: "unknown"}")
            c.report(
                final,
                runCatching { rejectedTotal() }.getOrDefault(0),
                runCatching { store.orphanCount() }.getOrDefault(0),
                runCatching { store.restoreState().phase }.getOrDefault(ResyncPhase.NONE),
            )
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
        var rewound = 0
        var reclaimed = 0
        var resent = 0
        var marked = 0
        var rosterRejected: String? = null
        var resealPlanned = 0
        var conflictCopies = 0
        var lastRosterVersion = 0L
        val warnings = ArrayList<String>()
        fun report(status: SyncStatus, rejectedTotal: Int, orphans: Int, phase: ResyncPhase) = SyncReport(
            status, pulled, pushed, conflicts, rejected, warnings.toList(), deferred, rejectedTotal, rewound, reclaimed, orphans, phase, resent, marked,
            rosterRejected, resealPlanned, conflictCopies,
        )
    }

    private suspend fun run(c: Counters): SyncStatus {
        // 1) 規約バージョンの確認。範囲外なら同期しない。
        val hello = when (val h = api.hello()) {
            is ApiResult.Failure -> return statusFor(h.error)
            is ApiResult.Ok -> h.value
        }
        when (val d = ProtocolNegotiator.decide(clientProto, hello.proto, hello.minProto)) {
            ProtocolNegotiator.Decision.Compatible -> Unit
            is ProtocolNegotiator.Decision.AppUpdateRequired -> return SyncStatus.UpdateRequired(UpdateKind.APP, d.serverProto, d.minProto)
            is ProtocolNegotiator.Decision.ServerUpdateRequired -> return SyncStatus.UpdateRequired(UpdateKind.SERVER, d.serverProto, d.minProto)
        }
        // 2) 系統の確認(付録 B.3a)。保存値と違えば pull / push の前に宣言を確かめる(未設定の端末は pull の最初のページで採用する)。
        val serverRestoreId = hello.restoreId ?: return SyncStatus.Failed("応答が契約と違う: restore_id が無い")
        val st = store.restoreState()
        if (st.restoreId != null && st.restoreId != serverRestoreId) {
            handleRestore(st, serverRestoreId, headSeq = null, c)?.let { return it }
        }
        // 2a) 規約バージョンを上げた端末は、1 度だけ最初から取り直す(版 1 のサーバーの応答には共有の保管庫の変更が無かった)
        if (store.syncProto() < clientProto) store.resetForProto(clientProto)
        // 3) pull
        pull(c)?.let { return it }
        // 3b) 名簿(roster_version が進んでいれば読む)と、途中から入った保管庫の現行の版の取り直し
        refreshRoster(c)?.let { return it }
        backfill(c)?.let { return it }
        // 3a) 送り直しの計画(付録 B.3a の 3)。push の前に行う: 未送信の変更の土台の付け替えと、送り直しを Outbox に入れてから送る
        replan(c)?.let { return it }
        // 3c) 封じ直しの計画(鍵の作り直しの後。古い世代の鍵で封じられた最新版を、今の世代で封じ直す変更として積む)
        resealPlanner?.let { c.resealPlanned += it.planReseals() }
        // 4) push
        push(c)?.let { return it }
        val now = clock.nowEpochMillis()
        val rejected = rejectedTotal()
        return if (rejected > 0 || c.deferred > 0) SyncStatus.Incomplete(now, rejected, c.deferred) else SyncStatus.Idle(now)
    }

    /** 失敗なら中断理由の状態、成功なら null。 */
    private suspend fun pull(c: Counters): SyncStatus? {
        var cursor = store.cursor()
        var st = store.restoreState()
        var restoreHandled = false
        while (true) {
            val page = when (val r = api.sync(cursor, pageLimit)) {
                is ApiResult.Failure -> return statusFor(r.error)
                is ApiResult.Ok -> r.value
            }
            val local = st.restoreId
            if (local == null) {
                // 保存値が未設定(この機能より前のビルド・導入直後): head_seq >= カーソルのときだけサーバーの値を採用する。
                // 下限は「採用した時刻 − 1 日」【仮定】(新しい端末の「導入時刻 − 1 日」と同じ考え方)。
                if (page.headSeq < cursor) return regress(page.headSeq, cursor)
                store.setRestoreLineage(page.restoreId, 0, nowSeconds() - RestoreAcceptance.CLOCK_SKEW_SECONDS, null)
                st = store.restoreState()
            } else if (page.restoreId != local) {
                // hello の後・pull の途中で系統が変わった。このページは適用しない。
                if (restoreHandled) return SyncStatus.Failed("系統の識別子が同期の途中で続けて変わった")
                restoreHandled = true
                handleRestore(st, page.restoreId, page.headSeq, c)?.let { return it }
                cursor = store.cursor()
                st = store.restoreState()
                continue
            } else {
                // 同じ系統(判定の 0): head_seq がカーソルと受け入れた復元点以上であること
                when (val d = RestoreAcceptance.decide(localState(st, cursor), RestoreServerState(page.restoreId, page.headSeq), null, nowSeconds())) {
                    RestoreDecision.Proceed -> Unit
                    is RestoreDecision.Reject -> return if (page.headSeq < cursor) regress(page.headSeq, cursor)
                    else SyncStatus.RollbackSuspected("サーバーの seq(${page.headSeq})が受け入れた復元点(${st.restoreHeadSeq})より小さい", d.reason)
                    else -> return SyncStatus.Failed("同じ系統の判定が想定外")
                }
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
            c.lastRosterVersion = page.rosterVersion
            familyRecoveredAt = page.familyRecoveredAt
            familyRecoveryUndoneAt = page.familyRecoveryUndoneAt.takeIf { page.familyRecoveredAt != null }
            recoveryPending = page.recoveryPending
            if (!page.hasMore) {
                finishPull(st, page, c)
                return null
            }
        }
    }

    private fun nowSeconds(): Long = clock.nowEpochMillis() / 1000

    /**
     * サーバーの名簿の版が保存値より進んでいれば読んで検証する。受け入れなかった名簿は保存せず、理由を報告に残して同期は続ける
     * (個人の保管庫の同期は名簿に依らない)。通信の失敗などで同期を止めるときだけ状態を返す。
     */
    private suspend fun refreshRoster(c: Counters): SyncStatus? {
        val sync = rosterSync ?: return null
        val known = store.rosterVersion()
        if (c.lastRosterVersion < known) {
            c.rosterRejected = gkx.domain.RosterRejectReason.ROSTER_ROLLBACK.wire
            c.warnings += "名簿の版(${c.lastRosterVersion})が受け入れ済みの版($known)より小さい"
            return null
        }
        if (c.lastRosterVersion == known) return null
        return when (val r = sync.refresh()) {
            RosterRefresh.Accepted, RosterRefresh.Unchanged -> null
            RosterRefresh.Missing -> {
                c.warnings += "名簿がまだ無い"
                null
            }
            is RosterRefresh.Rejected -> {
                c.rosterRejected = r.reason.wire
                c.warnings += "名簿を受け入れない(${r.reason.wire})"
                null
            }
            is RosterRefresh.Unavailable -> when (r.error) {
                is ApiError.MalformedResponse -> {
                    c.rosterRejected = "malformed"
                    c.warnings += "名簿の形が契約と違う"
                    null
                }
                else -> statusFor(r.error)
            }
        }
    }

    /** 途中から入った保管庫の現行の版を取り直す(`seq` はカーソルより前なので、通常の pull では届かない)。 */
    private suspend fun backfill(c: Counters): SyncStatus? {
        for (vaultId in store.vaultsNeedingBackfill()) {
            var after: String? = null
            while (true) {
                val page = when (val r = api.listVaultItems(vaultId, after, pageLimit)) {
                    is ApiResult.Ok -> r.value
                    is ApiResult.Failure -> when (val e = r.error) {
                        // もうメンバーでない・保管庫が無い: 取り直すものが無い(外れたことは同期の変更で届く)
                        is ApiError.Forbidden, ApiError.NotFound -> {
                            if (e is ApiError.Forbidden && (e.code == CODE_NOT_APPROVED || e.code == CODE_DISABLED)) return statusFor(e)
                            c.warnings += "保管庫の現行の版を取り直せない"
                            store.markBackfilled(vaultId)
                            null
                        }
                        else -> return statusFor(e)
                    }
                } ?: break
                val ids = page.items.map { it.itemId }
                if (ids != ids.sorted() || ids.toSet().size != ids.size || (after != null && ids.any { it <= after!! })) {
                    return SyncStatus.Failed("応答が契約と違う: 保管庫の版の一覧が昇順でない")
                }
                store.transaction {
                    for (it in page.items) {
                        // 過去の seq の版なので、カーソルとは比べない(アイテムの版の逆行と seq の使い回しは確かめる)
                        when (val o = history(vaultId, it.itemId).offer(it.version, 0L)) {
                            ApplyOutcome.Applied -> putConfirmed(vaultId, it.itemId, it.version, c)?.let { c.pulled++ }
                            ApplyOutcome.Duplicate -> Unit
                            is ApplyOutcome.RollbackWarning -> c.warnings += "${it.itemId}: ${o.reason}"
                        }
                    }
                    if (!page.hasMore) store.markBackfilled(vaultId)
                }
                if (!page.hasMore) break
                after = ids.lastOrNull() ?: return SyncStatus.Failed("応答が契約と違う: 続きがあるのに空のページ")
            }
        }
        return null
    }

    /**
     * 段階が [ResyncPhase.REPLAN] なら送り直しの計画を行う。済めば段階を [ResyncPhase.NONE] にして null(続けて push)。
     * ロック中で計画できなければ push もしない(未送信の変更を、復元前の土台のまま送らないため)。Outbox は残る。
     */
    private fun replan(c: Counters): SyncStatus? {
        val p = planner ?: return null
        if (store.restoreState().phase != ResyncPhase.REPLAN) return null
        return when (val r = p.replan()) {
            is ReplanResult.Done -> {
                c.resent += r.resent
                c.marked += r.marked
                store.setResyncPhase(ResyncPhase.NONE)
                null
            }
            ReplanResult.Locked -> {
                c.deferred += store.pendingChanges().size
                SyncStatus.Incomplete(clock.nowEpochMillis(), rejectedTotal(), c.deferred)
            }
        }
    }

    private fun regress(headSeq: Long, cursor: Long) =
        SyncStatus.RollbackSuspected("サーバーの seq($headSeq)が自分のカーソル($cursor)より小さい", RestoreRejectReason.HEAD_SEQ_REGRESS)

    private fun localState(st: RestoreSyncState, cursor: Long) = RestoreLocalState(
        serverId = restore.serverId,
        restoreId = st.restoreId ?: error("restore_id が未設定"),
        restoreHeadSeq = st.restoreHeadSeq,
        // restore_id があるのに下限が無い保存値は作らない(setRestoreLineage が必ず書く)。万一無ければ宣言を受け入れない側に倒す
        declaredAtFloor = st.declaredAtFloor ?: Long.MAX_VALUE,
        cursor = cursor,
    )

    /**
     * 系統が保存値と違う(付録 B.3a の 1〜7)。宣言を取得して判定する。受け入れたら巻き戻して null(続けて pull する)、
     * それ以外は同期を止める状態を返す。[headSeq] が null なら(hello で検出)、適用しない sync を 1 件だけ送って
     * サーバーの `head_seq` を得る(宣言が無いときは送らない: 確認待ちの間は pull の要求を出さない)。
     */
    private suspend fun handleRestore(st: RestoreSyncState, serverRestoreId: String, headSeq: Long?, c: Counters): SyncStatus? {
        val decl = when (val r = api.getRestoreDeclaration()) {
            is ApiResult.Failure -> return statusFor(r.error)
            is ApiResult.Ok -> r.value
        } ?: return SyncStatus.RestorePending // 判定の 1(系統が違うので判定の 0 には当たらない)
        val serverHead = headSeq ?: when (val r = api.sync(store.cursor(), 1)) {
            is ApiResult.Failure -> return statusFor(r.error)
            is ApiResult.Ok -> {
                if (r.value.restoreId != serverRestoreId) return SyncStatus.Failed("系統の識別子が hello と sync で違う")
                r.value.headSeq
            }
        }
        val valid = try {
            restore.verifier.verify(decl)
        } catch (e: Exception) {
            false // 形式が不正な ID など(検証できない宣言は偽の宣言と同じ扱い)
        }
        val input = RestoreDeclarationInput(decl.serverId, decl.restoreId, decl.baseRestoreId, decl.headSeq, decl.declaredAt, valid)
        return when (val d = RestoreAcceptance.decide(localState(st, store.cursor()), RestoreServerState(serverRestoreId, serverHead), input, nowSeconds())) {
            RestoreDecision.Pending -> SyncStatus.RestorePending
            is RestoreDecision.Reject -> SyncStatus.RollbackSuspected(rejectText(d.reason), d.reason)
            is RestoreDecision.Accept -> {
                c.rewound += store.transaction {
                    store.rewindForRestore(RestoreRewind(serverRestoreId, d.cutSeq, d.newCursor, d.newRestoreHeadSeq, d.newDeclaredAtFloor))
                }
                null
            }
            RestoreDecision.Proceed -> SyncStatus.Failed("系統が違うのに通常の同期と判定された")
        }
    }

    /**
     * pull が末尾まで済んだ。巻き戻し後の pull なら段階を進める(退避が残れば送り直しの計画待ち)。
     * 同じ系統で宣言が登録済みなのに未記録なら(復元の直後・宣言の前に登録した端末)、検証して下限と
     * `restore_head_seq` だけを引き上げる(巻き戻さない。付録 B.3a)。検証できなければ警告だけ出して記録しない。
     */
    private suspend fun finishPull(st: RestoreSyncState, last: SyncPage, c: Counters) {
        if (st.phase == ResyncPhase.PULLING) store.setResyncPhase(if (store.orphanCount() > 0) ResyncPhase.REPLAN else ResyncPhase.NONE)
        val rid = st.restoreId ?: return
        if (!last.restoreDeclared || st.declarationRecordedFor == rid) return
        val decl = when (val r = api.getRestoreDeclaration()) {
            is ApiResult.Failure -> null
            is ApiResult.Ok -> r.value
        }
        if (decl == null) {
            c.warnings += "復元の宣言を取得できない(次の同期で記録する)"
            return
        }
        val valid = try { restore.verifier.verify(decl) } catch (e: Exception) { false }
        val ok = valid && decl.serverId == restore.serverId && decl.restoreId == rid &&
            decl.declaredAt - RestoreAcceptance.CLOCK_SKEW_SECONDS <= nowSeconds() && last.headSeq >= decl.headSeq
        if (!ok) {
            c.warnings += "復元の宣言を検証できない(記録しない)"
            return
        }
        val floor = maxOf(st.declaredAtFloor ?: 0L, decl.declaredAt)
        store.setRestoreLineage(rid, maxOf(st.restoreHeadSeq, decl.headSeq), floor, rid)
    }

    private fun rejectText(r: RestoreRejectReason): String = when (r) {
        RestoreRejectReason.HEAD_SEQ_REGRESS -> "サーバーの seq が自分のカーソル・受け入れた復元点より小さい"
        RestoreRejectReason.SERVER_ID_MISMATCH -> "復元の宣言が別のサーバーのもの"
        RestoreRejectReason.RESTORE_ID_MISMATCH -> "復元の宣言が別の復元のもの(使い回し)"
        RestoreRejectReason.BAD_SIGNATURE -> "復元の宣言の署名を管理者の鍵で検証できない"
        RestoreRejectReason.DECLARATION_REPLAYED -> "受け入れ済みの宣言より古い宣言(再利用)"
        RestoreRejectReason.DECLARED_AT_IN_FUTURE -> "復元の宣言の時刻が端末の時計より 1 日を超えて未来"
        RestoreRejectReason.OLDER_THAN_DECLARED -> "サーバーの状態が宣言した復元点より古い"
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
            is SyncChange.Vault -> when (KeyGenerationRule.decide(store.vaultKeyGeneration(ch.info.id), ch.info.keyGeneration)) {
                GenerationDecision.Accept, GenerationDecision.Unchanged -> store.putVault(ch.info)
                // 鍵の世代は増えるだけ。下がる変更は適用しない(古い鍵で書かせようとする巻き戻しの疑い)
                GenerationDecision.Reject -> c.warnings += "${ch.info.id}: 保管庫の鍵の世代が逆行した(${GenerationDecision.Reject.REASON})"
            }
            is SyncChange.Unknown -> c.warnings += "未知の種類の変更を読み飛ばした(${ch.kind.take(32)})"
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
            PutVersionResult.Stored -> {
                if (store.reclaimOrphan(vaultId, itemId, v)) c.reclaimed++
                Unit
            }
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
            // 鍵が作り直されていたら、送る前に今の世代の鍵で封じ直す(ロック中なら次回に回す)
            if (change.kind == PendingKind.PUT && change.keyGeneration < store.vaultKeyGeneration(change.vaultId)) {
                val current = change
                when (val rb = rebaser.rebase(current, current.baseVersion + 1)) {
                    is RebaseResult.Rebased -> {
                        store.rebasePending(current.id, current.baseVersion, rb.payload, rb.keyGeneration)
                        change = current.with(current.baseVersion, rb.payload, rb.keyGeneration)
                        pending[idx - 1] = change
                    }
                    RebaseResult.Locked -> {
                        deferredItems += key(current)
                        c.deferred++
                        continue
                    }
                    is RebaseResult.Failed -> {
                        store.markFailed(current.id, "rebase_failed:${rb.reason}")
                        c.rejected++
                        continue
                    }
                }
            }
            var tries = 0
            while (true) {
                val r = when (change.kind) {
                    PendingKind.PUT -> api.putItem(change.vaultId, change.itemId, change.baseVersion, change.payload, change.keyGeneration, change.resealed)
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
                        // 別の端末が先に鍵を作り直した: 新しい世代の包みを次の pull で受けてから封じ直す。キューに残す
                        is ApiError.StaleKeyGeneration -> {
                            deferredItems += key(change)
                            c.deferred++
                            break
                        }
                        is ApiError.Conflict -> {
                            val current = change
                            if (current.resealed) {
                                // 封じ直しだけの変更は競合したら捨てる(相手の版を取り込むだけ)。必要なら次の計画が積み直す
                                store.transaction {
                                    val h = history(current.vaultId, current.itemId)
                                    if (h.absorbLatest(e.latest, store.cursor()) == ApplyOutcome.Applied) putConfirmed(current.vaultId, current.itemId, e.latest, c)
                                    store.ack(current.id)
                                }
                                break
                            }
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
                            if (change.resealed) store.ack(change.id) // 封じ直しが要らなくなった(すでに今の世代・削除済み)
                            else {
                                store.markFailed(change.id, e.code)
                                c.rejected++
                            }
                            break
                        }
                        ApiError.NotFound -> {
                            if (change.kind == PendingKind.DELETE || change.resealed) store.ack(change.id) // すでに無い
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
     * 3. 新規作成(土台 0)なのに最新が削除なら、封じ直さず「送れなかった変更」に回す([RejectReason.DELETED_ON_SERVER])。
     * 4. 再試行が上限なら、キューに残して次回に回す(恒久退避にはしない)。
     * 5. 未送信の変更(同じアイテムの後続も)を新しい版番号で作り直す。ロック中で作り直せなければ次回に回す。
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
        // 新規作成(土台 0)が、最新が削除のアイテムに当たった(T142): 削除の上に封じ直さない(黙って復活させない)。
        // 同じアイテムの後続の変更も一緒に「送れなかった変更」に回し、再送か破棄かを利用者に選んでもらう。
        if (change.kind == PendingKind.PUT && change.baseVersion == 0L && latest.deleted) {
            store.markFailed(change.id, RejectReason.DELETED_ON_SERVER)
            c.rejected++
            for (i in nextIdx until pending.size) {
                val n = pending[i]
                if (n.id in dropped || n.vaultId != change.vaultId || n.itemId != change.itemId) continue
                store.markFailed(n.id, RejectReason.DELETED_ON_SERVER)
                dropped += n.id
                c.rejected++
            }
            return null
        }
        val resolution = policy.onConflict(latest)
        val copier = conflictCopier
        if (resolution is ConflictResolution.KeepBoth && copier != null) {
            keepBoth(change, latest, copier, pending, nextIdx, deferredItems, dropped, c)
            return null
        }
        if (retriesExceeded) {
            deferredItems += key(change)
            c.deferred++
            return null
        }
        val newBase = when (resolution) {
            is ConflictResolution.RebaseOnLatest -> resolution.newBaseVersion
            is ConflictResolution.KeepBoth -> resolution.fallback.newBaseVersion
        }
        // 先に全部作り直してから書く(途中でロックに当たっても、キューを半端に書き換えない)。
        class Planned(val index: Int, val change: PendingChange, val newBase: Long, val payload: ByteArray, val keyGeneration: Long)
        val plan = ArrayList<Planned>()
        var base = newBase
        val chain = listOf(nextIdx - 1) + (nextIdx until pending.size).filter {
            val n = pending[it]
            n.id !in dropped && n.vaultId == change.vaultId && n.itemId == change.itemId
        }
        for (i in chain) {
            val n = pending[i]
            var gen = n.keyGeneration
            val payload = if (n.kind == PendingKind.PUT && n.resealed) {
                // 後続の封じ直しだけの変更は捨てる(土台が変わったので、封じ直す対象が違う)
                store.ack(n.id)
                dropped += n.id
                continue
            } else if (n.kind == PendingKind.PUT) {
                when (val rb = rebaser.rebase(n, base + 1)) {
                    is RebaseResult.Rebased -> {
                        gen = rb.keyGeneration
                        rb.payload
                    }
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
            plan += Planned(i, n, base, payload, gen)
            base++
        }
        var rebased: PendingChange? = null
        for (p in plan) {
            store.rebasePending(p.change.id, p.newBase, p.payload, p.keyGeneration)
            val n = p.change.with(p.newBase, p.payload, p.keyGeneration)
            pending[p.index] = n
            if (n.id == change.id) rebased = n
        }
        c.conflicts++
        return rebased
    }

    /**
     * 衝突の両方保持(FR-024)。最新版は取り込み済み。同じアイテムへの未送信の変更(この変更と後続)をまとめて扱う:
     * - 封じ直しだけの後続は捨てる。
     * - 削除を含む(自分の最後の意図は削除): 相手も削除済みなら外す。相手が編集していたら、削除より前の自分の編集は外し
     *   (自分で消した内容)、削除を [RejectReason.EDITED_ON_SERVER] で退避する。
     * - 編集だけで、相手が削除済み: 復活させず [RejectReason.DELETED_ON_SERVER] で退避する。
     * - 編集だけ: 写しに付け替えて、この同期の中で送る。内容が最新版と同じなら外す。ロック中なら次回に回す。
     */
    private fun keepBoth(
        change: PendingChange,
        latest: gkx.domain.ItemVersion,
        copier: ConflictCopier,
        pending: MutableList<PendingChange>,
        nextIdx: Int,
        deferredItems: MutableSet<String>,
        dropped: MutableSet<Long>,
        c: Counters,
    ) {
        val chain = ArrayList<PendingChange>()
        chain += change
        for (i in nextIdx until pending.size) {
            val n = pending[i]
            if (n.id in dropped || n.vaultId != change.vaultId || n.itemId != change.itemId) continue
            if (n.kind == PendingKind.PUT && n.resealed) {
                store.ack(n.id)
                dropped += n.id
            } else chain += n
        }
        fun ackAll(list: List<PendingChange>) = list.forEach {
            store.ack(it.id)
            dropped += it.id
        }
        fun rejectAll(list: List<PendingChange>, reason: String) = list.forEach {
            store.markFailed(it.id, reason)
            dropped += it.id
            c.rejected++
        }
        val deleteAt = chain.indexOfFirst { it.kind == PendingKind.DELETE }
        if (deleteAt >= 0) {
            if (latest.deleted) return ackAll(chain)
            ackAll(chain.subList(0, deleteAt))
            return rejectAll(chain.subList(deleteAt, chain.size), RejectReason.EDITED_ON_SERVER)
        }
        if (latest.deleted) return rejectAll(chain, RejectReason.DELETED_ON_SERVER)
        when (val r = copier.copy(chain, latest)) {
            ConflictCopy.Locked -> {
                deferredItems += key(change)
                c.deferred++
            }
            ConflictCopy.SameAsLatest -> ackAll(chain)
            is ConflictCopy.Failed -> rejectAll(chain, "conflict_copy_failed:${r.reason}")
            is ConflictCopy.Copied -> {
                if (r.payloads.size != chain.size) return rejectAll(chain, "conflict_copy_failed:size")
                for ((i, n) in chain.withIndex()) {
                    val moved = store.moveToConflictCopy(n.id, r.itemId, i.toLong(), r.payloads[i], r.keyGeneration)
                    dropped += n.id
                    if (moved == null) {
                        store.markFailed(n.id, "conflict_copy_failed:store")
                        c.rejected++
                    } else pending += moved
                }
                c.conflicts++
                c.conflictCopies++
            }
        }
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
        is ApiError.StaleKeyGeneration -> SyncStatus.Failed("unexpected_conflict")
        is ApiError.KeyWrapsMissing -> SyncStatus.Failed("unexpected_conflict")
    }

    private fun PendingChange.with(newBase: Long, newPayload: ByteArray, newGeneration: Long) =
        PendingChange(id, kind, vaultId, itemId, newBase, newPayload, attempts, newGeneration, resealed)

    private companion object {
        const val CODE_NOT_APPROVED = "member_not_approved"
        const val CODE_DISABLED = "member_disabled"
    }
}
