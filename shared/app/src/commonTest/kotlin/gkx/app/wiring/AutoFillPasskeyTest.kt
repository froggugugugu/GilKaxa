package gkx.app.wiring

import gkx.app.onboarding.KitSaveMethod
import gkx.app.onboarding.OnboardingResult
import gkx.app.onboarding.OnboardingState
import gkx.app.onboarding.TOKEN
import gkx.app.onboarding.inviteQr
import gkx.app.onboarding.runSync
import gkx.app.passkey.PasskeyAuthenticator
import gkx.app.vault.TestDirs
import gkx.crypto.Hashes
import gkx.crypto.P256
import gkx.domain.PasskeyItem
import gkx.sync.SyncStatus
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 拡張のパスキーの登録と利用を、本体と同じ置き場で通す(T119。FR-017、ADR-018 (f)、ADR-019)。
 * 拡張は端末の DB に書かず、受け渡し領域に置く。本体は解錠の直後と前面への復帰で取り込む。
 */
class AutoFillPasskeyTest {
    private val password = "correct horse battery staple"
    private val rp = "example.com"
    private val handle = byteArrayOf(9, 8, 7, 6)
    private val hash = Hashes.sha256("challenge".encodeToByteArray())

    private fun onboard(setup: AppSetup, server: WiringServer): UnlockedVault {
        server.auth.invites[TOKEN] = "admin"
        val flow = setup.onboarding
        assertIs<OnboardingResult.Ok<Unit>>(runSync { flow.scanInvite(inviteQr("admin", token = TOKEN, sid = WIRING_SID, ak = null)) })
        assertIs<OnboardingResult.Ok<Unit>>(runSync { flow.submitPassword("母", "iPhone", password) })
        val kit = (flow.state as OnboardingState.SavingKit).save.kit
        flow.markKitSaved(KitSaveMethod.PRINTED)
        flow.confirmKit(kit.secretKeyDisplay, kit.recoveryCodeDisplay)
        assertTrue(flow.next())
        return assertIs<AppResult.Ok<UnlockedVault>>(setup.finishOnboarding(enableBiometrics = true)).value
    }

    private fun openExtension(dir: String, bio: FakeBiometrics): Pair<AutoFillReader, AutoFillSession> {
        val reader = assertIs<AutoFillOpenResult.Ready>(AutoFillReader.open(dir)).reader
        val secrets = assertNotNull(runSync { bio.load(reader.memberId) })
        return reader to assertNotNull(reader.unlock(secrets.personalSecretKey))
    }

    /** attestationObject(`fmt: none`)から authenticatorData を取り出す(クレデンシャル ID が 32 バイトの形)。 */
    private fun authDataOf(attestationObject: ByteArray): ByteArray {
        assertEquals(0x58, attestationObject[28].toInt() and 0xff)
        return attestationObject.copyOfRange(30, attestationObject.size).also { assertEquals(it.size, attestationObject[29].toInt() and 0xff) }
    }

    private fun publicKeyOf(authData: ByteArray): ByteArray {
        val cose = authData.copyOfRange(authData.size - 77, authData.size)
        return byteArrayOf(4) + cose.copyOfRange(10, 42) + cose.copyOfRange(45, 77)
    }

    private fun register(session: AutoFillSession, user: String = "alice", excluded: List<ByteArray> = emptyList()) =
        assertIs<PasskeyRegistrationOutcome.Registered>(session.registerPasskey(rp, user, handle, excluded)).result

