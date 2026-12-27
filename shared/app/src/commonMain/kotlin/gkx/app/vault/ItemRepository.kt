package gkx.app.vault

import gkx.app.common.Uuids
import gkx.crypto.SystemRandom
import gkx.crypto.Wipe
import gkx.domain.ItemContent
import gkx.domain.ItemOpenResult
import gkx.domain.ItemSchema
import gkx.domain.ResealAuthorship
import gkx.domain.VersionAuthorship
import gkx.domain.KeyHierarchy
import gkx.domain.OpenFailure
import gkx.domain.Permissions
import gkx.domain.VaultAction
import gkx.domain.VaultRole
import gkx.domain.isCanonicalUuid
import gkx.domain.withConflictOf
import gkx.domain.LoginItem
import gkx.domain.PasskeyItem
import gkx.domain.withTags
import gkx.platform.Clock
import gkx.storage.ItemVersionRecord
import gkx.storage.LocalDb
import gkx.storage.OrphanState
import gkx.storage.OutboxEntry
import gkx.storage.OutboxKind
import gkx.storage.RestoreOrphanRecord
import gkx.storage.VaultKind
import gkx.sync.PendingKind
import gkx.sync.RejectReason

/** 書き込み権限が無い(閲覧のみのメンバー、またはメンバーでない)。 */
class VaultPermissionException(message: String) : IllegalStateException(message)

class ItemNotFoundException(vaultId: String, itemId: String) : NoSuchElementException("アイテムが無い: $vaultId/$itemId")

/** 個人保管庫がローカルに無い(導入・初回同期が済んでいない)。 */
class NoPersonalVaultException : IllegalStateException("個人保管庫がまだ無い")

/** 復号できなかった理由(content は null になる)。 */
enum class ItemReadFailure {
    /** 自分宛ての保管庫の鍵が無い / 開けない(FR-004)。 */
    NO_VAULT_KEY,

    /** AEAD 検証失敗(鍵違い・AD 不一致 = 入れ替え・改ざん)。 */
    AUTHENTICATION_FAILED,
    UNSUPPORTED_SCHEMA,
    INVALID_CONTENT,
}

/**
 * アイテムの 1 版の表示用の写し。[content] は復号した保存値(失敗か削除版では null で、失敗は [failure])。
 * [updatedAt] は UNIX 秒(サーバー確定前はローカルの作成時刻)。[isPending] は未送信(まだサーバーで確定していない)。
 */
class ItemView(
    val vaultId: String,
    val itemId: String,
    val version: Long,
    val content: ItemContent?,
    val failure: ItemReadFailure?,
    val deleted: Boolean,
    val authorMember: String,
    val updatedAt: Long,
    val isPending: Boolean,
    /**
     * true なら、これより新しい版が AEAD の検証に失敗したため採用しなかった(改ざん・すり替えの疑い。ARCH §7.2)。
     * 表示しているのは検証に通った直近の版。UI は警告を出す。検証に通る版が 1 つも無いときは [content] が null で
     * [failure] が [ItemReadFailure.AUTHENTICATION_FAILED]、このフラグも true。
     */
    val integrityWarning: Boolean = false,
    /**
     * true なら、サーバーの復元のあとで送り直さなかった「復元前の版」がこのアイテムに残っている(印。付録 B.3a の 3)。
     * 復元後に誰かが先に書いたため、表示しているのはサーバーの現在の版。UI は目印を出し、
     * [ItemRepository.preRestoreVersions] から選ばせる([ItemRepository.restorePreRestoreVersion] / [ItemRepository.keepCurrentVersion])。
     */
    val restoreMarked: Boolean = false,
    /**
     * true なら、この版は「内容を変えずに新しい世代の鍵で封じ直しただけ」で、前の版と平文が同じことを端末が確かめた(ADR-020 判断 5)。
     * 履歴の画面は編集として数えない。サーバーが印を付けていても内容が違えば false(編集として扱う)。
     */
    val resealed: Boolean = false,
) {
    /** 衝突の写しなら、元のアイテムの ID(FR-024。[ItemRepository.conflicts])。ふつうのアイテム・開けない版は null。 */
    val conflictOf: String? get() = content?.conflictOf

    override fun toString(): String = "ItemView($vaultId/$itemId v$version deleted=$deleted pending=$isPending marked=$restoreMarked)"
}

/**
 * 「復元前の版」(サーバーの復元で退避した、復元点より後の確定版。付録 B.3a)の表示用の写し。
 * [orphanId] で [ItemRepository.restorePreRestoreVersion] に渡す。[view] の版番号・更新者・更新日時は復元前の値のまま
 * ([ItemView.isPending] は false)。[marked] は印の付いた(利用者が選ぶ)版、false は送り直し済みで参考に残している版。
 */
class PreRestoreVersion(val orphanId: Long, val view: ItemView, val marked: Boolean) {
    override fun toString(): String = "PreRestoreVersion($orphanId, $view, marked=$marked)"
}

/** 印の付いたアイテム(復元前の版が残っていて、利用者の選択を待つ)。[current] はサーバーの現在の版(無い・削除済みなら null)。 */
class RestoreMarkedItem(val vaultId: String, val itemId: String, val current: ItemView?, val preRestoreCount: Int)

/** 印の付いた復元前の版が無い(処理済み・別のアイテム)。 */
class PreRestoreVersionNotFoundException(id: Long) : NoSuchElementException("印の付いた復元前の版が無い: $id")

/**
 * 衝突(FR-024。ADR-008 改訂): 同じ版からの別々の編集がぶつかり、あとから届いた側の編集が「写し」として残っている。
 * [original] は元のアイテムの現在の版(削除済み・端末に無いなら null)、[copies] は写し(ふつうは 1 つ。古い順)。
 * 利用者が写しごとに [ItemRepository.resolveConflict] で選ぶ。どの端末(書き込めるメンバー)からでも選べ、結果は同期で全端末に届く。
 */
class ItemConflict(val vaultId: String, val originalItemId: String, val original: ItemView?, val copies: List<ItemView>)

