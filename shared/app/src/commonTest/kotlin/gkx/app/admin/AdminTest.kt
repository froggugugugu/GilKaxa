package gkx.app.admin

import gkx.app.vault.M_ADMIN
import gkx.app.vault.M_BOB
import gkx.app.common.Percent
import gkx.app.onboarding.InviteQrError
import gkx.app.onboarding.InviteQrParser
import gkx.app.onboarding.InviteQrResult
import gkx.app.onboarding.InviteRole
import gkx.app.vault.Device
import gkx.app.vault.ItemReadFailure
import gkx.app.vault.MockServer
import gkx.app.vault.runSync
import gkx.crypto.Signer
import gkx.domain.KeyHierarchy
import gkx.domain.LoginItem
import gkx.domain.MemberRole
import gkx.domain.SecureNoteItem
import gkx.storage.KeyWrapRecord
import gkx.storage.MemberRole as StoredRole
import gkx.storage.MembershipRecord
import gkx.storage.VaultKind
import gkx.storage.VaultRecord
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalEncodingApi::class)
class AdminTest {
    private fun member(srv: FakeAdminServer, role: MemberRole = MemberRole.ADMIN, dev: String = ADMIN_DEV, seed: ByteArray? = ADMIN_SEED) =
        MemberAdmin(srv.api(dev), role, seed, TEST_SERVER)

    private fun devices(srv: FakeAdminServer, role: MemberRole = MemberRole.ADMIN, dev: String = ADMIN_DEV) = DeviceAdmin(srv.api(dev), role)

    // ---- 管理者のみ ----

    @Test
    fun nonAdminIsRefusedOnTheClientWithoutAnyRequest() = runSync {
        val srv = FakeAdminServer()
        val m = member(srv, MemberRole.MEMBER, CAROL_DEV)
        val d = devices(srv, MemberRole.MEMBER, CAROL_DEV)
        assertEquals(AdminError.NotAdmin, m.inviteMember().err())
        assertEquals(AdminError.NotAdmin, m.pendingMembers().err())
        assertEquals(AdminError.NotAdmin, m.approve(BOB_ID, REFERENCE_BOB_FINGERPRINT).err())
        assertEquals(AdminError.NotAdmin, d.devices().err())
        assertEquals(AdminError.NotAdmin, d.revoke(BOB_DEV).err())
        assertEquals(0, srv.requests.size, "クライアント側で止まり、サーバーへは出ない")
    }

    @Test
    fun serverForbidsEvenWhenTheClientCheckIsBypassed() = runSync {
        val srv = FakeAdminServer()
        // クライアント側の判定を迂回(role を偽る)しても、サーバーの 403 を NotAdmin にする
        val m = member(srv, MemberRole.ADMIN, CAROL_DEV)
        val d = devices(srv, MemberRole.ADMIN, CAROL_DEV)
        assertEquals(AdminError.NotAdmin, m.inviteMember().err())
        assertEquals(AdminError.NotAdmin, m.approve(BOB_ID, REFERENCE_BOB_FINGERPRINT).err())
        assertEquals(AdminError.NotAdmin, d.revoke(BOB_DEV).err())
        assertEquals("pending", srv.members[BOB_ID]!!.status)
        assertEquals("active", srv.devices[BOB_DEV]!!.status)
    }

    @Test
    fun adminWithoutSignKeyCannotInviteOrApprove() = runSync {
        val srv = FakeAdminServer()
        val m = member(srv, seed = null)
        assertEquals(AdminError.AdminKeyUnavailable, m.inviteMember().err())
        assertEquals(AdminError.AdminKeyUnavailable, m.approve(BOB_ID, REFERENCE_BOB_FINGERPRINT).err())
    }

    // ---- 招待 QR ----

