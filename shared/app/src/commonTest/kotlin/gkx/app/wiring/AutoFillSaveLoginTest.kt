package gkx.app.wiring

import gkx.app.onboarding.KitSaveMethod
import gkx.app.onboarding.OnboardingResult
import gkx.app.onboarding.OnboardingState
import gkx.app.onboarding.TOKEN
import gkx.app.onboarding.inviteQr
import gkx.app.onboarding.runSync
import gkx.app.vault.TestDirs
import gkx.domain.LoginItem
import gkx.domain.SecureNoteItem
import gkx.sync.SyncStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 拡張でのログインの保存の提案(FR-047。T141。ADR-018 改訂)を、本体と同じ置き場で通す。
 * 拡張は端末の DB に書かず、受け渡し領域に置く。本体は解錠の直後に取り込む。
 */
class AutoFillSaveLoginTest {
    private val password = "correct horse battery staple"

    private class Env(val dir: String, val server: WiringServer, val bio: FakeBiometrics, val deviceKeys: InMemoryDeviceKeyVault)

    private fun onboard(env: Env): Pair<AppRuntime, UnlockedVault> {
        val rt = testFactory(env.dir, env.server, env.deviceKeys, biometrics = env.bio).launch()
        val setup = assertIs<AppState.NotEnrolled>(rt.currentState).setup
        env.server.auth.invites[TOKEN] = "admin"
        val flow = setup.onboarding
        assertIs<OnboardingResult.Ok<Unit>>(runSync { flow.scanInvite(inviteQr("admin", token = TOKEN, sid = WIRING_SID, ak = null)) })
        assertIs<OnboardingResult.Ok<Unit>>(runSync { flow.submitPassword("母", "iPhone", password) })
        val kit = (flow.state as OnboardingState.SavingKit).save.kit
        flow.markKitSaved(KitSaveMethod.PRINTED)
        flow.confirmKit(kit.secretKeyDisplay, kit.recoveryCodeDisplay)
        assertTrue(flow.next())
        val vault = assertIs<AppResult.Ok<UnlockedVault>>(setup.finishOnboarding(enableBiometrics = true)).value
        assertIs<SyncStatus.Idle>(runSync { vault.syncNow() }.status)
        return rt to vault
    }

    private fun reopenApp(env: Env): Pair<AppRuntime, UnlockedVault> {
        val rt = testFactory(env.dir, env.server, env.deviceKeys, biometrics = env.bio).launch()
        val state = assertIs<AppState.Locked>(rt.currentState)
        return rt to assertIs<AppResult.Ok<UnlockedVault>>(runSync { state.gate.unlockWithBiometrics() }).value
    }

    private fun <T> extension(env: Env, block: (AutoFillSession) -> T): T {
        val reader = assertIs<AutoFillOpenResult.Ready>(AutoFillReader.open(env.dir)).reader
        val session = assertNotNull(reader.unlock(assertNotNull(runSync { env.bio.load(reader.memberId) }).personalSecretKey))
        try {
            return block(session)
        } finally {
            session.close()
            reader.close()
        }
    }

    private fun env() = Env(TestDirs.newTempDir(), WiringServer(), FakeBiometrics(), InMemoryDeviceKeyVault())
    private fun domain(d: String, user: String, pass: String) = SaveLoginRequest(SaveLoginService.DOMAIN, d, "", user, pass)
    private fun UnlockedVault.logins() = listItems().mapNotNull { v -> (v.content as? LoginItem)?.let { v to it } }
    private fun <T> AppResult<T>.ok(): T = assertIs<AppResult.Ok<T>>(this, toString()).value