/**
 * ゴミ箱の 1 件(FR-025): 最新の版が削除のアイテム。[last] は削除の直前の内容(開けなければ `content` が null。削除の版しか
 * 端末に無ければ [last] が null で、戻せない)。[deletedAt] は削除の時刻(Unix 秒)、[expiresAt] はゴミ箱から消える時刻
 * (削除から [ItemRepository.TRASH_RETENTION_SECONDS])。
 */
class TrashedItem(
    val vaultId: String,
    val itemId: String,
    val last: ItemView?,
    val deletedAt: Long,
    val deletedBy: String,
    val expiresAt: Long,
    /** 削除がまだサーバーに届いていない。 */
    val isPending: Boolean,
) {
    /** 「元の保管庫へ戻す」を出せるか。 */
    val canRestore: Boolean get() = last?.content != null
}

/** 衝突の選び方。 */
enum class ConflictChoice {
    /** 元のアイテム(先に届いた編集)を残す。写しは削除する(写しの履歴には残る)。 */
    KEEP_ORIGINAL,

    /** 写し(あとから届いた編集)を残す。写しの内容を元のアイテムの新しい版にし、写しは削除する(上書きされた版は元の履歴に残る)。 */
    KEEP_COPY,

    /** 両方を別々のアイテムとして残す(写しの印を外す)。 */
    KEEP_BOTH,
}

/**
 * 恒久的に拒否されて(`viewer_cannot_write` / `not_member` / `not_found` など)キューに残っている「送信できなかった変更」。UI は T53。
 * 利用者が [ItemRepository.retryRejected](再送)か [ItemRepository.discardRejected](破棄)を選ぶ。
 */
class RejectedChange(
    val id: Long,
    val kind: PendingKind,
    val vaultId: String,
    val itemId: String,
    val baseVersion: Long,
    /** サーバー応答のコードなど。平文は入らない。 */
    val reason: String,
    val attempts: Long,
    val createdAt: Long,
)

/**
 * アイテム操作(ログイン・セキュアメモの作成・閲覧・編集・削除・履歴)。ローカル DB が正で、
 * 書き込みはローカル版(seq なし)+ 送信キューに積む。送信は同期エンジンの仕事(オフラインでも閲覧・編集できる。FR-007)。
 * 鍵は [UnlockedSession] から借りる(ロック中は [SessionLockedException])。単一ライター前提。
 *
 * @param newId アイテム ID の生成(UUID 文字列)。既定は暗号用乱数の UUIDv4。
 */
