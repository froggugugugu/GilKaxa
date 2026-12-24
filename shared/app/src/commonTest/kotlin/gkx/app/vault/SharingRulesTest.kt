package gkx.app.vault

import gkx.crypto.Signer
import gkx.domain.KeyHierarchy
import gkx.domain.LoginItem
import gkx.domain.Roster
import gkx.domain.RosterMember
import gkx.domain.RosterRejectReason
import gkx.domain.RosterStatus
import gkx.storage.KeyWrapRecord
import gkx.storage.MemberRole
import gkx.storage.MembershipRecord
import gkx.storage.RosterMemberRecord
import gkx.storage.RosterRecord
import gkx.storage.VaultKind
import gkx.storage.VaultRecord
import gkx.sync.ApiClient
import gkx.sync.HttpResponseData
import gkx.sync.RosterRefresh
import gkx.sync.RosterSync
import gkx.sync.RosterVerifier
import gkx.sync.Transport
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** 共有の保管庫の受け入れ規則を端末の部品で確かめる(ADR-020: 名簿・包みの送り主・規約バージョン 2 への移行)。 */
@OptIn(ExperimentalEncodingApi::class)
class SharingRulesTest {
    private val keys = KeyHierarchy()
    private val vaultX = "11111111-2222-4333-8444-555555555555"

    private fun rosterOf(vararg devices: Device, disabled: Set<String> = emptySet()) = RosterRecord(
        2, ByteArray(64) { 6 },
        devices.map { RosterMemberRecord(it.memberId, it.personalKeys.publicKey.copyOf(), it.memberId.takeLast(2), if (it.memberId in disabled) "disabled" else "active") },
    )

    /** [on] の DB に、持ち主 [owner]・世代 [generation] の共有の保管庫を置く。 */
    private fun putVault(on: Device, owner: String?, generation: Long = 1) {
        on.db.putVault(VaultRecord(vaultX, VaultKind.Shared, ByteArray(0), 1, ownerMember = owner, keyGeneration = generation))
        on.db.putMembership(MembershipRecord(vaultX, on.memberId, MemberRole.Editor, generation))
    }

    @Test
    fun wrapIsOpenedOnlyByItsRecipientAndOnlyFromAnAcceptableSender() {
        val server = MockServer()
        val vk = keys.newVaultKey()
        val a = Device(M_A, server, vk)
        val b = Device(M_B, server, vk)
        val c = Device(M_BOB, server, vk)
        val shared = keys.newVaultKey()
        val forB = keys.wrapVaultKeyV2(shared, vaultX, 1, b.personalKeys.publicKey, a.personalKeys)

        // 宛先の B は開ける(送り主 A は名簿で有効・持ち主)。受け入れた送り主を記録する
        b.db.replaceRoster(rosterOf(a, b, c))
        putVault(b, owner = M_A)
        b.db.putKeyWrap(KeyWrapRecord(vaultX, M_B, 1, forB, M_A))
        assertContentEquals(shared.bytes, assertNotNull(b.session.vaultKeyFor(b.db, vaultX)).bytes)
        assertEquals(M_A, b.db.acceptedWrapSender(vaultX, 1))

        // 追加していない C は、B 宛ての包みを手に入れても開けない
        c.db.replaceRoster(rosterOf(a, b, c))
        putVault(c, owner = M_A)
        c.db.putKeyWrap(KeyWrapRecord(vaultX, M_BOB, 1, forB, M_A))
        assertNull(c.session.vaultKeyFor(c.db, vaultX))
        assertNull(c.db.acceptedWrapSender(vaultX, 1), "開けなかった包みの送り主は記録しない")

        // 共有の保管庫では匿名の包み(送り主なし)を使わない(サーバーが自分で作った鍵を差し込める)
        c.db.putKeyWrap(KeyWrapRecord(vaultX, M_BOB, 1, keys.wrapVaultKey(shared, c.personalKeys.publicKey), null))
        assertNull(c.session.vaultKeyFor(c.db, vaultX))

        // 送り主が持ち主でない(メンバーの B が C 宛てに包んだ)→ 使わない
        c.db.putKeyWrap(KeyWrapRecord(vaultX, M_BOB, 1, keys.wrapVaultKeyV2(shared, vaultX, 1, c.personalKeys.publicKey, b.personalKeys), M_B))
        assertNull(c.session.vaultKeyFor(c.db, vaultX))

        // 送り主が名簿に居ない → 使わない
        val forC = keys.wrapVaultKeyV2(shared, vaultX, 1, c.personalKeys.publicKey, a.personalKeys)
        c.db.putKeyWrap(KeyWrapRecord(vaultX, M_BOB, 1, forC, M_A))
        c.db.replaceRoster(rosterOf(b, c))
        assertNull(c.session.vaultKeyFor(c.db, vaultX))
        // 名簿に居れば開ける
        c.db.replaceRoster(rosterOf(a, b, c))
        assertContentEquals(shared.bytes, assertNotNull(c.session.vaultKeyFor(c.db, vaultX)).bytes)
    }