    @Test
    fun newLoginIsStagedUsableAtOnceAndImportedWhenTheAppOpens() {
        val env = env()
        var (rt, vault) = onboard(env)
        vault.lock(); rt.close()

        val recordId = extension(env) { s ->
            val req = domain("shop.example", "alice", "pw-1")
            val plan = assertIs<SaveLoginPlan.New>(s.planSaveLogin(req))
            assertEquals(listOf("shop.example", "https://shop.example", "alice"), listOf(plan.name, plan.url, plan.username))
            assertTrue(s.candidates(listOf("https://shop.example")).isEmpty(), "計画だけでは何も置かない")
            val saved = assertIs<SaveLoginOutcome.Saved>(s.saveNewLogin(req))
            // OS の候補ストアに足す 1 件(パスワードは含まない)
            val id = assertNotNull(saved.identity)
            assertEquals(listOf(saved.recordId, "https://shop.example", "alice"), listOf(id.recordId, id.site, id.username))
            // 保存の直後から、この端末の自動入力に出る(本体はまだ取り込んでいない)
            val c = s.candidates(listOf("https://shop.example/login")).single()
            assertTrue(c.matchesSite)
            assertEquals(saved.recordId, AutoFillIdentity.recordId(c.vaultId, c.itemId))
            assertEquals("pw-1", s.credential(saved.recordId)?.password)
            // 同じ依頼をもう一度: すでに保存されている
            assertEquals(SaveLoginPlan.AlreadySaved, s.planSaveLogin(req))
            saved.recordId
        }
        assertEquals(1, passkeyInboxAt(env.dir).scan().entries.size)

        // 本体: 解錠で取り込まれ、同じ識別子の個人保管庫のログインになる
        reopenApp(env).let { rt = it.first; vault = it.second }
        val (view, login) = vault.logins().single()
        assertEquals(recordId, AutoFillIdentity.recordId(view.vaultId, view.itemId))
        assertEquals(vault.personalVaultIdOrNull(), view.vaultId)
        assertEquals(LoginItem("shop.example", "alice", "pw-1", "https://shop.example"), login)
        assertEquals(listOf(recordId), vault.autoFillIdentities().map { it.recordId })
        assertIs<SyncStatus.Idle>(runSync { vault.syncNow() }.status)
        vault.importPendingPasskeys().ok()
        assertTrue(passkeyInboxAt(env.dir).scan().let { it.entries.isEmpty() && it.alreadyImported.isEmpty() }, "サーバーに届いた後に消える")
        assertEquals(1, vault.logins().size, "繰り返しても増えない")
        vault.lock(); rt.close()
    }