    @Test
    fun inviteQrIsReadByParserWithAdminKeyAndToken() = runSync {
        val srv = FakeAdminServer()
        val inv = member(srv).inviteMember(3600).ok()
        val parsed = assertIs<InviteQrResult.Ok>(InviteQrParser.parse(inv.qr)).qr
        assertEquals(InviteRole.MEMBER, parsed.role)
        assertEquals(TEST_SERVER.serverUrl, parsed.serverUrl)
        assertEquals(TEST_SERVER.fingerprint, parsed.fingerprint)
        assertEquals("srv-1", parsed.serverId)
        assertEquals("tok_abcdefghijklmnopqrstuvwxyz0123456789ABC-1", parsed.token)
        assertEquals(ADMIN_SIGN_PK_B64, Base64.encode(assertNotNull(parsed.adminSignPk)), "ak = 管理者の署名公開鍵(外部参照値)")
        assertTrue(inv.qr.startsWith("gkx://invite?v=1&"))
        assertTrue(inv.qr.contains("&r=member&ak="))
        assertEquals("{\"expires_in\":3600}", srv.requests.single().body.decodeToString())
    }

    @Test
    fun parserRejectsTamperedOrMissingAdminKey() = runSync {
        val qr = member(FakeAdminServer()).inviteMember().ok().qr
        val akStart = qr.indexOf("&ak=") + 4
        fun reason(s: String) = assertIs<InviteQrResult.Invalid>(InviteQrParser.parse(s)).reason
        assertEquals(InviteQrError.MISSING_ADMIN_KEY, reason(qr.substring(0, akStart - 4)), "ak を削る")
        assertEquals(InviteQrError.INVALID_ADMIN_KEY, reason(qr.dropLast(6)), "ak を途中で切る")
        assertEquals(InviteQrError.INVALID_ADMIN_KEY, reason(qr + "AAAA"), "ak を伸ばす(33 バイト以上)")
        assertEquals(InviteQrError.INVALID_ADMIN_KEY, reason(qr.substring(0, akStart) + "!!!!" + qr.substring(akStart + 4)), "Base64 にない文字")
        assertEquals(InviteQrError.MALFORMED, reason(qr + "&ak=" + "AAAA"), "ak の重複")
        assertEquals(InviteQrError.INVALID_ROLE, reason(qr.replace("r=member", "r=owner")))
    }

    @Test
    fun aValidLengthSubstitutedAdminKeyParsesButDiffersFromTheTrustRoot() = runSync {
        // ak の真正性は QR を対面で渡す経路が担う(A.5)。パーサーは形式しか見ないので、同じ長さの別の鍵は読める。
        // 署名の検証側(ApprovalMessage.verify)が元の鍵でしか通らないことを確かめる。
        val qr = member(FakeAdminServer()).inviteMember().ok().qr
        val fake = Signer.keyPairFromSeed(ByteArray(32) { 99.toByte() }).publicKey
        val tampered = qr.substring(0, qr.indexOf("&ak=") + 4) + Percent.encode(Base64.encode(fake))
        val parsed = assertIs<InviteQrResult.Ok>(InviteQrParser.parse(tampered)).qr
        assertFalse(parsed.adminSignPk!!.contentEquals(Base64.decode(ADMIN_SIGN_PK_B64)))
        val sig = Base64.decode(REFERENCE_APPROVAL_SIG_B64)
        assertTrue(ApprovalMessage.verify(sig, BOB_ID, BOB_PK, Base64.decode(ADMIN_SIGN_PK_B64)))
        assertFalse(ApprovalMessage.verify(sig, BOB_ID, BOB_PK, parsed.adminSignPk!!), "すり替えた ak では承認が検証できない")
    }

    // ---- 指紋 ----

    @Test
    fun fingerprintWordsMatchExternalReference() {
        assertEquals(REFERENCE_BOB_FINGERPRINT, PublicKeyFingerprint.display(BOB_ID, BOB_PK))
        assertEquals(PublicKeyFingerprint.WORD_COUNT, PublicKeyFingerprint.words(BOB_ID, BOB_PK).size)
        assertTrue(PublicKeyFingerprint.matches(BOB_ID, BOB_PK, "  GOB tel   fep pak wep hin fus fek win bot "))
        assertFalse(PublicKeyFingerprint.matches(BOB_ID, BOB_PK, "gob tel fep pak wep hin fus fek win bota"))
        assertFalse(PublicKeyFingerprint.matches(BOB_ID, BOB_PK, "gob tel fep pak wep hin fus fek win"))
        // 公開鍵 1 ビットの違い・member_id の違いで変わる
        val flipped = BOB_PK.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        assertNotEquals(REFERENCE_BOB_FINGERPRINT, PublicKeyFingerprint.display(BOB_ID, flipped))
        assertNotEquals(REFERENCE_BOB_FINGERPRINT, PublicKeyFingerprint.display(CAROL_ID, BOB_PK))
    }