    @Test
    fun acceptedGenerationKeepsItsSenderAndWrapsForAnotherVaultOrGenerationAreRejected() {
        val server = MockServer()
        val vk = keys.newVaultKey()
        val a = Device(M_A, server, vk)
        val b = Device(M_B, server, vk)
        val c = Device(M_BOB, server, vk)
        val shared = keys.newVaultKey()
        b.db.replaceRoster(rosterOf(a, b, c))
        putVault(b, owner = M_A)
        b.db.putKeyWrap(KeyWrapRecord(vaultX, M_B, 1, keys.wrapVaultKeyV2(shared, vaultX, 1, b.personalKeys.publicKey, a.personalKeys), M_A))
        assertNotNull(b.session.vaultKeyFor(b.db, vaultX))

        // 受け入れ済みの世代に、別の送り主(持ち主になった C)の包みが届いても使わない(鍵のすり替え)
        val other = keys.newVaultKey()
        b.db.putVault(VaultRecord(vaultX, VaultKind.Shared, ByteArray(0), 1, ownerMember = M_BOB, keyGeneration = 1))
        b.db.putKeyWrap(KeyWrapRecord(vaultX, M_B, 1, keys.wrapVaultKeyV2(other, vaultX, 1, b.personalKeys.publicKey, c.personalKeys), M_BOB))
        val reopened = b.restart(server)
        assertNull(reopened.session.vaultKeyFor(reopened.db, vaultX), "再起動の後も、受け入れた送り主だけ")

        // 送り主が後から無効になっても、受け入れ済みの世代は使い続ける。無効の人が今の世代を新しく包んでも受け入れない
        val d = Device(M_ADMIN, server, vk)
        d.db.replaceRoster(rosterOf(a, d))
        putVault(d, owner = M_A)
        d.db.putKeyWrap(KeyWrapRecord(vaultX, M_ADMIN, 1, keys.wrapVaultKeyV2(shared, vaultX, 1, d.personalKeys.publicKey, a.personalKeys), M_A))
        assertNotNull(d.session.vaultKeyFor(d.db, vaultX))
        d.db.replaceRoster(rosterOf(a, d, disabled = setOf(M_A)))
        val d2 = d.restart(server)
        assertContentEquals(shared.bytes, assertNotNull(d2.session.vaultKeyFor(d2.db, vaultX)).bytes)
        d2.db.putVault(VaultRecord(vaultX, VaultKind.Shared, ByteArray(0), 1, ownerMember = null, keyGeneration = 2))
        d2.db.putKeyWrap(KeyWrapRecord(vaultX, M_ADMIN, 2, keys.wrapVaultKeyV2(other, vaultX, 2, d2.personalKeys.publicKey, a.personalKeys), M_A))
        assertNull(d2.session.vaultKeyFor(d2.db, vaultX), "無効の人が今の世代を包んでも受け入れない")
        assertNotNull(d2.session.vaultKeyFor(d2.db, vaultX, 1), "過去の世代は読める")

        // 別の保管庫・別の世代のために作った包みを差し替えても開けない(包みの中の ID と世代を確かめる)
        val e = Device("00000000-0000-4000-9000-0000000000e0", server, vk)
        e.db.replaceRoster(rosterOf(a, e))
        putVault(e, owner = M_A, generation = 2)
        e.db.putKeyWrap(KeyWrapRecord(vaultX, e.memberId, 2, keys.wrapVaultKeyV2(shared, vaultX, 1, e.personalKeys.publicKey, a.personalKeys), M_A))
        assertNull(e.session.vaultKeyFor(e.db, vaultX))
        e.db.putKeyWrap(KeyWrapRecord(vaultX, e.memberId, 2, keys.wrapVaultKeyV2(shared, SHARED, 2, e.personalKeys.publicKey, a.personalKeys), M_A))
        assertNull(e.session.vaultKeyFor(e.db, vaultX))
        assertNull(e.db.acceptedWrapSender(vaultX, 2))
    }

    // ---- 名簿 ----

    private val adminSign = Signer.keyPairFromSeed(ByteArray(32) { 42 })

    private fun rosterJson(r: Roster): String = r.members.joinToString(",", "{\"version\":${r.version},\"members\":[", "],\"sig\":\"${Base64.encode(r.signature)}\"}") {
        "{\"member_id\":\"${it.memberId}\",\"personal_pk\":\"${Base64.encode(it.personalPk)}\",\"display_name\":\"${it.displayName}\",\"status\":\"${it.status.wire}\"}"
    }