    @Test
    fun updateReplacesOnlyThePasswordAndKeepsEditsFromElsewhere() {
        val env = env()
        var (rt, vault) = onboard(env)
        val personal = assertNotNull(vault.personalVaultIdOrNull())
        val itemId = vault.createItem(ItemForm.login("銀行", "alice", "old", "https://bank.example", "メモ").withTags(listOf("銀行/メイン"))).ok()
        val recordId = AutoFillIdentity.recordId(personal, itemId)
        assertIs<SyncStatus.Idle>(runSync { vault.syncNow() }.status)
        vault.lock(); rt.close()

        extension(env) { s ->
            val req = domain("bank.example", "alice", "new")
            val plan = assertIs<SaveLoginPlan.Update>(s.planSaveLogin(req))
            assertEquals(listOf(recordId, "銀行", "true"), listOf(plan.target.recordId, plan.target.name, plan.target.exactHost.toString()))
            assertEquals("old", s.credential(recordId)?.password)
            val saved = assertIs<SaveLoginOutcome.Saved>(s.saveLoginUpdate(plan.target.recordId, req.password))
            assertNull(saved.identity, "更新では候補ストアに足さない")
            // 保存の直後から新しい値。候補は 1 件のまま
            assertEquals("new", s.credential(recordId)?.password)
            assertEquals(1, s.candidates(listOf("https://bank.example")).size)
            assertEquals(SaveLoginPlan.AlreadySaved, s.planSaveLogin(req))
            // 相手が無い・形の違う識別子・空のパスワード
            assertEquals(SaveLoginOutcome.Failed, s.saveLoginUpdate(AutoFillIdentity.recordId(personal, personal), "x"))
            assertEquals(SaveLoginOutcome.Failed, s.saveLoginUpdate("x", "x"))
            assertEquals(SaveLoginOutcome.Failed, s.saveLoginUpdate(recordId, ""))
        }

        // 本体: 取り込む前に、別の端末の編集が届いた体で名前を変える(取り込みは解錠の直後なので、ここでは取り込み後に確かめる)
        reopenApp(env).let { rt = it.first; vault = it.second }
        val (view, login) = vault.logins().single()
        assertEquals(itemId, view.itemId)
        assertEquals(2L, view.version, "通常の更新として新しい版になる")
        assertEquals(LoginItem("銀行", "alice", "new", "https://bank.example", "メモ", tags = listOf("銀行/メイン")), login, "変わるのはパスワードだけ")
        assertEquals(listOf("new", "old"), vault.itemHistory(personal, itemId).map { (it.content as LoginItem).password }, "前の値は履歴に残る")
        assertTrue(passkeyInboxAt(env.dir).scan().let { it.entries.isEmpty() && it.alreadyImported.isEmpty() }, "更新は DB に書けたら消す")
        vault.lock(); rt.close()

        // 置かれた更新より先に、本体で別の編集が入っていた: 最新を基にパスワードだけを置き換える
        extension(env) { s -> assertIs<SaveLoginOutcome.Saved>(s.saveLoginUpdate(recordId, "newer")) }
        val inbox = passkeyInboxAt(env.dir)
        val staged = inbox.scan { true }.entries.single()
        assertEquals(3L, staged.version)
        // 取り込みの前に DB を進める(ファイルを退避して解錠 → 編集 → 戻す)
        val text = assertNotNull(readAppFile("${env.dir}/passkey-inbox/$itemId.json"))
        inbox.remove(itemId)
        reopenApp(env).let { rt = it.first; vault = it.second }
        vault.updateItem(personal, itemId, ItemForm.login("銀行(改名)", "alice", "new", "https://bank.example", "メモ 2")).ok()
        writeAppFileAtomically("${env.dir}/passkey-inbox/$itemId.json", text)
        assertEquals(1, vault.importPendingPasskeys().ok().imported)
        val after = vault.logins().single()
        assertEquals(4L, after.first.version)
        assertEquals(LoginItem("銀行(改名)", "alice", "newer", "https://bank.example", "メモ 2", tags = listOf("銀行/メイン")), after.second)
        // 同じ値がもう入っていれば、何も書かずに消す
        writeAppFileAtomically("${env.dir}/passkey-inbox/$itemId.json", text)
        assertEquals(0, vault.importPendingPasskeys().ok().imported)
        assertEquals(4L, vault.logins().single().first.version)
        assertTrue(inbox.scan { true }.entries.isEmpty())
        // 相手が削除されていたら、新しいアイテムとして作る
        vault.deleteItem(personal, itemId).ok()
        writeAppFileAtomically("${env.dir}/passkey-inbox/$itemId.json", text)
        assertEquals(1, vault.importPendingPasskeys().ok().imported)
        val revived = vault.logins().single()
        assertTrue(revived.first.itemId != itemId)
        assertEquals("newer", revived.second.password)
        assertNull(vault.item(personal, itemId), "削除したアイテムは復活させない")
        vault.lock(); rt.close()
    }

