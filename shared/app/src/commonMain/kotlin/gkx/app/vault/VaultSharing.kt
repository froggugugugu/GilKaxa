package gkx.app.vault

import gkx.app.common.Uuids
import gkx.crypto.Aead
import gkx.crypto.RandomSource
import gkx.crypto.SystemRandom
import gkx.crypto.Wipe
import gkx.domain.KeyHierarchy
import gkx.domain.RosterStatus
import gkx.domain.VaultKey
import gkx.domain.VaultRole
import gkx.storage.KeyWrapRecord
import gkx.storage.LocalDb
import gkx.storage.MemberRole
import gkx.storage.MembershipRecord
import gkx.storage.RosterMemberRecord
import gkx.storage.VaultKind
import gkx.storage.VaultRecord
import gkx.sync.ApiClient
import gkx.sync.ApiError
import gkx.sync.ApiResult
import gkx.sync.GenerationWrap
import gkx.sync.Json
import gkx.sync.MemberWrap
import gkx.sync.RejectReason
import gkx.sync.RosterRefresh
import gkx.sync.RosterSync
import gkx.sync.VaultInfo
import gkx.sync.obj
import gkx.sync.strOrNull

/** 共有の操作の失敗の種別。画面はこれで文言を選ぶ。 */
sealed interface SharingError {
    /** ロック中。解錠し直す。 */
    data object Locked : SharingError

    /** 保管庫がこの端末に無い(まだ同期していない・外れた)。 */
    data object VaultNotFound : SharingError

    /** 個人の保管庫では行えない(メンバーを足せない・抜けられない)。 */
    data object PersonalVault : SharingError

    /** 持ち主だけが行える。 */
    data object NotOwner : SharingError

    /** 対象がその保管庫のメンバーでない。 */
    data object NotMember : SharingError

    /** 対象がすでにメンバー。 */
    data object AlreadyMember : SharingError

    /**
     * 管理者が署名した名簿が無い・検証できない([reason] は `missing` / `bad_signature` / `roster_rollback` など)。
     * 検証できない公開鍵には保管庫の鍵を包まない(付録 A.5。ADR-020 判断 3)。
     */
    data class RosterUnavailable(val reason: String) : SharingError

    /** 対象が名簿に居ない・`active` でない(承認前・家族から削除済み)。包まない。 */
    data class MemberNotActive(val memberId: String) : SharingError

    /** 自分がこの保管庫の鍵を開けない。 */
    data object KeyUnavailable : SharingError

    /** 端末の状態がサーバーより古い(別の端末が鍵を作り直した・メンバーが変わった)。同期してからやり直す。 */
    data object OutOfDate : SharingError

    /** 版が残っている世代 [keyGenerations] の鍵を自分が持っていないので、その世代の包みを添えられない。 */
    data class KeyWrapsMissing(val keyGenerations: List<Long>) : SharingError

    /** 保管庫の数の上限(作る側・入る側)。 */
    data object VaultLimitReached : SharingError

    /** 持ち主は自分を外せない・抜けられない。 */
    data object OwnerCannotLeave : SharingError

    data class InvalidInput(val field: String) : SharingError
    data class Api(val error: ApiError) : SharingError
}

sealed interface SharingResult<out T> {
    data class Ok<T>(val value: T) : SharingResult<T>
    data class Err(val error: SharingError) : SharingResult<Nothing>
}

/** 保管庫のメンバーの表示用の写し。[displayName] は名簿の表示名(名簿に居なければ null)。 */
class VaultMemberView(
    val memberId: String,
    val displayName: String?,
    val role: VaultRole,
    val isOwner: Boolean,
    val isSelf: Boolean,
    /** 名簿で `active` か(false は名簿に居ない・家族から削除済み)。 */
    val active: Boolean,
)

/**
 * 保管庫の表示用の写し。[name] は保管庫名(開けなければ null)。[canEdit] は自分が書けるか、[isOwner] は自分が持ち主か。
 * [rotationPending] は「メンバーが外れたあと、まだ鍵を作り直していない」。
 * [ownerChanged] は「持ち主が変わったことをまだ知らせていない」(R-10。[previousOwnerId] は変わる前の持ち主。画面は知らせてから
 * [VaultSharing.acknowledgeOwnerChange] を呼ぶ)。
 */
