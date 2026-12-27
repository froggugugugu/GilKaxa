package gkx.app.admin

import gkx.crypto.Signer
import gkx.crypto.Wipe
import gkx.domain.Roster
import gkx.domain.RosterMember
import gkx.domain.RosterStatus
import gkx.storage.LocalDb
import gkx.storage.RosterMemberRecord
import gkx.storage.RosterRecord
import gkx.sync.ApiError
import gkx.sync.ApiResult
import gkx.sync.RosterRefresh
import gkx.sync.RosterSync

/**
 * 名簿(管理者が署名したメンバーの一覧。ADR-020 判断 3)を作って登録する(管理者の端末だけ)。
 *
 * 署名するのは、管理者の端末が自分で確かめた公開鍵だけ(サーバーの申告をそのまま署名しない):
 * - すでに名簿(端末が検証して保存した版)に居る人は、その公開鍵と表示名をそのまま引き継ぐ。
 * - 新しく載せる人は、管理者自身(公開鍵が端末の自分の個人公開鍵と同じ)、指紋を読み合わせて今承認する人、または
 *   管理者の承認署名(`approval_sig`)が端末の管理者署名公開鍵で検証できる人(M1 のうちに承認した家族)に限る。
 * - 状態は `active` → `disabled` にだけ進める(家族から削除した人は `disabled` で残す。戻さない)。承認待ちの人は載せない。
 */
class RosterPublisher(
    private val api: AdminApi,
    private val db: LocalDb,
    private val rosterSync: RosterSync,
    private val selfMemberId: String,
    private val selfPersonalPk: ByteArray,
    private val adminSignSeed: ByteArray,
    private val adminSignPk: ByteArray,
    private val serverId: String,
) {
    /**
     * 次の版の名簿を作る(まだ登録しない)。[approving] は今承認する人(指紋を確かめ済み)、[disabling] は家族から削除する人。
     * 先にサーバーの名簿を読み直して検証する(別の管理者の端末が進めた版の上に作るため)。
     */
    internal suspend fun next(server: List<AdminMember>, approving: AdminMember? = null, disabling: String? = null): AdminResult<Roster> {
        when (val r = rosterSync.refresh()) {
            RosterRefresh.Accepted, RosterRefresh.Unchanged, RosterRefresh.Missing -> Unit
            is RosterRefresh.Rejected -> return adminErr(AdminError.RosterUnavailable(r.reason.wire))
            is RosterRefresh.Unavailable -> return adminErr(r.error.toAdmin())
        }
        val current = db.roster()
        val members = LinkedHashMap<String, RosterMember>()
        for (m in current.members) {
            val status = RosterStatus.fromWire(m.status) ?: return adminErr(AdminError.RosterUnavailable("malformed"))
            members[m.memberId] = RosterMember(m.memberId, m.personalPk, m.displayName, status)
        }
        for (m in server) {
            val known = members[m.id]
            if (known != null) {
                // 公開鍵と表示名は引き継ぐ。状態は disabled へだけ進める
                if (m.state == MemberState.DISABLED && known.status != RosterStatus.DISABLED) {
                    members[m.id] = RosterMember(known.memberId, known.personalPk, known.displayName, RosterStatus.DISABLED)
                }
                continue
            }
            if (m.state == MemberState.PENDING && m.id != approving?.id) continue
            val trusted = when {
                m.id == selfMemberId -> m.personalPk.contentEquals(selfPersonalPk)
                m.id == approving?.id -> m.personalPk.contentEquals(approving.personalPk)
                else -> m.approvalSig?.let { ApprovalMessage.verify(it, m.id, m.personalPk, adminSignPk) } ?: false
            }
            if (!trusted) continue // 確かめられない公開鍵は載せない(その人には誰も包めない。承認し直す)
            val status = if (m.state == MemberState.DISABLED) RosterStatus.DISABLED else RosterStatus.ACTIVE
            members[m.id] = RosterMember(m.id, m.personalPk, m.displayName, status)
        }
        if (disabling != null) {
            members[disabling]?.let { members[disabling] = RosterMember(it.memberId, it.personalPk, it.displayName, RosterStatus.DISABLED) }
        }
        if (members.isEmpty()) return adminErr(AdminError.RosterUnavailable("empty"))
        val secretKey = Signer.keyPairFromSeed(adminSignSeed).secretKey
        return try {
            AdminResult.Ok(Roster.sign(serverId, current.version + 1, members.values.toList(), secretKey))
        } catch (e: IllegalArgumentException) {
            adminErr(AdminError.RosterUnavailable("malformed"))
        } finally {
            Wipe.wipe(secretKey)
        }
    }

    /** 自分が署名して、サーバーが受け取った名簿を端末にも保存する(次の同期を待たずに包めるようにする)。 */
    internal fun saveAccepted(roster: Roster) {
        if (roster.version <= db.roster().version) return
        db.replaceRoster(
            RosterRecord(roster.version, roster.signature, roster.members.map { RosterMemberRecord(it.memberId, it.personalPk, it.displayName, it.status.wire) }),
        )
    }

    /**
     * 名簿が要るのにまだ無い・載せるべき人が載っていないとき、新しい版を登録する(導入の直後の管理者 1 人の名簿、M1 から上げた家族の
     * 最初の名簿、名簿なしで承認した人の追加)。変える必要が無ければ何もしない。登録したら true。
     */
    suspend fun publishIfNeeded(): AdminResult<Boolean> {
        val server = when (val r = api.status()) {
            is ApiResult.Ok -> r.value.members
            is ApiResult.Failure -> return adminErr(r.error.toAdmin())
        }
        repeat(2) {
            val roster = when (val r = next(server)) {
                is AdminResult.Ok -> r.value
                is AdminResult.Err -> return r
            }
            val current = db.roster()
            val same = current.members.size == roster.members.size && roster.members.all { m ->
                current.members.any { it.memberId == m.memberId && it.status == m.status.wire }
            }
            if (same) return AdminResult.Ok(false)
            when (val r = api.putRoster(roster)) {
                is ApiResult.Ok -> {
                    saveAccepted(roster)
                    return AdminResult.Ok(true)
                }
                is ApiResult.Failure -> if (!r.error.isRosterConflict()) return adminErr(r.error.toAdmin())
            }
        }
        return adminErr(AdminError.RosterUnavailable("version_conflict"))
    }
}

/** 409 `roster_version_conflict`(別の端末が先に名簿を進めた)。読み直してやり直す。 */
internal fun ApiError.isRosterConflict(): Boolean = this is ApiError.BadRequest && status == 409 && code == "roster_version_conflict"