    @Test
    fun planChoosesBetweenNewUpdateAndAskingTheUser() {
        val env = env()
        val (rt, vault) = onboard(env)
        val personal = assertNotNull(vault.personalVaultIdOrNull())
        fun add(name: String, user: String, url: String) = AutoFillIdentity.recordId(personal, vault.createItem(ItemForm.login(name, user, "old", url, "")).ok())
        val parent = add("親", "alice", "https://example.com")
        val dupA = add("重複 A", "bob", "https://dup.example")
        val dupB = add("重複 B", "bob", "https://dup.example/path")
        vault.createItem(ItemForm.secureNote("メモ", "本文")).ok()
        val appLogin = vault.createItem(ItemForm.login("My App", "carol", "old", "", "")).ok()
        vault.lock(); rt.close()

        extension(env) { s ->
            // 下位ドメインだけが一致: 黙って上書きしない。選ばせる(既定は別のログイン)
            val sub = assertIs<SaveLoginPlan.Choose>(s.planSaveLogin(domain("login.example.com", "alice", "new")))
            assertEquals(listOf(parent to false), sub.targets.map { it.recordId to it.exactHost })
            assertEquals("https://login.example.com", sub.asNew.url)
            // ホストが完全に一致する相手が 2 件: 選ばせる
            val dup = assertIs<SaveLoginPlan.Choose>(s.planSaveLogin(domain("dup.example", "bob", "new")))
            assertEquals(setOf(dupA, dupB), dup.targets.map { it.recordId }.toSet())
            // ユーザー名が違う・サイトが違う・ユーザー名が空: 新規
            assertIs<SaveLoginPlan.New>(s.planSaveLogin(domain("example.com", "someone-else", "new")))
            assertIs<SaveLoginPlan.New>(s.planSaveLogin(domain("other.example", "alice", "new")))
            assertIs<SaveLoginPlan.New>(s.planSaveLogin(domain("example.com", "", "new")))
            // 保存が https で、開いているのが http: 相手にしない
            assertIs<SaveLoginPlan.New>(s.planSaveLogin(SaveLoginRequest(SaveLoginService.URL, "http://example.com/login", "", "alice", "new")))
            // URL: そのまま保存。読めない URL は URL なしで、名前は表示名
            val url = assertIs<SaveLoginPlan.Update>(s.planSaveLogin(SaveLoginRequest(SaveLoginService.URL, "https://example.com/a?b", "", "alice", "new")))
            assertEquals(parent, url.target.recordId)
            val bad = assertIs<SaveLoginPlan.New>(s.planSaveLogin(SaveLoginRequest(SaveLoginService.URL, "ht tp://", "サイト", "alice", "new")))
            assertEquals("サイト" to "", bad.name to bad.url)
            // アプリ: URL なし・名前は表示名。相手は探さず、同じ名前があることだけ知らせる
            val app = assertIs<SaveLoginPlan.New>(s.planSaveLogin(SaveLoginRequest(SaveLoginService.APP, "TEAMID.com.example.app", "My App", "carol", "new")))
            assertEquals(listOf("My App", "", "true"), listOf(app.name, app.url, app.sameNameExists.toString()))
            val saved = assertIs<SaveLoginOutcome.Saved>(s.saveNewLogin(SaveLoginRequest(SaveLoginService.APP, "TEAMID.com.example.app", "My App", "carol", "new")))
            assertNull(saved.identity, "URL が無いログインは候補ストアに載せない")
            assertTrue(saved.recordId != AutoFillIdentity.recordId(personal, appLogin))
            assertEquals(2, s.candidates(emptyList()).count { it.name == "My App" })
            // 保存できない依頼
            assertEquals(SaveLoginPlan.Invalid, s.planSaveLogin(domain("example.com", "alice", "")))
            assertEquals(SaveLoginPlan.Invalid, s.planSaveLogin(domain("example.com", "a".repeat(5000), "x")))
            assertEquals(SaveLoginOutcome.Failed, s.saveNewLogin(domain("example.com", "alice", "")))
            assertEquals("SaveLoginRequest(DOMAIN, <redacted>)", domain("example.com", "alice", "secret").toString())
            // 閉じた後は置かない
            s.close()
            assertEquals(SaveLoginPlan.Unavailable, s.planSaveLogin(domain("example.com", "alice", "new")))
            assertEquals(SaveLoginOutcome.Unavailable, s.saveNewLogin(domain("z.example", "alice", "new")))
            assertEquals(SaveLoginOutcome.Unavailable, s.saveLoginUpdate(parent, "new"))
        }
        assertEquals(1, passkeyInboxAt(env.dir).scan().entries.size)
    }

    @Test
    fun stagedFilesThatAreNotImportableStayAndAreNotShown() {
        val env = env()
        var (rt, vault) = onboard(env)
        val personal = assertNotNull(vault.personalVaultIdOrNull())
        val noteId = vault.createItem(ItemForm.secureNote("メモ", "本文")).ok()
        vault.lock(); rt.close()
        // セキュアメモへの「更新」は取り込めない(ログインでない)
        extension(env) { s -> assertEquals(SaveLoginOutcome.Failed, s.saveLoginUpdate(AutoFillIdentity.recordId(personal, noteId), "x")) }
        assertTrue(passkeyInboxAt(env.dir).scan { true }.entries.isEmpty())
        reopenApp(env).let { rt = it.first; vault = it.second }
        assertIs<SecureNoteItem>(vault.item(personal, noteId)?.content)
        vault.lock(); rt.close()
    }
}