class VaultSummary(
    val id: String,
    val isPersonal: Boolean,
    val name: String?,
    val ownerMemberId: String?,
    val isOwner: Boolean,
    val canEdit: Boolean,
    val keyGeneration: Long,
    val rotationPending: Boolean,
    val ownerChanged: Boolean,
    val previousOwnerId: String?,
    val members: List<VaultMemberView>,
    /**
     * 持ち主が作成のときに選んだ色とアイコンの ID([VaultAppearance] の一覧の値)。選んでいない・個人の保管庫・開けない・
     * この版が知らない値は null(画面は今までどおり保管庫 ID から決める)。
     */
    val color: String? = null,
    val icon: String? = null,
)

/**
 * 共有の保管庫の色とアイコンの一覧(FR-021 の 1 つ目。2026-12-27 の人間の決定: 作成のときに持ち主が選ぶ)。値は保管庫の情報
 * (暗号文の中)に入る ID で、**変えない・消さない**(足すのは末尾に)。実際の色と絵は画面が ID から決める。
 * 一覧に無い値は、読むときは「指定なし」、作るときは拒む。
 */
object VaultAppearance {
    val colors: List<String> = listOf("red", "orange", "yellow", "green", "teal", "blue", "indigo", "purple", "pink", "brown")
    val icons: List<String> = listOf("home", "money", "shopping", "school", "work", "travel", "health", "subscription", "family", "key")

    internal fun colorOrNull(id: String?): String? = id?.takeIf { it in colors }
    internal fun iconOrNull(id: String?): String? = id?.takeIf { it in icons }
}

/** 名簿の 1 人(共有の相手を選ぶ画面用)。 */
class FamilyMember(val memberId: String, val displayName: String, val active: Boolean, val isSelf: Boolean)

/** 保管庫の情報の中身。[color] と [icon] は [VaultAppearance] の一覧の値か null(指定なし・知らない値)。 */
internal class VaultMetaContent(val name: String, val color: String?, val icon: String?)

/**
 * 保管庫の情報(名前と、任意の色・アイコン)の暗号化。保管庫の鍵(今の世代)で封じる(Q-13。AD は導入の個人の保管庫と同じ形)。
 * 平文は JSON のオブジェクト `{"name":…,"color":…,"icon":…}`(`color` / `icon` は選んだときだけ入れる)。
 */
internal object VaultMeta {
    const val MAX_NAME_CHARS = 100

    private fun ad(vaultId: String): ByteArray = ("GKX-VAULTMETA-v1$vaultId").encodeToByteArray()

    fun seal(vk: VaultKey, vaultId: String, name: String, random: RandomSource, color: String? = null, icon: String? = null): ByteArray {
        val json = buildString {
            append("{\"name\":").append(Json.quote(name))
            if (color != null) append(",\"color\":").append(Json.quote(color))
            if (icon != null) append(",\"icon\":").append(Json.quote(icon))
            append('}')
        }
        return Aead.seal(vk.bytes, json.encodeToByteArray(), ad(vaultId), random)
    }

    /** 開けない・形が違えば null。色とアイコンは、欠けている・文字列でない・一覧に無い値なら null(読むのは止めない)。 */
    fun open(vk: VaultKey, vaultId: String, metaBlob: ByteArray): VaultMetaContent? = openPlain(vk, vaultId, metaBlob)?.let(::parse)

    fun openName(vk: VaultKey, vaultId: String, metaBlob: ByteArray): String? = open(vk, vaultId, metaBlob)?.name

    private fun parse(plain: ByteArray): VaultMetaContent? = try {
        val o = Json.parse(plain.decodeToString()).obj("meta")
        o.strOrNull("name")?.let { VaultMetaContent(it, VaultAppearance.colorOrNull(o.strOrNull("color")), VaultAppearance.iconOrNull(o.strOrNull("icon"))) }
    } catch (e: Exception) {
        null
    }

    /** 平文のまま取り出す(鍵の作り直し用)。開けない・名前を読めない形なら null。 */
    fun openPlain(vk: VaultKey, vaultId: String, metaBlob: ByteArray): ByteArray? =
        Aead.open(vk.bytes, metaBlob, ad(vaultId))?.takeIf { parse(it) != null }

    /**
     * [openPlain] の平文を、そのまま新しい鍵で封じる(鍵の作り直し)。作り直さずに写すので、色・アイコンも、この版が知らない
     * キーや値(新しい版のアプリが足したもの)も落とさない。
     */
    fun sealPlain(vk: VaultKey, vaultId: String, plain: ByteArray, random: RandomSource): ByteArray = Aead.seal(vk.bytes, plain, ad(vaultId), random)
}