    @Test
    fun registerThenUseBeforeAndAfterTheAppImports() {
        val dir = TestDirs.newTempDir()
        val server = WiringServer()
        val bio = FakeBiometrics()
        val deviceKeys = InMemoryDeviceKeyVault()
        var rt = testFactory(dir, server, deviceKeys, biometrics = bio).launch()
        val first = onboard(assertIs<AppState.NotEnrolled>(rt.currentState).setup, server)
        assertIs<SyncStatus.Idle>(runSync { first.syncNow() }.status)
        first.lock()
        rt.close()

        // ---- 拡張: 登録(生体で開いた後)----
        var (reader, session) = openExtension(dir, bio)
        assertTrue(session.passkeyCandidates(rp, emptyList()).isEmpty())
        val r = register(session)
        assertEquals("PasskeyRegistrationResult(${r.recordId})", r.toString())
        assertEquals(PasskeyAuthenticator.CREDENTIAL_ID_SIZE, r.credentialId.size)
        // 登録応答: サイト・flags・回数 0・AAGUID・クレデンシャル ID・公開鍵
        val authData = authDataOf(r.attestationObject)
        assertContentEquals(Hashes.sha256(rp.encodeToByteArray()), authData.copyOf(32))
        assertEquals(PasskeyAuthenticator.FLAGS_REGISTRATION, authData[32].toInt() and 0xff)
        assertContentEquals(ByteArray(4), authData.copyOfRange(33, 37))
        assertContentEquals(PasskeyAuthenticator.AAGUID, authData.copyOfRange(37, 53))
        assertContentEquals(r.credentialId, authData.copyOfRange(55, 87))
        val publicKey = publicKeyOf(authData)
        // 受け渡し領域に 1 件。端末の DB には書いていない(保管庫の一覧に無い)
        assertEquals(1, passkeyInboxAt(dir).scan().entries.size)
        assertTrue(session.candidates(emptyList()).isEmpty())

        // ---- 拡張: 登録の直後(本体がまだ取り込んでいない)に利用できる ----
        val c = session.passkeyCandidates(rp, emptyList()).single()
        assertEquals(r.recordId, c.recordId)
        assertEquals(rp, c.name)
        assertEquals("alice", c.username)
        assertEquals(rp, c.relyingParty)
        assertEquals("PasskeyCandidate(${r.recordId})", c.toString())
        val a = assertNotNull(session.passkeyAssertion(r.recordId, rp, hash))
        assertContentEquals(Hashes.sha256(rp.encodeToByteArray()) + byteArrayOf(PasskeyAuthenticator.FLAGS_ASSERTION.toByte(), 0, 0, 0, 0), a.authenticatorData)
        assertTrue(P256.verify(publicKey, a.authenticatorData + hash, a.signature), "登録した公開鍵で検証できる")
        assertContentEquals(handle, a.userHandle)
        assertContentEquals(r.credentialId, a.credentialId)
        assertEquals("PasskeyAssertionResult(<redacted>)", a.toString())

        // サイトの照合は RP ID の完全一致だけ(下位ドメイン・上位ドメイン・大文字・URL の形は別のサイト)
        for (other in listOf("login.example.com", "com", "example.co", "EXAMPLE.COM", "https://example.com", "")) {
            assertTrue(session.passkeyCandidates(other, emptyList()).isEmpty(), other)
            assertNull(session.passkeyAssertion(r.recordId, other, hash), other)
        }
        // 許可の一覧で絞る
        assertEquals(1, session.passkeyCandidates(rp, listOf(ByteArray(32), r.credentialId)).size)
        assertTrue(session.passkeyCandidates(rp, listOf(ByteArray(32))).isEmpty())
        // 形の違う識別子・無いアイテム・長さの違うハッシュ
        for (bad in listOf("", "x", r.recordId + "/x", r.recordId.dropLast(1) + (if (r.recordId.endsWith("0")) "1" else "0"))) assertNull(session.passkeyAssertion(bad, rp, hash), bad)
        assertNull(session.passkeyAssertion(r.recordId, rp, ByteArray(31)))

        // ---- 拡張: 除外の一覧に当たれば作らない。当たらなければ 2 件目を作る ----
        assertEquals(PasskeyRegistrationOutcome.Excluded, session.registerPasskey(rp, "alice", handle, listOf(ByteArray(8), r.credentialId)))
        assertEquals(1, passkeyInboxAt(dir).scan().entries.size)
        val r2 = register(session, user = "bob", excluded = listOf(ByteArray(8)))
        assertFalse(r2.credentialId.contentEquals(r.credentialId))
        assertEquals(listOf("alice", "bob"), session.passkeyCandidates(rp, emptyList()).map { it.username })
        // 規則に合わない入力は作らない(空のユーザーハンドル・空のサイト)
        assertEquals(PasskeyRegistrationOutcome.Failed, session.registerPasskey(rp, "x", ByteArray(0), emptyList()))
        assertEquals(PasskeyRegistrationOutcome.Failed, session.registerPasskey("", "x", handle, emptyList()))
        assertEquals(2, passkeyInboxAt(dir).scan().entries.size)

        // 閉じたら何も返さず、作らない
        session.close()
        assertTrue(session.passkeyCandidates(rp, emptyList()).isEmpty())
        assertNull(session.passkeyAssertion(r.recordId, rp, hash))
        assertEquals(PasskeyRegistrationOutcome.Unavailable, session.registerPasskey(rp, "x", handle, emptyList()))
        assertEquals(2, passkeyInboxAt(dir).scan().entries.size)
        reader.close()

        // ---- 本体: 解錠すると取り込まれ、同じ識別子のアイテムになる ----
        rt = testFactory(dir, server, deviceKeys, biometrics = bio).launch()
        val state = rt.currentState
        val vault = when (state) {
            is AppState.Locked -> assertIs<AppResult.Ok<UnlockedVault>>(runSync { state.gate.unlockWithBiometrics() }).value
            else -> error("解錠できる状態でない: $state")
        }
        assertTrue(passkeyInboxAt(dir).scan().entries.isEmpty(), "取り込んだファイルは消える")
        val passkeys = vault.listItems().filter { it.content is PasskeyItem }
        assertEquals(2, passkeys.size)
        assertTrue(passkeys.all { it.isPending }, "送信待ち")
        val identities = vault.passkeyIdentities()
        assertEquals(listOf(r.recordId, r2.recordId).sorted(), identities.map { it.recordId })
        assertContentEquals(r.credentialId, identities.single { it.recordId == r.recordId }.credentialId)
        val stored = passkeys.single { AutoFillIdentity.recordId(it.vaultId, it.itemId) == r.recordId }.content as PasskeyItem
        assertEquals(rp, stored.name)
        assertEquals(rp, stored.relyingParty)
        assertEquals("alice", stored.username)
        assertContentEquals(handle, stored.userHandle)
        assertContentEquals(publicKey, P256.publicKey(stored.privateKey), "登録応答の公開鍵と対の鍵が保管庫に入る")
        assertEquals(PendingPasskeyImportOk(0, 0), vault.importPendingPasskeys().let { PendingPasskeyImportOk.of(it) })

        // ---- 本体が解錠中に、拡張でもう 1 件作る → 前面への復帰で取り込まれる ----
        val (reader2, session2) = openExtension(dir, bio)
        // 取り込みの後も、同じ識別子で利用できる(保管庫の側から読む。候補は 2 件のまま)
        assertEquals(2, session2.passkeyCandidates(rp, emptyList()).size)
        val a2 = assertNotNull(session2.passkeyAssertion(r.recordId, rp, hash))
        assertTrue(P256.verify(publicKey, a2.authenticatorData + hash, a2.signature))
        val r3 = register(session2, user = "carol")
        session2.close()
        reader2.close()
        assertEquals(2, vault.listItems().count { it.content is PasskeyItem })
        rt.onForeground()
        assertEquals(3, vault.listItems().count { it.content is PasskeyItem })
        assertTrue(vault.passkeyIdentities().any { it.recordId == r3.recordId })
        assertTrue(passkeyInboxAt(dir).scan().entries.isEmpty())
        vault.lock()
        rt.close()
    }

    /** 比べやすい形(件数だけ)。 */
    private data class PendingPasskeyImportOk(val imported: Int, val remaining: Int) {
        companion object {
            fun of(r: AppResult<gkx.app.vault.PendingPasskeyImport>) = assertIs<AppResult.Ok<gkx.app.vault.PendingPasskeyImport>>(r).value.let { PendingPasskeyImportOk(it.imported, it.remaining) }
        }
    }
}