    @Test
    fun wordTableHas256DistinctWords() {
        assertEquals(256, PublicKeyFingerprint.WORDS.size)
        assertEquals(256, PublicKeyFingerprint.WORDS.toSet().size)
    }

    // ---- 承認 ----

    @Test
    fun membersListsEveryMemberIncludingThoseWithoutDevices() = runSync {
        val srv = FakeAdminServer()
        val dave = "dddddddd-dddd-4ddd-8ddd-dddddddddddd"
        srv.members[dave] = SrvMember(dave, "デイブ", "member", ByteArray(32) { 4 }, "active", ByteArray(64) { 6 }) // 端末 0 台
        val list = member(srv).members().ok()
        assertEquals(listOf(ADMIN_ID, BOB_ID, CAROL_ID, dave), list.map { it.id })
        assertEquals(listOf(MemberState.ACTIVE, MemberState.PENDING, MemberState.ACTIVE, MemberState.ACTIVE), list.map { it.state })
        assertEquals("デイブ", list.last().displayName)
        assertTrue(srv.devices.values.none { it.memberId == dave })
        // 管理者以外はクライアント側で断る(要求を送らない)
        val before = srv.requests.size
        assertEquals(AdminError.NotAdmin, member(srv, role = MemberRole.MEMBER, dev = CAROL_DEV, seed = null).members().err())
        assertEquals(before, srv.requests.size)
    }

    @Test
    fun pendingListShowsOnlyPendingMembersWithFingerprint() = runSync {
        val list = member(FakeAdminServer()).pendingMembers().ok()
        assertEquals(listOf(BOB_ID), list.map { it.member.id })
        assertEquals(REFERENCE_BOB_FINGERPRINT, list.single().fingerprintWords.joinToString(" "))
    }

