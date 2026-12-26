package gkx.app.wiring

import gkx.app.onboarding.KitSaveMethod
import gkx.app.onboarding.OnboardingResult
import gkx.app.onboarding.OnboardingState
import gkx.app.onboarding.TOKEN
import gkx.app.onboarding.inviteQr
import gkx.app.onboarding.runSync
import gkx.app.passkey.MemoryInboxFiles
import gkx.app.passkey.PasskeyAuthenticator
import gkx.app.passkey.PasskeyInbox
import gkx.app.passkey.PasskeyInboxFiles
import gkx.app.passkey.newTestPasskey
import gkx.app.vault.Device
import gkx.app.vault.M_A
import gkx.app.vault.MockServer
import gkx.app.vault.PasskeyHandoff
import gkx.app.vault.SHARED
import gkx.app.vault.vaultKeyFrom
import gkx.domain.KeyHierarchy
import gkx.app.vault.TestDirs
import gkx.crypto.Hashes
import gkx.crypto.P256
import gkx.domain.PasskeyItem
import gkx.storage.LocalDb
import gkx.storage.createSqlDriver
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
        assertEquals(2, passkeyInboxAt(dir).scan().entries.size, "取り込んだファイルは、サーバーに届くまで置いておく")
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
        assertEquals(3, passkeyInboxAt(dir).scan().entries.size, "未送信のあいだは置いておく")

        // ---- サーバーに届いたら、次の取り込み(前面への復帰)でファイルが消える。アイテムと候補はそのまま ----
        assertIs<SyncStatus.Idle>(runSync { vault.syncNow() }.status)
        assertTrue(vault.listItems().filter { it.content is PasskeyItem }.none { it.isPending })
        assertEquals(3, passkeyInboxAt(dir).scan().entries.size, "消すのは取り込みの回")
        rt.onForeground()
        assertTrue(passkeyInboxAt(dir).scan().entries.isEmpty(), "届いた分のファイルは消える")
        assertEquals(3, vault.passkeyIdentities().size)
        assertFalse(vault.passkeyImportStatus.needsAttention)
        vault.lock()
        rt.close()
        val (reader3, session3) = openExtension(dir, bio)
        assertEquals(3, session3.passkeyCandidates(rp, emptyList()).size, "拡張は保管庫の側から読める")
        session3.close()
        reader3.close()
    }

    // ---- 性質ごとの確認(落ちたときに、どの性質が壊れたかが名前で分かるようにする) ----

    /** 導入を終えて本体を閉じた置き場と、拡張・本体の開き直し。[synced] が false なら個人保管庫が端末にまだ無い。 */
    private inner class Fixture(synced: Boolean = true) {
        val dir = TestDirs.newTempDir()
        val server = WiringServer()
        val bio = FakeBiometrics()
        val deviceKeys = InMemoryDeviceKeyVault()

        init {
            val rt = testFactory(dir, server, deviceKeys, biometrics = bio).launch()
            val vault = onboard(assertIs<AppState.NotEnrolled>(rt.currentState).setup, server)
            if (synced) assertIs<SyncStatus.Idle>(runSync { vault.syncNow() }.status)
            vault.lock()
            rt.close()
        }

        fun <T> extension(block: (AutoFillSession) -> T): T {
            val (reader, session) = openExtension(dir, bio)
            try {
                return block(session)
            } finally {
                session.close()
                reader.close()
            }
        }

        /** 本体を開いて解錠し(受け渡し領域が取り込まれる)、[block] の後に閉じる。 */
        fun <T> app(block: (UnlockedVault) -> T): T {
            val rt = testFactory(dir, server, deviceKeys, biometrics = bio).launch()
            val gate = assertIs<AppState.Locked>(rt.currentState).gate
            val vault = assertIs<AppResult.Ok<UnlockedVault>>(runSync { gate.unlockWithBiometrics() }).value
            try {
                return block(vault)
            } finally {
                vault.lock()
                rt.close()
            }
        }

        fun inboxFiles(): Int = passkeyInboxAt(dir).scan().entries.size

        /** 端末の DB の中身の数(アイテムの最新の版・送信待ち)。本体も拡張も開いていないときに呼ぶ。 */
        fun dbCounts(): Pair<Int, Long> {
            val db = LocalDb.openExisting(createSqlDriver(dir, AppFactory.DB_FILE_NAME))
            try {
                return db.listVaults().sumOf { db.latestItems(it.id).size } to db.outbox.size()
            } finally {
                db.close()
            }
        }
    }

    private fun contains(haystack: ByteArray, needle: ByteArray): Boolean =
        (0..haystack.size - needle.size).any { i -> needle.indices.all { haystack[i + it] == needle[it] } }

    @Test
    fun rpIdMatchesExactlyOnly() {
        val f = Fixture()
        f.extension { s ->
            val top = assertIs<PasskeyRegistrationOutcome.Registered>(s.registerPasskey("example.com", "top", handle, emptyList())).result
            val sub = assertIs<PasskeyRegistrationOutcome.Registered>(s.registerPasskey("login.example.com", "sub", handle, emptyList())).result
            assertEquals(listOf(top.recordId), s.passkeyCandidates("example.com", emptyList()).map { it.recordId })
            assertEquals(listOf(sub.recordId), s.passkeyCandidates("login.example.com", emptyList()).map { it.recordId }, "上位ドメインのパスキーは下位に出ない。逆も")
            for (other in listOf("EXAMPLE.COM", "Example.com", "example.com.", " example.com", "www.example.com", "com", "https://example.com", "")) {
                assertTrue(s.passkeyCandidates(other, emptyList()).isEmpty(), "「$other」には出さない")
            }
        }
        // 本体が取り込んだ後(保管庫のアイテム)でも同じ
        f.app { }
        f.extension { s ->
            assertEquals(listOf("top"), s.passkeyCandidates("example.com", emptyList()).map { it.username })
            assertEquals(listOf("sub"), s.passkeyCandidates("login.example.com", emptyList()).map { it.username })
            assertTrue(s.passkeyCandidates("EXAMPLE.COM", emptyList()).isEmpty())
        }
    }

    @Test
    fun allowedCredentialIdsNarrowTheCandidates() {
        val f = Fixture()
        f.extension { s ->
            val a = register(s, user = "a")
            val b = register(s, user = "b")
            assertEquals(listOf("a", "b"), s.passkeyCandidates(rp, emptyList()).map { it.username }, "空なら全部")
            assertEquals(listOf(b.recordId), s.passkeyCandidates(rp, listOf(b.credentialId)).map { it.recordId }, "指定があればその ID だけ")
            assertEquals(2, s.passkeyCandidates(rp, listOf(a.credentialId, ByteArray(32), b.credentialId)).size)
            assertTrue(s.passkeyCandidates(rp, listOf(ByteArray(32), a.credentialId.copyOf(31))).isEmpty(), "該当なしなら空")
            assertTrue(s.passkeyCandidates("other.example", listOf(a.credentialId)).isEmpty(), "ID が合ってもサイトが違えば出さない")
        }
    }

    @Test
    fun excludedCredentialInTheInboxIsNotRegisteredAgain() {
        val f = Fixture()
        f.extension { s ->
            val r = register(s)
            assertEquals(PasskeyRegistrationOutcome.Excluded, s.registerPasskey(rp, "alice", handle, listOf(ByteArray(8), r.credentialId)))
            assertEquals(1, f.inboxFiles(), "ファイルは増えない")
            // 別のサイトの登録には当たらない(除外はサイトごと)
            assertIs<PasskeyRegistrationOutcome.Registered>(s.registerPasskey("other.example", "alice", handle, listOf(r.credentialId)))
            assertEquals(2, f.inboxFiles())
        }
    }

    @Test
    fun excludedCredentialInTheVaultIsNotRegisteredAgain() {
        val f = Fixture()
        val r = f.extension { register(it) }
        f.app { vault -> assertEquals(listOf(r.recordId), vault.passkeyIdentities().map { it.recordId }) }
        assertEquals(1, f.inboxFiles(), "取り込み済み。ファイルはサーバーに届くまで置いてある")
        f.extension { s ->
            assertEquals(1, s.passkeyCandidates(rp, emptyList()).size, "保管庫と受け渡し領域の両方にあっても、候補は 1 つ")
            assertEquals(PasskeyRegistrationOutcome.Excluded, s.registerPasskey(rp, "alice", handle, listOf(r.credentialId)))
            assertEquals(1, f.inboxFiles(), "ファイルは増えない")
            assertIs<PasskeyRegistrationOutcome.Registered>(s.registerPasskey(rp, "alice", handle, listOf(ByteArray(32))))
            assertEquals(2, f.inboxFiles())
            assertEquals(2, s.passkeyCandidates(rp, emptyList()).size)
        }
    }

    @Test
    fun registrationDoesNotTouchTheDatabaseOrTheOutbox() {
        val f = Fixture()
        val before = f.dbCounts()
        f.extension { s ->
            register(s, user = "a")
            register(s, user = "b")
            assertNotNull(s.passkeyAssertion(s.passkeyCandidates(rp, emptyList()).first().recordId, rp, hash))
        }
        assertEquals(before, f.dbCounts(), "拡張は端末の DB に書かない(アイテムも送信待ちも増えない)")
        assertEquals(2, f.inboxFiles())
        // 本体が取り込むと、2 件のアイテムと 2 件の送信待ちになる
        f.app { }
        assertEquals(before.first + 2 to before.second + 2, f.dbCounts())
    }

    @Test
    fun assertionRefusesAnRpIdThatDiffersFromTheItem() {
        val f = Fixture()
        val r = f.extension { s ->
            register(s).also { r ->
                assertNotNull(s.passkeyAssertion(r.recordId, rp, hash))
                for (other in listOf("login.example.com", "evil.example", "EXAMPLE.COM", "example.com.", "")) {
                    assertNull(s.passkeyAssertion(r.recordId, other, hash), "「$other」には署名しない(受け渡し領域のパスキー)")
                }
            }
        }
        f.app { }
        f.extension { s ->
            assertNotNull(s.passkeyAssertion(r.recordId, rp, hash))
            for (other in listOf("login.example.com", "evil.example", "EXAMPLE.COM")) {
                assertNull(s.passkeyAssertion(r.recordId, other, hash), "「$other」には署名しない(保管庫のパスキー)")
            }
        }
    }

    @Test
    fun closedSessionListsSignsAndRegistersNothing() {
        val f = Fixture()
        val (reader, session) = openExtension(f.dir, f.bio)
        val r = register(session)
        session.close()
        assertTrue(session.passkeyCandidates(rp, emptyList()).isEmpty())
        assertNull(session.passkeyAssertion(r.recordId, rp, hash))
        assertEquals(PasskeyRegistrationOutcome.Unavailable, session.registerPasskey(rp, "x", handle, emptyList()))
        assertEquals(1, f.inboxFiles(), "閉じた後は作らない")
        reader.close()
    }

    @Test
    fun withoutAPersonalVaultRegistrationIsUnavailable() {
        // 導入の直後で、まだ一度も同期していない(個人保管庫が端末に届いていない)
        val f = Fixture(synced = false)
        f.extension { s ->
            assertEquals(PasskeyRegistrationOutcome.Unavailable, s.registerPasskey(rp, "alice", handle, emptyList()))
            assertTrue(s.passkeyCandidates(rp, emptyList()).isEmpty())
        }
        assertEquals(0, f.inboxFiles(), "置き場に何も残さない")
    }

    @Test
    fun noPrivateKeyLeavesKotlinInAnyResult() {
        val f = Fixture()
        val (r, a) = f.extension { s -> register(s).let { it to assertNotNull(s.passkeyAssertion(it.recordId, rp, hash)) } }
        val candidate = f.extension { s -> s.passkeyCandidates(rp, emptyList()).single() }
        f.app { vault ->
            val stored = vault.listItems().single { it.content is PasskeyItem }.content as PasskeyItem
            val pkcs8 = stored.privateKey
            val scalar = pkcs8.copyOfRange(36, 68) // 138 バイトの形の中の秘密の値(K)
            assertEquals(P256.PKCS8_SIZE, pkcs8.size)
            val outputs = mapOf(
                "登録: attestationObject" to r.attestationObject, "登録: credentialId" to r.credentialId, "登録: recordId" to r.recordId.encodeToByteArray(),
                "利用: authenticatorData" to a.authenticatorData, "利用: signature" to a.signature, "利用: userHandle" to a.userHandle, "利用: credentialId" to a.credentialId,
                "候補" to "${candidate.recordId}|${candidate.name}|${candidate.username}|${candidate.relyingParty}".encodeToByteArray(),
                "候補ストア向け" to vault.passkeyIdentities().single().let { it.credentialId + it.userHandle + "${it.recordId}|${it.relyingParty}|${it.username}".encodeToByteArray() },
            )
            for ((name, bytes) in outputs) {
                assertFalse(contains(bytes, scalar), "$name に秘密の値が含まれない")
                assertFalse(contains(bytes, pkcs8), "$name に秘密鍵が含まれない")
            }
            // 公開鍵は登録応答に入る(検出の仕方が正しいことの確認)
            assertTrue(contains(r.attestationObject, pkcs8.copyOfRange(74, 106)))
        }
    }

    @Test
    fun entriesTheAppWouldNotImportAreNeitherListedNorSigned() {
        // 端末が鍵を持つ共有の保管庫あてのエントリ(鍵は合う。本体は個人保管庫あてしか取り込まない)
        val d = Device(M_A, MockServer(), KeyHierarchy().newVaultKey())
        val files = MemoryInboxFiles()
        val inbox = PasskeyInbox(files, d.keys)
        val sharedId = "00000000-0000-4000-8000-000000000a01"
        val shared = newTestPasskey(rp, "shared")
        inbox.put(assertNotNull(d.session.vaultKeyFrom(d.db, SHARED)), SHARED, sharedId, shared, 100)

        val session = AutoFillSession(d.session, d.repo, d.clock, PasskeyHandoff(d.db, d.session, d.repo, inbox, d.clock))
        assertTrue(session.passkeyCandidates(rp, emptyList()).isEmpty(), "本体が取り込まないものは候補に出さない")
        assertNull(session.passkeyAssertion(AutoFillIdentity.recordId(SHARED, sharedId), rp, hash), "署名もしない")
        // 除外の判定にも使わない(本体が取り込まないものを理由に登録を断らない)
        val made = assertIs<PasskeyRegistrationOutcome.Registered>(session.registerPasskey(rp, "new", handle, listOf(shared.credentialId))).result
        assertEquals(listOf(made.recordId), session.passkeyCandidates(rp, emptyList()).map { it.recordId })
        assertEquals(2, files.files.size, "取り込まないものは消さない")
    }

    @Test
    fun failuresUnderneathNeverEscapeTheExtensionEntryPoints() {
        val d = Device(M_A, MockServer(), KeyHierarchy().newVaultKey())
        val files = MemoryInboxFiles()
        var broken = false
        val flaky = object : PasskeyInboxFiles by files {
            override fun list(): List<String> = if (broken) throw RuntimeException("置き場が読めない") else files.list()
        }
        val session = AutoFillSession(d.session, d.repo, d.clock, PasskeyHandoff(d.db, d.session, d.repo, PasskeyInbox(flaky, d.keys), d.clock))
        val r = register(session)
        assertNotNull(session.passkeyAssertion(r.recordId, rp, hash))

        // 置き場が読めない: どの入口も例外を出さず、「無い」「保存できない」を返す(Kotlin/Native では、外へ出た例外で拡張が落ちる)
        broken = true
        assertTrue(session.passkeyCandidates(rp, emptyList()).isEmpty())
        assertNull(session.passkeyAssertion(r.recordId, rp, hash))
        assertEquals(PasskeyRegistrationOutcome.Unavailable, session.registerPasskey(rp, "x", handle, emptyList()))

        // 置き場に書けない: 作らなかったと答える(登録済みと答えない)
        broken = false
        files.failWrites = true
        assertEquals(PasskeyRegistrationOutcome.Failed, session.registerPasskey(rp, "x", handle, emptyList()))
        assertEquals(1, files.files.size)
    }

    /** 比べやすい形(件数だけ)。 */
    private data class PendingPasskeyImportOk(val imported: Int, val remaining: Int) {
        companion object {
            fun of(r: AppResult<gkx.app.vault.PendingPasskeyImport>) = assertIs<AppResult.Ok<gkx.app.vault.PendingPasskeyImport>>(r).value.let { PendingPasskeyImportOk(it.imported, it.remaining) }
        }
    }
}