/**
 * 共有の保管庫のユースケース(FR-020 / FR-021 / FR-022。ADR-020)。作成・メンバーの追加と除外・権限の変更・退出・鍵の作り直し。
 *
 * - 包む相手の公開鍵は、管理者が署名した名簿(検証できたもの)で `active` の人のものだけを使う。包む直前に名簿を読み直す。
 *   サーバーの申告(同期の `members`)は使わない。
 * - 成功した操作の結果は、応答をもとにローカル DB にも書く(次の同期を待たずに使える。同期で同じ値が届く)。
 * - 鍵の作り直しの後のアイテムの封じ直しは、同期エンジンが `ItemRepository.planReseals` で積む(ここでは行わない)。
 * - 自動ロックの期限は、利用者の操作の入口(作成・追加・除外・退出・権限の変更)で延ばす。[rotatePending] は延ばさない。
 */
class VaultSharing(
    private val db: LocalDb,
    private val session: UnlockedSession,
    private val api: ApiClient,
    private val rosterSync: RosterSync,
    private val keys: KeyHierarchy = KeyHierarchy(),
    private val random: RandomSource = SystemRandom,
    private val newId: () -> String = { Uuids.random(random) },
) {
    private val self: String get() = session.memberId

    // ---- 読み取り(期限は延ばさない。画面が同期のたびに読み直すため) ----

    /** 端末が知っている保管庫(個人が先、共有は作成順)。ロック中は [SessionLockedException]。 */
    fun vaults(): List<VaultSummary> {
        session.ensureUnlocked()
        val roster = db.roster().members.associateBy { it.memberId }
        return db.listVaults().sortedBy { it.kind != VaultKind.Personal }.map { summary(it, roster) }
    }

    fun vault(vaultId: String): VaultSummary? {
        session.ensureUnlocked()
        val v = db.getVault(vaultId) ?: return null
        return summary(v, db.roster().members.associateBy { it.memberId })
    }

    /** 名簿の人(表示名の順)。名簿がまだ無ければ空。 */
    fun family(): List<FamilyMember> = db.roster().members
        .map { FamilyMember(it.memberId, it.displayName, it.status == RosterStatus.ACTIVE.wire, it.memberId == self) }
        .sortedWith(compareBy({ it.displayName }, { it.memberId }))

    /** 保管庫に足せる人(名簿で `active`、自分以外、まだメンバーでない)。 */
    fun shareCandidates(vaultId: String): List<FamilyMember> {
        val members = db.listMemberships(vaultId).map { it.memberId }.toSet()
        return family().filter { it.active && !it.isSelf && it.memberId !in members }
    }

    private fun summary(v: VaultRecord, roster: Map<String, RosterMemberRecord>): VaultSummary {
        val memberships = db.listMemberships(v.id)
        val mine = memberships.firstOrNull { it.memberId == self }
        val meta = session.vaultKeyFor(db, v.id)?.let { VaultMeta.open(it, v.id, v.metaBlob) }
        val name = meta?.name
        val shared = v.kind == VaultKind.Shared
        return VaultSummary(
            color = meta?.color.takeIf { shared },
            icon = meta?.icon.takeIf { shared },
            id = v.id,
            isPersonal = v.kind == VaultKind.Personal,
            name = name,
            ownerMemberId = v.ownerMember,
            isOwner = v.kind == VaultKind.Shared && v.ownerMember == self,
            canEdit = mine?.role == MemberRole.Editor,
            keyGeneration = v.keyGeneration,
            rotationPending = v.rotationPending,
            ownerChanged = v.ownerChanged,
            previousOwnerId = v.previousOwner,
            members = memberships.map { m ->
                val r = roster[m.memberId]
                VaultMemberView(
                    m.memberId, r?.displayName, if (m.role == MemberRole.Editor) VaultRole.EDITOR else VaultRole.VIEWER,
                    isOwner = m.memberId == v.ownerMember, isSelf = m.memberId == self, active = r?.status == RosterStatus.ACTIVE.wire,
                )
            },
        )
    }

    /** 「持ち主が変わりました」を利用者に知らせた後に呼ぶ(印を消す)。 */
    fun acknowledgeOwnerChange(vaultId: String) {
        session.touch()
        db.setOwnerChanged(vaultId, false, null)
    }

    // ---- 書き込み ----

    /**
     * 共有の保管庫を作る。自分が持ち主・編集者になる。成功なら保管庫の ID。[color] と [icon] は [VaultAppearance] の一覧の値か
     * null(選ばない)。一覧に無い値は拒む([SharingError.InvalidInput] の `color` / `icon`)。作成の後からは変えられない。
     */
    suspend fun createSharedVault(name: String, color: String? = null, icon: String? = null): SharingResult<String> = guarded {
        session.touch()
        val trimmed = name.trim()
        if (trimmed.isEmpty() || trimmed.length > VaultMeta.MAX_NAME_CHARS) return@guarded err(SharingError.InvalidInput("name"))
        if (color != null && color !in VaultAppearance.colors) return@guarded err(SharingError.InvalidInput("color"))
        if (icon != null && icon !in VaultAppearance.icons) return@guarded err(SharingError.InvalidInput("icon"))
        // 自分宛ての包みも、名簿の自分の公開鍵で開く(持ち主 = 送り主)。名簿に自分が居なければ、作っても開けない
        val me = activeRosterMember(self) ?: return@guarded rosterError(self)
        val vaultId = newId()
        val vk = keys.newVaultKey()
        val (meta, wrap) = try {
            VaultMeta.seal(vk, vaultId, trimmed, random, color, icon) to session.withPersonalKeys { keys.wrapVaultKeyV2(vk, vaultId, 1, me.personalPk, it) }
        } finally {
            vk.wipe()
        }
        when (val r = api.createVault(vaultId, meta, wrap)) {
            is ApiResult.Failure -> err(map(r.error))
            is ApiResult.Ok -> {
                val v = r.value
                if (v.kind != VaultKind.Shared.wire || v.ownerMember != self || v.keyGeneration != 1L) {
                    return@guarded err(SharingError.Api(ApiError.MalformedResponse("作成した保管庫の応答が要求と違う")))
                }
                db.transaction {
                    db.putVault(v.toRecord())
                    db.putMembership(MembershipRecord(vaultId, self, MemberRole.Editor, 1))
                    db.putKeyWrap(KeyWrapRecord(vaultId, self, 1, wrap, self))
                }
                SharingResult.Ok(vaultId)
            }
        }
    }

    /**
     * 保管庫にメンバーを足す(持ち主だけ)。対象が名簿で `active` のときだけ、自分が持っている全世代の鍵を対象の公開鍵へ包んで送る
     * (封じ直されていないアイテムと履歴を開けるようにする。ADR-020 判断 4)。
     */
    suspend fun addMember(vaultId: String, memberId: String, role: VaultRole): SharingResult<Unit> = guarded {
        session.touch()
        val vault = ownedVault(vaultId).let { it.first ?: return@guarded err(it.second!!) }
        if (db.listMemberships(vaultId).any { it.memberId == memberId }) return@guarded err(SharingError.AlreadyMember)
        refreshRoster()?.let { return@guarded err(it) }
        val target = activeRosterMember(memberId) ?: return@guarded rosterError(memberId)
        val wraps = ArrayList<GenerationWrap>()
        for (w in db.listKeyWraps(vaultId, self).sortedBy { it.keyGeneration }) {
            val vk = session.vaultKeyFor(db, vaultId, w.keyGeneration)
            if (vk == null) {
                if (w.keyGeneration == vault.keyGeneration) return@guarded err(SharingError.KeyUnavailable)
                continue // 開けない過去の世代は添えない(版が残っていればサーバーが key_wraps_missing で知らせる)
            }
            wraps += GenerationWrap(w.keyGeneration, session.withPersonalKeys { keys.wrapVaultKeyV2(vk, vaultId, w.keyGeneration, target.personalPk, it) })
        }
        if (wraps.none { it.keyGeneration == vault.keyGeneration }) return@guarded err(SharingError.KeyUnavailable)
        when (val r = api.putVaultMember(vaultId, memberId, role.wire, wraps)) {
            is ApiResult.Failure -> err(map(r.error, memberId))
            is ApiResult.Ok -> {
                db.putMembership(MembershipRecord(vaultId, memberId, role.toStorage(), r.value.keyGeneration))
                SharingResult.Ok(Unit)
            }
        }
    }

    /** メンバーの権限を変える(持ち主だけ。持ち主自身の権限は変えられない)。 */
    suspend fun changeRole(vaultId: String, memberId: String, role: VaultRole): SharingResult<Unit> = guarded {
        session.touch()
        ownedVault(vaultId).let { it.first ?: return@guarded err(it.second!!) }
        if (memberId == self) return@guarded err(SharingError.InvalidInput("member_id"))
        if (db.listMemberships(vaultId).none { it.memberId == memberId }) return@guarded err(SharingError.NotMember)
        when (val r = api.putVaultMember(vaultId, memberId, role.wire, null)) {
            is ApiResult.Failure -> err(map(r.error, memberId))
            is ApiResult.Ok -> {
                db.putMembership(MembershipRecord(vaultId, memberId, role.toStorage(), r.value.keyGeneration))
                SharingResult.Ok(Unit)
            }
        }
    }

    /**
     * メンバーを保管庫から外す(持ち主だけ)。除外と鍵の作り直しを 1 回で行う([rotate])。外した人は新しい世代の鍵を得られない。
     * すでに見た内容は取り消せない(パスワードの変更は利用者が行う)。
     */
    suspend fun removeMember(vaultId: String, memberId: String): SharingResult<Unit> {
        if (memberId == self) return err(SharingError.OwnerCannotLeave)
        return rotate(vaultId, listOf(memberId), touch = true)
    }

    /** 保管庫の鍵を作り直す(持ち主だけ。FR-022)。 */
    suspend fun rotate(vaultId: String): SharingResult<Unit> = rotate(vaultId, emptyList(), touch = true)

    /**
     * 自分が持ち主で「作り直し待ち」の保管庫の鍵を作り直す(メンバーが自分から抜けた・家族から削除された後。ADR-020 判断 5)。
     * 同期の後に自動で呼ぶ(自動ロックの期限は延ばさない)。作り直した保管庫の数を返す。失敗した保管庫は次の機会に回す。
     */
    suspend fun rotatePending(): Int {
        if (session.isLocked) return 0
        var done = 0
        for (v in db.listVaults()) {
            if (v.kind != VaultKind.Shared || !v.rotationPending || v.ownerMember != self) continue
            if (rotate(v.id, emptyList(), touch = false) is SharingResult.Ok) done++
        }
        return done
    }

    private suspend fun rotate(vaultId: String, remove: List<String>, touch: Boolean): SharingResult<Unit> = guarded {
        if (touch) session.touch() else session.ensureUnlocked()
        val vault = ownedVault(vaultId).let { it.first ?: return@guarded err(it.second!!) }
        val members = db.listMemberships(vaultId)
        for (m in remove) if (members.none { it.memberId == m }) return@guarded err(SharingError.NotMember)
        refreshRoster()?.let { return@guarded err(it) }
        val current = session.vaultKeyFor(db, vaultId, vault.keyGeneration) ?: return@guarded err(SharingError.KeyUnavailable)
        val metaPlain = VaultMeta.openPlain(current, vaultId, vault.metaBlob) ?: return@guarded err(SharingError.KeyUnavailable)
        val remaining = members.filter { it.memberId !in remove }
        val newGeneration = vault.keyGeneration + 1
        val vk = keys.newVaultKey()
        val meta: ByteArray
        val wraps: List<MemberWrap>
        try {
            // 残る全員が名簿で active であること(検証できない公開鍵には包まない)
            val recipients = remaining.map { m -> activeRosterMember(m.memberId) ?: return@guarded rosterError(m.memberId) }
            meta = VaultMeta.sealPlain(vk, vaultId, metaPlain, random)
            wraps = recipients.map { r ->
                MemberWrap(r.memberId, session.withPersonalKeys { keys.wrapVaultKeyV2(vk, vaultId, newGeneration, r.personalPk, it) })
            }
        } finally {
            vk.wipe()
        }
        when (val r = api.rotateVault(vaultId, vault.keyGeneration, meta, remove, wraps)) {
            is ApiResult.Failure -> err(map(r.error))
            is ApiResult.Ok -> {
                val v = r.value
                if (v.keyGeneration != newGeneration) return@guarded err(SharingError.Api(ApiError.MalformedResponse("作り直しの応答の世代が違う")))
                db.transaction {
                    db.putVault(v.toRecord())
                    for (m in remove) db.removeMembership(vaultId, m)
                    for (m in remaining) db.putMembership(MembershipRecord(vaultId, m.memberId, m.role, newGeneration))
                    db.putKeyWrap(KeyWrapRecord(vaultId, self, newGeneration, wraps.first { it.memberId == self }.wrappedVk, self))
                }
                SharingResult.Ok(Unit)
            }
        }
    }

    /**
     * 自分から保管庫を抜ける(持ち主は抜けられない)。成功したら、この端末からその保管庫の鍵と暗号文を消す(ADR-020 D-7)。
     * 未送信の変更は「送れなかった変更」に残る。
     */
    suspend fun leave(vaultId: String): SharingResult<Unit> = guarded {
        session.touch()
        val vault = db.getVault(vaultId) ?: return@guarded err(SharingError.VaultNotFound)
        if (vault.kind != VaultKind.Shared) return@guarded err(SharingError.PersonalVault)
        if (vault.ownerMember == self) return@guarded err(SharingError.OwnerCannotLeave)
        when (val r = api.deleteVaultMember(vaultId, self)) {
            is ApiResult.Failure -> err(map(r.error))
            is ApiResult.Ok -> {
                db.transaction {
                    for (e in db.outbox.all()) {
                        if (e.vaultId == vaultId && e.lastError == null) db.outbox.markFailed(e.id, RejectReason.REMOVED_FROM_VAULT)
                    }
                    db.dropVault(vaultId)
                }
                session.forgetVault(vaultId)
                SharingResult.Ok(Unit)
            }
        }
    }

    // ---- 内部 ----

    private fun err(e: SharingError): SharingResult.Err = SharingResult.Err(e)

    private inline fun <T> guarded(block: () -> SharingResult<T>): SharingResult<T> = try {
        block()
    } catch (e: SessionLockedException) {
        err(SharingError.Locked)
    }

    /** 自分が持ち主の共有の保管庫。違えば理由。 */
    private fun ownedVault(vaultId: String): Pair<VaultRecord?, SharingError?> {
        val v = db.getVault(vaultId) ?: return null to SharingError.VaultNotFound
        if (v.kind != VaultKind.Shared) return null to SharingError.PersonalVault
        if (v.ownerMember != self) return null to SharingError.NotOwner
        return v to null
    }

    /** 包む直前に名簿を読み直す。受け入れられない名簿・読めない名簿なら包まない。 */
    private suspend fun refreshRoster(): SharingError? = when (val r = rosterSync.refresh()) {
        RosterRefresh.Accepted, RosterRefresh.Unchanged -> null
        RosterRefresh.Missing -> SharingError.RosterUnavailable("missing")
        is RosterRefresh.Rejected -> SharingError.RosterUnavailable(r.reason.wire)
        is RosterRefresh.Unavailable -> SharingError.Api(r.error)
    }

    private fun activeRosterMember(memberId: String): RosterMemberRecord? =
        db.roster().members.firstOrNull { it.memberId == memberId && it.status == RosterStatus.ACTIVE.wire }

    private fun rosterError(memberId: String): SharingResult.Err =
        err(if (db.roster().version == 0L) SharingError.RosterUnavailable("missing") else SharingError.MemberNotActive(memberId))

    private fun map(e: ApiError, memberId: String = ""): SharingError = when (e) {
        is ApiError.StaleKeyGeneration -> SharingError.OutOfDate
        is ApiError.KeyWrapsMissing -> SharingError.KeyWrapsMissing(e.keyGenerations)
        is ApiError.Forbidden -> when (e.code) {
            "not_owner" -> SharingError.NotOwner
            "personal_vault" -> SharingError.PersonalVault
            "not_member" -> SharingError.VaultNotFound
            else -> SharingError.Api(e)
        }
        is ApiError.BadRequest -> when (e.code) {
            "member_not_active" -> SharingError.MemberNotActive(memberId)
            "vault_limit_reached" -> SharingError.VaultLimitReached
            "owner_cannot_leave" -> SharingError.OwnerCannotLeave
            "key_wraps_mismatch" -> SharingError.OutOfDate
            else -> SharingError.Api(e)
        }
        ApiError.NotFound -> SharingError.NotMember
        else -> SharingError.Api(e)
    }

    private fun VaultRole.toStorage(): MemberRole = if (this == VaultRole.EDITOR) MemberRole.Editor else MemberRole.Viewer

    private fun VaultInfo.toRecord(): VaultRecord =
        VaultRecord(id, VaultKind.fromWire(kind), metaBlob, createdAt, ownerMember, keyGeneration, rotationPending)
}