    @Test
    fun rosterIsStoredOnlyWhenTheAdminSignatureServerIdAndVersionHold() {
        val server = MockServer()
        val d = Device(M_A, server, keys.newVaultKey(), seeded = false)
        var body: String? = null
        val transport = Transport { r ->
            if (r.pathAndQuery == "/v1/members") {
                body?.let { HttpResponseData(200, emptyMap(), it.encodeToByteArray()) }
                    ?: HttpResponseData(404, emptyMap(), "{\"error\":{\"code\":\"not_found\",\"message\":\"x\"}}".encodeToByteArray())
            } else server.send(r)
        }
        val api = ApiClient(transport, FakeSigner(M_A), CountingNonces(), d.clock)
        fun sync(serverId: String = TEST_SERVER_ID) = RosterSync(api, d.store, serverId, RosterVerifier { it.verify(serverId, adminSign.publicKey) })
        fun members(n: Int, status: RosterStatus = RosterStatus.ACTIVE) =
            listOf(M_A, M_B, M_BOB).take(n).map { RosterMember(it, ByteArray(32) { 9 }, "名前", status) }

        assertEquals(RosterRefresh.Missing, runSync { sync().refresh() })

        val v2 = Roster.sign(TEST_SERVER_ID, 2, members(2), adminSign.secretKey)
        body = rosterJson(v2)
        assertEquals(RosterRefresh.Accepted, runSync { sync().refresh() })
        assertEquals(2L to listOf(M_A, M_B), d.db.roster().version to d.db.roster().members.map { it.memberId })
        assertEquals(RosterRefresh.Unchanged, runSync { sync().refresh() })

        // 別の鍵の署名・本文の改ざん(公開鍵のすり替え)・別のサーバーの名簿は受け入れない。保存値は変わらない
        val forged = Roster.sign(TEST_SERVER_ID, 3, members(3), Signer.keyPairFromSeed(ByteArray(32) { 1 }).secretKey)
        body = rosterJson(forged)
        assertEquals(RosterRefresh.Rejected(RosterRejectReason.BAD_SIGNATURE), runSync { sync().refresh() })
        val v3 = Roster.sign(TEST_SERVER_ID, 3, members(3), adminSign.secretKey)
        val swapped = Roster(3, v3.members.map { if (it.memberId == M_B) RosterMember(M_B, ByteArray(32) { 8 }, it.displayName, it.status) else it }, v3.signature)
        body = rosterJson(swapped)
        assertEquals(RosterRefresh.Rejected(RosterRejectReason.BAD_SIGNATURE), runSync { sync().refresh() })
        body = rosterJson(Roster.sign("0123456789abcdef0123456789abcdef", 3, members(3), adminSign.secretKey))
        assertEquals(RosterRefresh.Rejected(RosterRejectReason.BAD_SIGNATURE), runSync { sync().refresh() })
        assertEquals(2, d.db.roster().version)

        // 版の逆行(古い名簿の再送 = 削除した人を戻す)・同じ版で中身が違う名簿は受け入れない
        body = rosterJson(v3)
        assertEquals(RosterRefresh.Accepted, runSync { sync().refresh() })
        body = rosterJson(v2)
        assertEquals(RosterRefresh.Rejected(RosterRejectReason.ROSTER_ROLLBACK), runSync { sync().refresh() })
        body = rosterJson(Roster.sign(TEST_SERVER_ID, 3, members(2), adminSign.secretKey))
        assertEquals(RosterRefresh.Rejected(RosterRejectReason.ROSTER_VERSION_REUSED), runSync { sync().refresh() })
        assertEquals(3, d.db.roster().members.size)

        // 形の違反(未知の状態)は読めない扱い
        body = rosterJson(v3).replace("\"active\"", "\"zombie\"")
        assertIs<RosterRefresh.Unavailable>(runSync { sync().refresh() })
    }

    // ---- 規約バージョン 2 への移行 ----

    @Test
    fun firstSyncAfterTheUpgradeRefetchesFromZeroExactlyOnce() {
        val server = MockServer()
        val vk = keys.newVaultKey()
        val a = Device(M_A, server, vk)
        val b = Device(M_B, server, vk)
        val id = a.repo.create(LoginItem("銀行", "haha", "s3cret"), SHARED)
        a.sync()
        b.sync()
        assertEquals(2, b.db.syncState().proto, "同期できたら、端末が話す規約バージョンを覚える")
        val cursor = b.db.syncState().cursor
        assertEquals(1, cursor)

        // 規約バージョン 1 のアプリで同期していた端末(M1 から上げた直後)を再現する
        b.db.resetSyncForProto(1)
        b.db.updateCursor(cursor, 1)
        server.requests.clear()
        b.sync()
        assertEquals(listOf("/v1/sync?since=0&limit=200"), server.requests.filter { it.pathAndQuery.startsWith("/v1/sync") }.map { it.pathAndQuery })
        assertEquals(2L to cursor, b.db.syncState().proto to b.db.syncState().cursor)
        assertEquals(1, b.repo.history(SHARED, id).size, "取り直しても版は増えない")

        server.requests.clear()
        b.sync()
        assertEquals(listOf("/v1/sync?since=$cursor&limit=200"), server.requests.filter { it.pathAndQuery.startsWith("/v1/sync") }.map { it.pathAndQuery })
    }
}