    @Test
    fun approvalSignatureMatchesReferenceAndVerifiesAgainstAdminKey() = runSync {
        val srv = FakeAdminServer()
        val approved = member(srv).approve(BOB_ID, REFERENCE_BOB_FINGERPRINT).ok()
        assertEquals(MemberState.ACTIVE, approved.state)
        val sig = assertNotNull(srv.members[BOB_ID]!!.sig)
        assertEquals(REFERENCE_APPROVAL_SIG_B64, Base64.encode(sig), "OpenSSL の Ed25519 で作った参照署名と一致(Ed25519 は決定論)")
        assertContentEquals(
            "GKX-APPROVE-v1\n$BOB_ID\n".encodeToByteArray() + BOB_PK,
            ApprovalMessage.build(BOB_ID, BOB_PK),
        )
        val adminPk = Base64.decode(ADMIN_SIGN_PK_B64)
        assertTrue(ApprovalMessage.verify(sig, BOB_ID, BOB_PK, adminPk))
        assertFalse(ApprovalMessage.verify(sig, CAROL_ID, BOB_PK, adminPk), "別のメンバー ID には使えない")
        assertFalse(ApprovalMessage.verify(sig, BOB_ID, ByteArray(32) { 1 }, adminPk), "別の公開鍵には使えない")
        assertFalse(ApprovalMessage.verify(sig.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }, BOB_ID, BOB_PK, adminPk))
    }

    @Test
    fun approvalIsRefusedWhenFingerprintDiffersOrKeyWasSwapped() = runSync {
        val srv = FakeAdminServer()
        val m = member(srv)
        assertEquals(AdminError.FingerprintMismatch, m.approve(BOB_ID, "gob tel fep pak wep hin fus fek win bak").err())
        // 管理者が表示を確認したあとにサーバーが公開鍵を差し替えた
        val shown = PublicKeyFingerprint.display(BOB_ID, BOB_PK)
        srv.members[BOB_ID] = SrvMember(BOB_ID, "ボブ", "member", ByteArray(32) { 42 }, "pending")
        assertEquals(AdminError.FingerprintMismatch, m.approve(BOB_ID, shown).err())
        assertNull(srv.members[BOB_ID]!!.sig)
        assertEquals(0, srv.requests.count { it.pathAndQuery.endsWith("/approve") }, "署名も送信もしない")
    }

    @Test
    fun approvalRejectsUnknownOrAlreadyApprovedMember() = runSync {
        val srv = FakeAdminServer()
        val m = member(srv)
        assertEquals(AdminError.NotFound, m.approve("99999999-9999-4999-8999-999999999999", "x").err())
        assertEquals(AdminError.NotPending, m.approve(CAROL_ID, PublicKeyFingerprint.display(CAROL_ID, srv.members[CAROL_ID]!!.pk)).err())
    }

    // ---- 端末の無効化 ----

    @Test
    fun deviceListJoinsMemberNames() = runSync {
        val list = devices(FakeAdminServer()).devices().ok()
        assertEquals(3, list.size)
        assertEquals("ボブ", list.first { it.device.id == BOB_DEV }.memberDisplayName)
    }

    @Test
    fun revokeReturnsGuidanceWithPromptAndNotErasableNotice() = runSync {
        val srv = FakeAdminServer()
        val g = devices(srv).revoke(CAROL_DEV).ok()
        assertEquals("revoked", srv.devices[CAROL_DEV]!!.status)
        assertEquals(CAROL_ID, g.memberId)
        assertEquals("キャロル", g.memberDisplayName)
        assertFalse(g.device.active)
        assertTrue(g.passwordChangePrompt.contains("キャロルさん") && g.passwordChangePrompt.contains("パスワード変更を促す一覧"))
        assertTrue(g.dataNotErasableNotice.contains("端末の中にある暗号化されたデータは消せません"))
    }

    @Test
    fun revokingOwnLastActiveDeviceIsRefusedWithLastActiveDevice() = runSync {
        val srv = FakeAdminServer()
        assertEquals(AdminError.LastActiveDevice, devices(srv).revoke(ADMIN_DEV).err())
        assertEquals("active", srv.devices[ADMIN_DEV]!!.status)
        // 2 台目があれば自分の端末を無効化できる
        srv.devices["dddddddd-0000-4000-8000-0000000000a2"] = SrvDevice("dddddddd-0000-4000-8000-0000000000a2", ADMIN_ID, "管理者の Mac")
        devices(srv).revoke(ADMIN_DEV).ok()
        assertEquals("revoked", srv.devices[ADMIN_DEV]!!.status)
    }

    @Test
    fun revokeUnknownDeviceIsNotFoundAndSendsNoRevoke() = runSync {
        val srv = FakeAdminServer()
        assertEquals(AdminError.NotFound, devices(srv).revoke("dddddddd-0000-4000-8000-0000000000ff").err())
        assertEquals(0, srv.requests.count { it.pathAndQuery.endsWith("/revoke") })
    }

    // ---- 状態(直近の復旧) ----

    @Test
    fun statusUsesRecentRecoveryWhenPresentAndToleratesAbsence() = runSync {
        val srv = FakeAdminServer()
        assertNull(srv.api(ADMIN_DEV).status().let { (it as gkx.sync.ApiResult.Ok).value.lastRecovery })
        srv.lastRecoveryJson = "{\"ts\":1700000500,\"member_id\":\"$BOB_ID\"}"
        val st = (srv.api(ADMIN_DEV).status() as gkx.sync.ApiResult.Ok).value
        assertEquals(1700000500L, st.lastRecovery!!.ts)
        assertEquals(BOB_ID, st.lastRecovery!!.memberId)
        assertNull(st.lastRecovery!!.deviceId)
        assertEquals(true, st.lastBackup!!.ok)
    }

    @Test
    fun recentRecoveriesResolveNamesAndAreEmptyWithoutRecovery() = runSync {
        val srv = FakeAdminServer()
        assertTrue(member(srv).recentRecoveries().ok().isEmpty())
        srv.lastRecoveryJson = "{\"ts\":1700000500,\"member_id\":\"$BOB_ID\",\"device_id\":\"$BOB_DEV\"}"
        val r = member(srv).recentRecoveries().ok().single()
        assertEquals(1700000500L, r.at)
        assertEquals("ボブ", r.memberDisplayName)
        assertEquals(BOB_ID, r.memberId)
        assertEquals(srv.devices[BOB_DEV]!!.name, r.deviceName)
        // 一覧に無いメンバー・端末は名前を null にする(消えた端末でも記録は見せる)
        srv.lastRecoveryJson = "{\"ts\":1700000600,\"member_id\":\"99999999-9999-4999-8999-999999999999\"}"
        val unknown = member(srv).recentRecoveries().ok().single()
        assertNull(unknown.memberDisplayName)
        assertNull(unknown.deviceName)
        // 管理者以外はクライアント側で断る
        assertEquals(AdminError.NotAdmin, member(srv, role = MemberRole.MEMBER, dev = CAROL_DEV, seed = null).recentRecoveries().err())
    }

    // ---- パスワード変更を促す一覧(本人の端末) / 管理者は他人の個人保管庫を復号できない ----

    @Test
    fun passwordReviewListsOnlyOwnPersonalLoginsWithoutPasswords() {
        val server = MockServer()
        val vk = KeyHierarchy().newVaultKey()
        val bob = Device(M_BOB, server, vk)
        bob.repo.create(LoginItem("銀行", "bob", "secret-1", url = "https://bank.example"))
        bob.repo.create(SecureNoteItem("暗証", "1234"))
        bob.repo.create(LoginItem("共有 Netflix", "family", "secret-2"), gkx.app.vault.SHARED)
        val review = gkx.app.vault.PasswordChangeReview.forPersonalVault(bob.repo)
        assertEquals(listOf("銀行"), review.map { it.name })
        assertEquals("bob", review.single().username)
        assertFalse(review.single().toString().contains("secret"))
    }

    @Test
    fun adminCannotDecryptAnotherMembersPersonalVault() {
        val server = MockServer()
        val vk = KeyHierarchy().newVaultKey()
        val bob = Device(M_BOB, server, vk)
        val admin = Device(M_ADMIN, server, vk)
        val itemId = bob.repo.create(LoginItem("銀行", "bob", "secret-1"))
        val pv = bob.personalVault
        assertNotEquals(pv, admin.personalVault)
        val bobWrap = bob.db.listKeyWraps(pv, M_BOB).single()
        val record = bob.db.itemHistory(pv, itemId).single()
        assertEquals("secret-1", (bob.repo.get(pv, itemId)!!.content as LoginItem).password, "本人は開ける")

        // 鍵の包み(Bob の公開鍵宛て)・メンバーシップ・暗号文が管理者の端末に届いたと最悪の場合を仮定する
        admin.db.putVault(VaultRecord(pv, VaultKind.Personal, ByteArray(0), 1))
        admin.db.putMembership(MembershipRecord(pv, M_ADMIN, StoredRole.Editor, 1))
        admin.db.putKeyWrap(KeyWrapRecord(pv, M_ADMIN, 1, bobWrap.wrappedVk))
        admin.db.putItemVersion(gkx.storage.ItemVersionRecord(record.vaultId, record.itemId, record.version, 3, record.blob, record.deleted, record.authorMember, record.createdAt)) // サーバーから受け取った体(確定版)

        assertNull(admin.session.vaultKey(pv, admin.db.listKeyWraps(pv, M_ADMIN)), "管理者のセッションでは鍵の包みが開かない")
        val view = assertNotNull(admin.repo.get(pv, itemId))
        assertNull(view.content)
        assertEquals(ItemReadFailure.NO_VAULT_KEY, view.failure)
        assertTrue(admin.repo.list(pv).all { it.content == null })
    }
}