class ItemRepository(
    private val db: LocalDb,
    private val session: UnlockedSession,
    private val clock: Clock,
    private val keys: KeyHierarchy = KeyHierarchy(),
    private val newId: () -> String = ::randomUuid,
) {
    // ---- 書き込み ----

    /** 作成する。[vaultId] を省略すると個人保管庫(既定)。作成したアイテムの ID を返す。 */
    fun create(content: ItemContent, vaultId: String = personalVaultId()): String {
        requireWritable(vaultId, VaultAction.WRITE)
        val itemId = newId()
        append(vaultId, itemId, version = 1, base = 0, kind = OutboxKind.ItemPut, content = content)
        return itemId
    }

    /**
     * 決まった ID で作成する(拡張が受け渡し領域に置いたパスキーの取り込み用。[PasskeyHandoff])。その ID の版がすでにあれば
     * 何もせず false(繰り返しても増えない)。自動ロックの期限は延ばさない(利用者の操作ではなく、解錠・復帰のついでに走るため)。
     */
    internal fun createWithId(vaultId: String, itemId: String, content: ItemContent): Boolean {
        require(isCanonicalUuid(itemId)) { "itemId は正規形の UUID" }
        requireWritable(vaultId, VaultAction.WRITE, touch = false)
        if (db.itemHistory(vaultId, itemId).isNotEmpty()) return false
        append(vaultId, itemId, version = 1, base = 0, kind = OutboxKind.ItemPut, content = content)
        return true
    }

    /** 編集する(新しい版として積む)。削除済み・存在しないときは [ItemNotFoundException]。 */
    fun update(vaultId: String, itemId: String, content: ItemContent, keepTags: Boolean = false) {
        requireWritable(vaultId, VaultAction.WRITE)
        val latest = effectiveVersions(vaultId, itemId).lastOrNull()
        if (latest == null || latest.deleted) throw ItemNotFoundException(vaultId, itemId)
        update(vaultId, itemId, content, latest, keepTags)
    }

    private fun update(vaultId: String, itemId: String, new: ItemContent, latest: ItemVersionRecord, keepTags: Boolean) {
        val before = view(latest).content
        val content = if (keepTags && before != null) new.withTags(before.tags) else new
        // 衝突の写しを編集しても、印は外さない(外すのは resolveConflict だけ。画面の入力欄は印を運ばない)
        val carried = if (content.conflictOf == null) before?.conflictOf?.let { content.withConflictOf(it) } ?: content else content
        append(vaultId, itemId, latest.version + 1, latest.version, OutboxKind.ItemPut, carried)
    }

    /**
     * タグだけを付け替える(FR-026。どの種類でも。パスキーも)。ほかの項目は変えない。[tags] は `TagPath` の正規形にそろえる。
     * いまと同じなら何もしない(false)。無い・削除済み・開けないアイテムは [ItemNotFoundException]、保存できないタグは [IllegalArgumentException]。
     */
    fun setTags(vaultId: String, itemId: String, tags: List<String>): Boolean {
        requireWritable(vaultId, VaultAction.WRITE)
        val latest = effectiveVersions(vaultId, itemId).lastOrNull()?.takeIf { !it.deleted } ?: throw ItemNotFoundException(vaultId, itemId)
        val before = view(latest).content ?: throw ItemNotFoundException(vaultId, itemId)
        val after = before.withTags(tags)
        if (after.tags == before.tags) return false
        append(vaultId, itemId, latest.version + 1, latest.version, OutboxKind.ItemPut, after)
        return true
    }

    /** [applyStagedPassword] の結果。 */
    internal enum class StagedUpdate { UPDATED, SAME, CREATED, UNREADABLE }

    /**
     * 拡張が受け渡し領域に置いた「ログインのパスワードの更新」を保管庫に書く(ADR-018 改訂 判断 5。時計では決めない):
     * - いまの最新版がログインで、パスワードが同じ → 何も書かない([StagedUpdate.SAME])
     * - パスワードが違う → いまの最新版を基に、パスワードだけを置かれた値にした新しい版を書く(ほかの端末の編集は残る。前の値は履歴に残る)
     * - アイテムが削除されている → 新しいアイテムとして作る。端末にそのアイテムが無い → 同じ ID で作る
     * - 最新版を開けない・ログインでない → 何もしない([StagedUpdate.UNREADABLE]。ファイルは残す)
     * 自動で呼ばれるので、自動ロックの期限は延ばさない。
     */
    internal fun applyStagedPassword(vaultId: String, itemId: String, staged: LoginItem): StagedUpdate {
        requireWritable(vaultId, VaultAction.WRITE, touch = false)
        val latest = effectiveVersions(vaultId, itemId).lastOrNull()
        if (latest == null) {
            append(vaultId, itemId, version = 1, base = 0, kind = OutboxKind.ItemPut, content = staged)
            return StagedUpdate.CREATED
        }
        if (latest.deleted) {
            append(vaultId, newId(), version = 1, base = 0, kind = OutboxKind.ItemPut, content = staged)
            return StagedUpdate.CREATED
        }
        val current = view(latest).content as? LoginItem ?: return StagedUpdate.UNREADABLE
        if (current.password == staged.password) return StagedUpdate.SAME
        update(vaultId, itemId, current.copy(password = staged.password), latest, keepTags = false)
        return StagedUpdate.UPDATED
    }

    // ---- 衝突の両方保持(FR-024。写しを作るのは同期の ItemConflictCopier) ----

    /**
     * 選択を待っている衝突(保管庫 ID・元のアイテム ID の順)。同期のたびに読み直されるので、自動ロックの期限は延ばさない。
     * 開けない写しは含めない(印が読めない)。
     */
    fun conflicts(): List<ItemConflict> {
        session.ensureUnlocked()
        return list().filter { it.conflictOf != null }
            .groupBy { it.vaultId to it.conflictOf!! }
            .map { (k, copies) -> ItemConflict(k.first, k.second, latest(k.first, k.second), copies.sortedWith(compareBy({ it.updatedAt }, { it.itemId }))) }
            .sortedWith(compareBy({ it.vaultId }, { it.originalItemId }))
    }

    /**
     * 衝突の写し [copyItemId] について、どちらを残すかを決める(利用者が明示的に選んだときだけ呼ぶ)。変更は送信待ちに積まれ、
     * 同期で全端末に届く。写しでない・無いアイテムは [ItemNotFoundException]、書けない保管庫は [VaultPermissionException]。
     * [ConflictChoice.KEEP_COPY] で元のアイテムが削除済みなら、削除の次の版として戻す。元のアイテムが端末に無ければ、写しの印だけを外す。
     */
    fun resolveConflict(vaultId: String, copyItemId: String, choice: ConflictChoice) {
        requireWritable(vaultId, if (choice == ConflictChoice.KEEP_BOTH) VaultAction.WRITE else VaultAction.DELETE)
        if (choice == ConflictChoice.KEEP_COPY) requireWritable(vaultId, VaultAction.WRITE, touch = false)
        val copy = effectiveVersions(vaultId, copyItemId).lastOrNull()?.takeIf { !it.deleted } ?: throw ItemNotFoundException(vaultId, copyItemId)
        val content = view(copy).content ?: throw IllegalStateException("衝突の写しを開けない")
        val originalId = content.conflictOf ?: throw ItemNotFoundException(vaultId, copyItemId)
        val original = effectiveVersions(vaultId, originalId).lastOrNull()
        db.transaction {
            when {
                choice == ConflictChoice.KEEP_ORIGINAL -> append(vaultId, copyItemId, copy.version + 1, copy.version, OutboxKind.ItemDelete, null)
                choice == ConflictChoice.KEEP_BOTH || original == null ->
                    append(vaultId, copyItemId, copy.version + 1, copy.version, OutboxKind.ItemPut, content.withConflictOf(null))
                else -> {
                    // 元のアイテム自身が別の衝突の写しなら、その印は保つ
                    val keep = if (original.deleted) null else view(original).content?.conflictOf
                    append(vaultId, originalId, original.version + 1, original.version, OutboxKind.ItemPut, content.withConflictOf(keep))
                    append(vaultId, copyItemId, copy.version + 1, copy.version, OutboxKind.ItemDelete, null)
                }
            }
        }
    }

    /** 削除する(tombstone の版を積む。履歴は残る)。 */
    fun delete(vaultId: String, itemId: String) {
        requireWritable(vaultId, VaultAction.DELETE)
        val latest = effectiveVersions(vaultId, itemId).lastOrNull()
        if (latest == null || latest.deleted) throw ItemNotFoundException(vaultId, itemId)
        append(vaultId, itemId, latest.version + 1, latest.version, OutboxKind.ItemDelete, null)
    }

    /**
     * 保管庫の間で移す(FR-021。ADR-020 判断 7): 移動先に新しいアイテムとして作り、元を削除する(1 トランザクション)。
     * 移動先のアイテムの ID を返す。履歴は元の保管庫に残り、移動先へは持ち込まない(移動先のメンバーに過去の版を見せない)。
     * 元を削除できる権限と、移動先に書ける権限の両方が要る(どちらかが無ければ [VaultPermissionException] で、何も書かない)。
     * 同じ保管庫・削除済み・開けないアイテムは [IllegalArgumentException] / [ItemNotFoundException] / [IllegalStateException]。
     */
    fun move(vaultId: String, itemId: String, toVaultId: String): String {
        require(vaultId != toVaultId) { "移動先が同じ保管庫" }
        requireWritable(vaultId, VaultAction.DELETE)
        requireWritable(toVaultId, VaultAction.WRITE)
        val versions = effectiveVersions(vaultId, itemId)
        val latest = versions.lastOrNull()
        if (latest == null || latest.deleted) throw ItemNotFoundException(vaultId, itemId)
        val content = view(latest).content ?: throw IllegalStateException("移すアイテムを開けない")
        val newItemId = newId()
        db.transaction {
            append(toVaultId, newItemId, version = 1, base = 0, kind = OutboxKind.ItemPut, content = content)
            append(vaultId, itemId, latest.version + 1, latest.version, OutboxKind.ItemDelete, null)
        }
        return newItemId
    }

    /**
     * 封じ直しの計画(ADR-020 判断 5。同期エンジンが pull の後・push の前に呼ぶ)。自分が書ける共有の保管庫で、最新版(削除でない・
     * 確定済み)が保管庫の今の世代より古い鍵で封じられているアイテムを、同じ内容のまま今の世代の鍵で封じ直す変更として積む。
     * 未送信の変更があるアイテムは飛ばす(その変更が今の世代で送られる)。ロック中・鍵が無い・開けないものは飛ばす(何も書かない)。
     * 自動ロックの期限は延ばさない。積んだ数を返す。
     */
    fun planReseals(): Int {
        if (session.isLocked) return 0
        var planned = 0
        try {
            for (vault in db.listVaults()) {
                if (vault.kind != VaultKind.Shared || vault.keyGeneration <= 1) continue
                val role = db.listMemberships(vault.id).firstOrNull { it.memberId == session.memberId }?.let { VaultRole.fromWire(it.role.wire) }
                if (role == null || !Permissions.allows(role, VaultAction.WRITE)) continue
                val queued = db.outbox.all().filter { it.vaultId == vault.id }.map { it.itemId }.toSet()
                for (r in db.latestItems(vault.id)) {
                    if (r.deleted || r.seq == null || r.keyGeneration >= vault.keyGeneration || r.itemId in queued) continue
                    val content = view(r).content ?: continue
                    append(vault.id, r.itemId, r.version + 1, r.version, OutboxKind.ItemPut, content, resealed = true)
                    planned++
                }
            }
        } catch (e: SessionLockedException) {
            return planned
        } catch (e: VaultPermissionException) {
            return planned // 今の世代の鍵をまだ開けない(名簿・包みが未着)。次の同期でやり直す
        }
        return planned
    }

    // ---- 読み取り ----

    /**
     * 最新版が削除でないアイテム(復号して返す)。[vaultId] を省略すると全保管庫。
     * 画面は同期の状態が変わるたびに一覧を読み直すので、ここでは自動ロックの期限を延ばさない(自動同期で解錠が続かないように)。
     */
    fun list(vaultId: String? = null): List<ItemView> {
        session.ensureUnlocked()
        val vaults = if (vaultId != null) listOf(vaultId) else db.listVaults().map { it.id }
        return vaults.flatMap { v ->
            db.latestItems(v).map { it.itemId }.sorted().mapNotNull { id -> latest(v, id) }
        }
    }

    /**
     * 最新版(未送信を含む)。存在しない・削除済みは null。
     *
     * AEAD の検証に失敗した版は「最新」として採用しない(ARCH §7.2。同期は復号しないので、検証は閲覧時に行う):
     * 検証に通る直近の版を返し、[ItemView.integrityWarning] を立てる。
     */
    fun get(vaultId: String, itemId: String): ItemView? {
        session.touch()
        return latest(vaultId, itemId)
    }

    /**
     * 共有の保管庫の「パスワード変更を促す一覧」の中身(FR-022 の 3 つ目。ADR-020 判断 5: 切り替えの時点でその保管庫にあった
     * ログインとパスキー。封じ直しの進み具合とは無関係)。[generation] は保管庫の鍵の今の世代。期限は延ばさない。
     *
     * - 「切り替えの時点にあった」= 今の世代より古い鍵で封じた版か、封じ直しの版(中身は切り替えの前のまま)が端末にある。
     *   時刻は比べない(世代だけで決める)。切り替えの後に作った・移してきたアイテムは出さない
     * - ログインは、切り替えの前の最後の版とパスワードが違っていれば出さない(変更が済んだ)。名前やメモだけの編集では消えない。
     *   前の版を開けず比べられないときは出したままにする
     * - パスキーは変更できないので、アイテムを削除するまで出す
     * - [all] = true(まだ鍵を作り直していない)なら、いまあるログインとパスキーをすべて出す
     */
    internal fun rotationReview(vaultId: String, generation: Long, all: Boolean): List<VaultReviewItem> {
        session.ensureUnlocked()
        return db.latestItems(vaultId).map { it.itemId }.sorted().mapNotNull { id ->
            val now = latest(vaultId, id)?.content ?: return@mapNotNull null
            val row = when (now) {
                is LoginItem -> VaultReviewItem(vaultId, id, false, now.name, now.username, now.url)
                is PasskeyItem -> VaultReviewItem(vaultId, id, true, now.name, now.username, now.relyingParty)
                else -> return@mapNotNull null
            }
            if (all) return@mapNotNull row
            val before = effectiveVersions(vaultId, id).lastOrNull { !it.deleted && (it.keyGeneration < generation || it.resealed) }
                ?: return@mapNotNull null
            val old = view(before).content
            if (now is LoginItem && old is LoginItem && old.password != now.password) null else row
        }.sortedWith(compareBy({ it.name }, { it.itemId }))
    }

    /** [get] の本体(期限は延ばさない)。 */
    private fun latest(vaultId: String, itemId: String): ItemView? {
        val versions = effectiveVersions(vaultId, itemId)
        if (versions.isEmpty() || versions.last().deleted) return null
        val marked = isRestoreMarked(vaultId, itemId)
        var skipped = false
        for (i in versions.indices.reversed()) {
            val r = versions[i]
            if (r.deleted) return null // 検証に失敗した版の下は削除済み: 削除のまま扱う
            val v = view(r, integrityWarning = skipped, marked = marked)
            if (v.failure != ItemReadFailure.AUTHENTICATION_FAILED) return if (r.resealed) skipReseals(versions, i, v) else v
            skipped = true
        }
        return view(versions.last(), integrityWarning = true, marked = marked)
    }

    /** 履歴(新しい版が先頭)。削除の版も含む。確定版と未送信のローカル版を含み、復号して返す。 */
    fun history(vaultId: String, itemId: String): List<ItemView> {
        session.touch()
        val marked = isRestoreMarked(vaultId, itemId)
        val versions = effectiveVersions(vaultId, itemId)
        return versions.indices.reversed().map { i ->
            val v = view(versions[i], marked = marked)
            when (resealCheck(versions, i, v)) {
                ResealCheck.VERIFIED -> v.copy(resealed = true)
                // 前の版が端末に無い(サーバーが古い版を消した後に入った端末など): サーバーの申告に従い、編集として数えない
                ResealCheck.UNVERIFIABLE -> if (versions[i].hasOriginal) v.copy(resealed = true) else v
                ResealCheck.NOT_RESEAL -> v
            }
        }
    }

    private enum class ResealCheck { VERIFIED, NOT_RESEAL, UNVERIFIABLE }

    /** サーバーが元の更新者と日時を両方申告している(封じ直しの版だけに付く)。 */
    private val ItemVersionRecord.hasOriginal: Boolean get() = resealed && originalAuthorMember != null && originalCreatedAt != null

    /**
     * 版 [index] が「封じ直しただけ」と申告されていて、前の版と平文が同じか(端末が確かめる。サーバーは内容を見られないため)。
     * 違えば [ResealCheck.NOT_RESEAL](編集として扱う)。前の版が端末に無い・開けないために確かめられなければ
     * [ResealCheck.UNVERIFIABLE]。
     */
    private fun resealCheck(versions: List<ItemVersionRecord>, index: Int, current: ItemView): ResealCheck {
        val r = versions[index]
        if (!r.resealed || r.deleted) return ResealCheck.NOT_RESEAL
        val a = current.content ?: return ResealCheck.NOT_RESEAL
        val prev = versions.getOrNull(index - 1) ?: return ResealCheck.UNVERIFIABLE
        // あいだの版が欠けている(サーバーが消した後に入った端末)なら、申告があるときは比べずに申告に従う
        if (prev.version != r.version - 1 && r.hasOriginal) return ResealCheck.UNVERIFIABLE
        if (prev.deleted) return ResealCheck.NOT_RESEAL
        val b = view(prev).content ?: return ResealCheck.UNVERIFIABLE
        return if (sameContent(a, b)) ResealCheck.VERIFIED else ResealCheck.NOT_RESEAL
    }


    private fun sameContent(a: ItemContent, b: ItemContent): Boolean {
        val x = ItemSchema.encode(a)
        val y = ItemSchema.encode(b)
        try {
            return x.contentEquals(y)
        } finally {
            Wipe.wipe(x)
            Wipe.wipe(y)
        }
    }

    private fun ItemView.copy(resealed: Boolean = this.resealed, authorMember: String = this.authorMember, updatedAt: Long = this.updatedAt) =
        ItemView(vaultId, itemId, version, content, failure, deleted, authorMember, updatedAt, isPending, integrityWarning, restoreMarked, resealed)

    /**
     * 最新版 [index] の表示用の写しを、封じ直しを編集として数えない形にする(ADR-020 判断 5): 更新者と更新日時を
     * 「最後に内容を変えた版」のものにする(版番号と内容は最新版のまま)。判定は [ResealAuthorship.displayed]
     * (ベクタ `item_retention` の `display`)。
     *
     * 「封じ直しとして数える」のは、前の版と平文が同じと端末が確かめた版と、前の版が端末に無い・開けないために確かめられないが
     * サーバーが元の更新者と日時を申告している版(サーバーは古い世代の版を 30 日で消す。後から入った端末は前の版を持たない)。
     * 申告されていても内容が前の版と違えば、編集として扱う。
     */
    private fun skipReseals(versions: List<ItemVersionRecord>, index: Int, v: ItemView): ItemView {
        val chain = ArrayDeque<VersionAuthorship>()
        var i = index
        var cur = v
        while (true) {
            val r = versions[i]
            val check = resealCheck(versions, i, cur)
            val counts = check == ResealCheck.VERIFIED || (check == ResealCheck.UNVERIFIABLE && r.hasOriginal)
            chain.addFirst(
                VersionAuthorship(r.authorMember, r.createdAt, counts, r.originalAuthorMember.takeIf { counts }, r.originalCreatedAt.takeIf { counts }),
            )
            if (check != ResealCheck.VERIFIED) break // 前の版と比べられるのはここまで
            i--
            cur = view(versions[i])
        }
        val shown = ResealAuthorship.displayed(chain) ?: return v
        return if (shown.authorMember == v.authorMember && shown.updatedAt == v.updatedAt) v else v.copy(authorMember = shown.authorMember, updatedAt = shown.updatedAt)
    }

    // ---- ゴミ箱と履歴からの復元(FR-025) ----

    /**
     * ゴミ箱: 削除から [TRASH_RETENTION_SECONDS] 以内のアイテム(新しい削除が先頭)。期限は端末の時計で数える(表示の規則。
     * 残り([TrashedItem.expiresAt] − 今)は 0 より大きく [TRASH_RETENTION_SECONDS] 以下。削除の時刻が端末の時計より先でも超えない。
     * 版の順序の判定には使わない)。同期のたびに読み直されるので、自動ロックの期限は延ばさない。
     */
    fun trash(vaultId: String? = null): List<TrashedItem> {
        session.ensureUnlocked()
        val now = nowSeconds()
        val vaults = if (vaultId != null) listOf(vaultId) else db.listVaults().map { it.id }
        return vaults.flatMap { v ->
            db.latestItems(v).map { it.itemId }.sorted().mapNotNull { id ->
                val versions = effectiveVersions(v, id)
                val tomb = versions.lastOrNull()?.takeIf { it.deleted } ?: return@mapNotNull null
                // 削除の時刻はサーバーの時計で付くことがある。端末の時計より先でも、残りが保持の期間を超えないように抑える
                val expires = minOf(tomb.createdAt, now) + TRASH_RETENTION_SECONDS
                if (expires <= now) return@mapNotNull null
                TrashedItem(v, id, lastContentBeforeDelete(versions), tomb.createdAt, tomb.authorMember, expires, isPending = tomb.seq == null)
            }
        }.sortedWith(compareByDescending<TrashedItem> { it.deletedAt }.thenBy { it.itemId })
    }

    /** 最後の削除でない版のうち、開ける直近のもの(無ければ、開けない直近のもの。削除の版しか無ければ null)。 */
    private fun lastContentBeforeDelete(versions: List<ItemVersionRecord>): ItemView? {
        var unreadable: ItemView? = null
        for (r in versions.asReversed()) {
            if (r.deleted) continue
            val v = view(r)
            if (v.content != null) return v
            if (unreadable == null) unreadable = v
        }
        return unreadable
    }

    /**
     * ゴミ箱のアイテムを元の保管庫へ戻す: 削除の直前の内容を、削除の次の版として書く(履歴はつながったまま)。
     * ゴミ箱に無い(削除されていない・端末に無い・削除の前の版が端末に無い)なら [ItemNotFoundException]、内容を開けなければ
     * [VaultPermissionException]。期限を過ぎていても、端末に内容が残っていれば戻せる(表示から外れているだけ)。
     * 使うのは端末の写しだけ(サーバーに取りに行かない): サーバーが前の版を消した後でも、端末に残っていれば戻せる。
     */
    fun restoreFromTrash(vaultId: String, itemId: String) {
        requireWritable(vaultId, VaultAction.WRITE)
        val versions = effectiveVersions(vaultId, itemId)
        val tomb = versions.lastOrNull()?.takeIf { it.deleted } ?: throw ItemNotFoundException(vaultId, itemId)
        // 削除の版しか端末に無い(サーバーが削除から 30 日で前の版を消した後に入った端末): 戻せる内容が無い
        val last = lastContentBeforeDelete(versions) ?: throw ItemNotFoundException(vaultId, itemId)
        val content = last.content ?: throw VaultPermissionException("保管庫の鍵が開けない: 削除の前の版を読めない")
        append(vaultId, itemId, tomb.version + 1, tomb.version, OutboxKind.ItemPut, content)
    }

    /**
     * 履歴の版 [version] に戻す: その版の内容を、最新版の次の版として書く(あいだの版は履歴に残る)。アイテムが削除済みなら、
     * 削除の次の版として戻る。その版が無い・削除の版なら [ItemNotFoundException]、開けなければ [VaultPermissionException]。
     * いまの最新版と同じ内容なら何もしない(false)。衝突の写しの印は、いまの最新版のものを保つ。
     */
    fun restoreVersion(vaultId: String, itemId: String, version: Long): Boolean {
        requireWritable(vaultId, VaultAction.WRITE)
        val versions = effectiveVersions(vaultId, itemId)
        val latest = versions.lastOrNull() ?: throw ItemNotFoundException(vaultId, itemId)
        val target = versions.firstOrNull { it.version == version && !it.deleted } ?: throw ItemNotFoundException(vaultId, itemId)
        val old = view(target).content ?: throw VaultPermissionException("保管庫の鍵が開けない: この版を読めない")
        val current = if (latest.deleted) null else view(latest).content
        val content = old.withConflictOf(if (latest.deleted) old.conflictOf else current?.conflictOf)
        if (current != null && sameContent(current, content)) return false
        append(vaultId, itemId, latest.version + 1, latest.version, OutboxKind.ItemPut, content)
        return true
    }

    /** 恒久的に拒否されて送れなかった変更(キューに残っている)。古い順。 */
    fun rejectedChanges(): List<RejectedChange> =
        db.outbox.all().filter { it.lastError != null }.map {
            RejectedChange(
                it.id,
                if (it.kind == OutboxKind.ItemPut) PendingKind.PUT else PendingKind.DELETE,
                it.vaultId, it.itemId, it.baseVersion, it.lastError!!, it.attempts, it.createdAt,
            )
        }

    /**
     * 拒否された変更 [id] を送信待ちに戻す(次の同期で再送される)。権限が変わった・管理者が直したあとに使う。
     * 拒否された変更でなければ false(何もしない)。
     *
     * キューの末尾に積み直す(【仮定】storage に「エラーを消す」口が無いため)。同じアイテムの後続の変更も順序を保って
     * 積み直すので、アイテム内の送信順は変わらない。**変更の id は変わる**([rejectedChanges] を取り直すこと)。
     *
     * 理由が [RejectReason.DELETED_ON_SERVER](削除済みのアイテムへの新規作成。T142)のときは、削除の次の版として作り直して積む
     * (解錠中で、書き込める保管庫であること。そうでなければ [SessionLockedException] / [VaultPermissionException])。
     * [RejectReason.EDITED_ON_SERVER](別の端末の編集に当たった削除。FR-024)のときは、最新版の次の版として削除を積む
     * (利用者が、相手の編集ごと削除すると選んだ。相手の版は履歴に残る)。
     */
    fun retryRejected(id: Long): Boolean {
        val rejected = db.outbox.all().firstOrNull { it.id == id && it.lastError != null } ?: return false
        return when (rejected.lastError) {
            // どちらも、土台を確定済みの最新版に付け替えてから送る(元の土台のまま戻すと同じ 409 で止まり続ける)
            RejectReason.DELETED_ON_SERVER, RejectReason.EDITED_ON_SERVER -> reviveOnDeleted(rejected)
            else -> requeueRejected(id)
        }
    }

    /**
     * 「削除済みのアイテムへの新規作成」([RejectReason.DELETED_ON_SERVER])の再送(T142)。利用者が復活を選んだので、
     * 確定済みの最新版(削除)の次の版として作り直して積む。土台 0 のまま戻すと同じ 409 で止まり続けるため。
     * 同じ理由で一緒に退避された後続の変更も、順序を保って作り直す。開けない暗号文があれば [IllegalStateException](何も書かない)。
     */
    private fun reviveOnDeleted(target: OutboxEntry): Boolean {
        requireWritable(target.vaultId, if (target.kind == OutboxKind.ItemDelete) VaultAction.DELETE else VaultAction.WRITE)
        val vault = db.getVault(target.vaultId) ?: throw VaultPermissionException("保管庫の鍵が開けない: ${target.vaultId}")
        val vk = session.vaultKeyFor(db, target.vaultId, vault.keyGeneration) ?: throw VaultPermissionException("保管庫の鍵が開けない: ${target.vaultId}")
        val chain = db.outbox.all().filter {
            it.id >= target.id && it.vaultId == target.vaultId && it.itemId == target.itemId &&
                it.lastError == target.lastError
        }
        var base = db.itemHistory(target.vaultId, target.itemId).filter { it.seq != null }.maxOfOrNull { it.version } ?: 0L
        class Planned(val old: OutboxEntry, val base: Long, val payload: ByteArray)
        val plan = chain.map { e ->
            val payload = if (e.kind == OutboxKind.ItemPut) {
                val old = session.vaultKeyFor(db, e.vaultId, e.keyGeneration) ?: throw IllegalStateException("送れなかった変更を開けない")
                when (val o = keys.openItem(old, e.vaultId, e.itemId, e.baseVersion + 1, ItemSchema.CURRENT, e.payload)) {
                    is ItemOpenResult.Opened -> keys.sealItem(vk, e.vaultId, e.itemId, base + 1, o.content).blob
                    is ItemOpenResult.Failed -> throw IllegalStateException("送れなかった変更を開けない")
                }
            } else ByteArray(0)
            Planned(e, base++, payload)
        }
        val now = nowSeconds()
        db.transaction {
            for (p in plan) {
                db.putItemVersion(
                    ItemVersionRecord(
                        p.old.vaultId, p.old.itemId, p.base + 1, null, p.payload, p.old.kind == OutboxKind.ItemDelete, session.memberId, now,
                        vault.keyGeneration,
                    ),
                )
                db.outbox.enqueue(p.old.kind, p.old.vaultId, p.old.itemId, p.base, p.payload, p.old.createdAt, vault.keyGeneration)
                db.outbox.ack(p.old.id)
            }
        }
        return true
    }

    private fun requeueRejected(id: Long): Boolean = db.transaction {
        val all = db.outbox.all()
        val target = all.firstOrNull { it.id == id && it.lastError != null } ?: return@transaction false
        val chain = all.filter { it.id >= id && it.vaultId == target.vaultId && it.itemId == target.itemId }
        for (e in chain) {
            val newId = db.outbox.enqueue(e.kind, e.vaultId, e.itemId, e.baseVersion, e.payload, e.createdAt, e.keyGeneration, e.resealed)
            // 後続のうち、別に拒否されていたものは拒否のまま残す
            if (e.id != id && e.lastError != null) db.outbox.markFailed(newId, e.lastError!!)
            db.outbox.ack(e.id)
        }
        true
    }

    /**
     * 拒否された変更 [id] を破棄する(利用者が明示的に選んだときだけ呼ぶ。元に戻せない)。
     * キューから外し、対応する未送信のローカル版は表示されなくなる(確定済みの最新版の表示に戻る)。
     * 拒否された変更でなければ false(送信待ちの変更は破棄しない)。
     */
    fun discardRejected(id: Long): Boolean = db.transaction {
        val target = db.outbox.all().firstOrNull { it.id == id && it.lastError != null } ?: return@transaction false
        db.outbox.ack(target.id)
        true
    }

    // ---- サーバー復元後の印(付録 B.3a の 3。送り直しの計画は RestoreResyncPlanner) ----

    /** 印の付いたアイテム(復元前の版が残り、利用者の選択を待つもの)。現在の版が無い(削除済み・サーバーに無い)アイテムも含む。 */
    fun restoreMarkedItems(): List<RestoreMarkedItem> {
        session.ensureUnlocked() // 一覧と一緒に同期のたびに読み直されるので、期限は延ばさない
        return db.restoreOrphans().filter { it.state == OrphanState.Marked }
            .groupBy { it.vaultId to it.itemId }
            .map { (k, os) -> RestoreMarkedItem(k.first, k.second, latest(k.first, k.second), os.size) }
            .sortedWith(compareBy({ it.vaultId }, { it.itemId }))
    }

    /** アイテムの「復元前の版」(新しい版が先頭)。元の版番号で復号して返す。印の付いた版と送り直し済みの版を含む。 */
    fun preRestoreVersions(vaultId: String, itemId: String): List<PreRestoreVersion> {
        session.touch()
        return db.restoreOrphans().filter { it.vaultId == vaultId && it.itemId == itemId && it.state != OrphanState.Pending }
            .sortedWith(compareByDescending<RestoreOrphanRecord> { it.version }.thenByDescending { it.id })
            .map { o ->
                val r = ItemVersionRecord(o.vaultId, o.itemId, o.version, o.seq, o.blob, o.deleted, o.authorMember, o.createdAt, o.keyGeneration, o.resealed)
                PreRestoreVersion(o.id, view(r), o.state == OrphanState.Marked)
            }
    }

    /**
     * 「現在の版のままにする」: 印を解消する(利用者が明示的に選んだときだけ呼ぶ)。印の付いた復元前の版を退避から消す
     * (付録 B.3a「利用者が解決するまで保持」)。消した件数を返す(印が無ければ 0)。
     */
    fun keepCurrentVersion(vaultId: String, itemId: String): Int {
        session.touch()
        return db.transaction {
            val marked = db.restoreOrphans().filter { it.vaultId == vaultId && it.itemId == itemId && it.state == OrphanState.Marked }
            for (o in marked) db.removeRestoreOrphan(o.id)
            marked.size
        }
    }

    /**
     * 「復元前の版を新しい版として送る」: 印の付いた版 [orphanId] の内容を、現在の最新版の次の版として積む(送信は同期が行う)。
     * 削除の版なら、現在の版を削除する(すでに無ければ何も積まない)。そのあとアイテムの印を解消する(印の付いた版を退避から消す)。
     * 書き込み権限が無ければ [VaultPermissionException]、印の付いた版でなければ [PreRestoreVersionNotFoundException]、
     * 復号できなければ [IllegalStateException](何も書かない)。
     */
    fun restorePreRestoreVersion(orphanId: Long) {
        val o = db.restoreOrphans().firstOrNull { it.id == orphanId && it.state == OrphanState.Marked }
            ?: throw PreRestoreVersionNotFoundException(orphanId)
        requireWritable(o.vaultId, if (o.deleted) VaultAction.DELETE else VaultAction.WRITE)
        val latest = effectiveVersions(o.vaultId, o.itemId).lastOrNull()
        val content = if (o.deleted) {
            null
        } else {
            val r = ItemVersionRecord(o.vaultId, o.itemId, o.version, o.seq, o.blob, o.deleted, o.authorMember, o.createdAt, o.keyGeneration, o.resealed)
            view(r).content ?: throw IllegalStateException("復元前の版を開けない")
        }
        db.transaction {
            val base = latest?.version ?: 0L
            when {
                content != null -> append(o.vaultId, o.itemId, base + 1, base, OutboxKind.ItemPut, content)
                latest != null && !latest.deleted -> append(o.vaultId, o.itemId, base + 1, base, OutboxKind.ItemDelete, null)
                else -> Unit // すでに無い: 削除のまま
            }
            for (m in db.restoreOrphans()) {
                if (m.vaultId == o.vaultId && m.itemId == o.itemId && m.state == OrphanState.Marked) db.removeRestoreOrphan(m.id)
            }
        }
    }

    /** 個人保管庫の ID(自分がメンバーである個人保管庫)。無ければ [NoPersonalVaultException]。 */
    fun personalVaultId(): String =
        db.listVaults().firstOrNull { v ->
            v.kind == VaultKind.Personal && db.listMemberships(v.id).any { it.memberId == session.memberId }
        }?.id ?: throw NoPersonalVaultException()

    // ---- 内部 ----

    companion object {
        /** ゴミ箱に残す期間(30 日。Q-03)。 */
        const val TRASH_RETENTION_SECONDS: Long = 30L * 24 * 60 * 60
    }

    private fun nowSeconds(): Long = clock.nowEpochMillis() / 1000

    private fun requireWritable(vaultId: String, action: VaultAction, touch: Boolean = true) {
        if (touch) session.touch() else session.ensureUnlocked()
        val role = db.listMemberships(vaultId).firstOrNull { it.memberId == session.memberId }
            ?.let { VaultRole.fromWire(it.role.wire) }
            ?: throw VaultPermissionException("この保管庫のメンバーではない: $vaultId")
        if (!Permissions.allows(role, action)) throw VaultPermissionException("この保管庫では編集できない(閲覧のみ)")
    }

    /**
     * 確定版 + 「確定済みの最大の版より新しく、送信キューに対応する変更がある」未送信のローカル版(版の昇順)。
     * - 同じ版番号を他端末に取られて置き換わった古い未送信行は、ここで見えなくなる。
     * - キューに対応する変更が無い未送信行(409 の付け替えで版番号が変わったあとの旧版番号の行、破棄した変更の行)は
     *   孤児なので見せない(最新として表示され続けない)。
     */
    private fun effectiveVersions(vaultId: String, itemId: String): List<ItemVersionRecord> {
        val all = db.itemHistory(vaultId, itemId)
        val maxConfirmed = all.filter { it.seq != null }.maxOfOrNull { it.version } ?: 0L
        if (all.all { it.seq != null }) return all.sortedBy { it.version }
        val queued = db.outbox.all().filter { it.vaultId == vaultId && it.itemId == itemId }.map { it.baseVersion + 1 }.toSet()
        return all.filter { it.seq != null || (it.version > maxConfirmed && it.version in queued) }.sortedBy { it.version }
    }

    /** 版を積む。暗号文は保管庫の今の世代の鍵で封じ、その世代を版と送信キューに記録する(ADR-020 判断 4)。 */
    private fun append(
        vaultId: String,
        itemId: String,
        version: Long,
        base: Long,
        kind: OutboxKind,
        content: ItemContent?,
        resealed: Boolean = false,
    ) {
        val generation = db.getVault(vaultId)?.keyGeneration ?: throw VaultPermissionException("保管庫の鍵が開けない: $vaultId")
        val blob = if (content == null) {
            ByteArray(0)
        } else {
            val vk = session.vaultKeyFrom(db, vaultId) ?: throw VaultPermissionException("保管庫の鍵が開けない: $vaultId")
            ItemSchema.encode(content) // 検証だけ先に(不正は IllegalArgumentException。DB は触らない)
                .also { Wipe.wipe(it) }
            keys.sealItem(vk, vaultId, itemId, version, content).blob
        }
        val now = nowSeconds()
        db.transaction {
            db.putItemVersion(
                ItemVersionRecord(vaultId, itemId, version, null, blob, deleted = content == null, session.memberId, now, generation, resealed),
            )
            db.outbox.enqueue(kind, vaultId, itemId, base, blob, now, generation, resealed)
        }
    }

    private fun isRestoreMarked(vaultId: String, itemId: String): Boolean =
        db.restoreOrphans().any { it.vaultId == vaultId && it.itemId == itemId && it.state == OrphanState.Marked }

    private fun view(r: ItemVersionRecord, integrityWarning: Boolean = false, marked: Boolean = false): ItemView {
        var content: ItemContent? = null
        var failure: ItemReadFailure? = null
        if (!r.deleted) {
            val vk = session.vaultKeyFor(db, r.vaultId, r.keyGeneration)
            if (vk == null) {
                failure = ItemReadFailure.NO_VAULT_KEY
            } else {
                when (val o = keys.openItem(vk, r.vaultId, r.itemId, r.version, ItemSchema.CURRENT, r.blob)) {
                    is ItemOpenResult.Opened -> content = o.content
                    is ItemOpenResult.Failed -> failure = when (o.reason) {
                        OpenFailure.AUTHENTICATION_FAILED -> ItemReadFailure.AUTHENTICATION_FAILED
                        OpenFailure.UNSUPPORTED_SCHEMA -> ItemReadFailure.UNSUPPORTED_SCHEMA
                        OpenFailure.INVALID_CONTENT -> ItemReadFailure.INVALID_CONTENT
                    }
                }
            }
        }
        return ItemView(r.vaultId, r.itemId, r.version, content, failure, r.deleted, r.authorMember, r.createdAt, r.seq == null, integrityWarning, marked)
    }
}

/** UUIDv4 の文字列(暗号用乱数)。アイテム ID は AD に 16 バイトで入るので UUID 形式にする。 */
internal fun randomUuid(): String = Uuids.random(SystemRandom)
