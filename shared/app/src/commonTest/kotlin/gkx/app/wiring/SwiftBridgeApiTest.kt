package gkx.app.wiring

import gkx.app.admin.AdminResult
import gkx.app.admin.MemberState
import gkx.app.importer.ImportFailure
import gkx.app.importer.ImportPlan
import gkx.app.importer.ImportPlanner
import gkx.app.importer.ImportedCredential
import gkx.app.importer.ImportedItem
import gkx.app.onboarding.KitSaveMethod
import gkx.app.onboarding.OnboardingResult
import gkx.app.onboarding.OnboardingState
import gkx.app.onboarding.RecoveryKit
import gkx.app.passkey.MemoryInboxFiles
import gkx.app.passkey.PasskeyInbox
import gkx.app.passkey.newTestPasskey
import gkx.app.vault.Device
import gkx.app.vault.PasskeyHandoff
import gkx.app.vault.PasskeyImportStatus
import gkx.app.vault.PendingPasskeyImport
import gkx.app.vault.M_A
import gkx.app.vault.MockServer
import gkx.app.vault.SHARED
import gkx.app.vault.TestDirs
import gkx.app.vault.UnlockedSession
import gkx.app.vault.runSync
import gkx.domain.CreditCardItem
import gkx.domain.ItemSchema
import gkx.domain.KeyHierarchy
import gkx.domain.LoginItem
import gkx.domain.MemberRole
import gkx.domain.PasskeyItem
import gkx.domain.RestoreRejectReason
import gkx.domain.SecureNoteItem
import gkx.platform.ManualClock
import gkx.storage.MemberRole as VaultMemberRole
import gkx.sync.SyncStatus
import gkx.sync.UpdateKind
import kotlinx.coroutines.Dispatchers
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Swift から使う平坦な口(ItemForm / SyncStatusInfo / 結果型の書き込み / 自動ロックの時間 / LoopbackServer)。 */
class SwiftBridgeApiTest {
    private val password = "correct horse battery staple"

    // ---- ItemForm ----

    @Test
    fun loginFormRoundTripsThroughItemContent() {
        val content = LoginItem("銀行", "haha", "s3cret", "https://bank.example", "暗証番号は別")
        val form = ItemForm.of(content)
        assertEquals(ItemFormKind.LOGIN, form.kind)
        assertEquals(listOf("銀行", "haha", "s3cret", "https://bank.example", "暗証番号は別", ""), listOf(form.name, form.username, form.password, form.url, form.notes, form.body))
        assertEquals(content, form.toContent())
        // 任意項目の空文字は「無し」(null)として写す
        val bare = ItemForm.login("x", "u", "p", "", "")
        assertEquals(LoginItem("x", "u", "p", null, null), bare.toContent())
        assertEquals(bare, ItemForm.of(bare.toContent()))
    }

    @Test
    fun loginFormKeepsTotpThroughAnEdit() {
        // 編集(ItemContent → ItemForm → ItemContent)でワンタイムコードの設定を落とさない
        val uri = "otpauth://totp/x?secret=GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ"
        val content = LoginItem("n", "u", "p", totp = uri)
        val form = ItemForm.of(content)
        assertEquals(uri, form.totp)
        assertEquals(content, form.toContent())
        assertEquals(content.copy(password = "new"), ItemForm.login(form.name, form.username, "new", form.url, form.notes, form.totp).toContent())
        // 設定を持たない口は「無し」
        assertEquals("", ItemForm.login("n", "u", "p", "", "").totp)
        assertEquals("", ItemForm(ItemFormKind.LOGIN, "n", "u", "p", "", "", "").totp)
        assertEquals(listOf("totp が読めない"), ItemForm.login("n", "u", "p", "", "", "x").validate())
    }

    @Test
    fun totpCodeComesFromTheFormAndBareSecretsBecomeUris() {
        val secret = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ" // RFC 6238 付録 B の秘密
        val typed = ItemForm.login("n", "u", "p", "", "", "gezd gnbv gy3t qojq gezd gnbv gy3t qojq")
        assertTrue(typed.isValid)
        assertEquals("otpauth://totp/?secret=$secret", (typed.toContent() as LoginItem).totp)
        val code = assertNotNull(typed.totpCode(59))
        assertEquals("287082", code.code)
        assertEquals(1, code.secondsRemaining)
        assertEquals(30, code.periodSeconds)
        assertEquals("TotpCode(<redacted>)", code.toString())
        assertEquals("081804", assertNotNull(ItemForm.of(typed.toContent()).totpCode(1111111109)).code)
        // 設定が無い・読めない・ログイン以外は null(例外にしない)
        assertNull(ItemForm.login("n", "u", "p", "", "").totpCode(59))
        assertNull(ItemForm.login("n", "u", "p", "", "", "!!").totpCode(59))
        assertNull(typed.totpCode(-1))
        assertNull(ItemForm.secureNote("n", "b").totpCode(59))
        assertEquals(listOf("totp"), ItemForm.login("n", "u", "p", "", "", "!!").issues().map { it.field })
        assertNull((ItemForm.login("n", "u", "p", "", "", "  ").toContent() as LoginItem).totp)
    }

    @Test
    fun creditCardFormNormalizesNumberAndRoundTrips() {
        val form = ItemForm.creditCard("メイン", "4111 1111-1111 1111", "07/31", "TARO", "123", "memo")
        assertEquals(ItemFormKind.CREDIT_CARD, form.kind)
        assertTrue(form.isValid)
        assertFalse(form.cardNumberLooksMistyped)
        val content = form.toContent()
        assertEquals(CreditCardItem("メイン", "4111111111111111", "2031-07", "TARO", "123", "memo"), content)
        // 保存値からの往復(番号は数字だけの形で返る)と、伏せ字の表示を経ても保存値が変わらないこと
        val back = ItemForm.of(content)
        assertEquals("4111111111111111", back.cardNumber)
        assertEquals("•••• 1111", back.displayFields(false).single { it.field == "number" }.text)
        assertEquals(content, back.toContent())
        assertEquals(CreditCardItem("c", "378282246310005"), ItemForm.creditCard("c", "378282246310005", "", "", "", "").toContent())
        // 入力の誤りは警告だけ(保存は拒まない)。形が違う番号は検証の違反
        val typo = ItemForm.creditCard("c", "4111 1111 1111 1112", "", "", "", "")
        assertTrue(typo.cardNumberLooksMistyped)
        assertTrue(typo.isValid)
        val broken = ItemForm.creditCard("c", "4111-xxxx", "2031-13", "", "12", "")
        assertFalse(broken.cardNumberLooksMistyped)
        assertEquals(listOf("number", "expiry", "code"), broken.issues().map { it.field })
        assertFalse(ItemForm.login("n", "u", "p", "", "").cardNumberLooksMistyped)
        assertEquals("ItemForm(CREDIT_CARD, <redacted>)", form.toString())
    }

    @Test
    fun passkeyFormIsReadOnlyAndCarriesNoKey() {
        // 形だけ正しい入れ物(版 0・P-256 の識別子・32 バイトの秘密の値・公開鍵つきの 138 バイト)。鍵の値は合成
        val head = byteArrayOf(
            0x30, 0x81.toByte(), 0x87.toByte(), 0x02, 0x01, 0x00, 0x30, 0x13, 0x06, 0x07, 0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x02, 0x01,
            0x06, 0x08, 0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x03, 0x01, 0x07, 0x04, 0x6D, 0x30, 0x6B, 0x02, 0x01, 0x01, 0x04, 0x20,
        )
        val key = head + ByteArray(32) { 9 } + byteArrayOf(0xA1.toByte(), 0x44, 0x03, 0x42, 0x00, 0x04) + ByteArray(64) { 8 }
        val content = PasskeyItem("Example", "example.com", "alice", null, byteArrayOf(1), byteArrayOf(2), key, 1_795_000_000)
        assertTrue(ItemSchema.validate(content).isEmpty())
        val form = ItemForm.of(content)
        assertEquals(ItemFormKind.PASSKEY, form.kind)
        assertEquals(listOf("name" to "Example", "site" to "example.com", "username" to "alice"), form.displayFields(true).map { it.field to it.text })
        assertFalse(form.displayFields(true).any { it.isSecret })
        // この形からは保存できない(秘密鍵を持たないため)
        assertFalse(form.isValid)
        assertEquals(listOf("kind"), form.issues().map { it.field })
        assertNull(form.totpCode(59))
        assertFalse(form.cardNumberLooksMistyped)
        val d = Device(M_A, MockServer(), KeyHierarchy().newVaultKey())
        val v = vaultOf(d)
        assertIs<AppError.InvalidItem>(assertIs<AppResult.Err>(v.createItem(form)).error)
        assertEquals(0, d.db.outbox.size())
    }

    @Test
    fun secureNoteFormRoundTripsThroughItemContent() {
        val content = SecureNoteItem("Wi-Fi", "ルーターの裏")
        val form = ItemForm.of(content)
        assertEquals(ItemFormKind.SECURE_NOTE, form.kind)
        assertEquals("ルーターの裏", form.body)
        assertEquals(content, form.toContent())
        // セキュアメモはログインの項目を持たない(入っていても写さない)
        assertEquals(content, ItemForm(ItemFormKind.SECURE_NOTE, "Wi-Fi", "u", "p", "url", "n", "ルーターの裏").toContent())
    }

    @Test
    fun validationReturnsItemSchemaMessagesSplitByField() {
        assertTrue(ItemForm.login("a", "u", "p", "", "").isValid)
        val bad = ItemForm.login(" ", "u", "p".repeat(ItemSchema.MAX_FIELD + 1), "", "\uD800")
        assertEquals(ItemSchema.validate(bad.toContent()), bad.validate())
        assertEquals(listOf("name が空", "password が長すぎる(最大 4096)", "notes に不正な文字(孤立サロゲート)"), bad.validate())
        assertEquals(listOf("name", "password", "notes"), bad.issues().map { it.field })
        assertEquals(listOf("が空", "が長すぎる(最大 4096)", "に不正な文字(孤立サロゲート)"), bad.issues().map { it.detail })
        assertEquals(listOf("body が長すぎる(最大 100000)"), ItemForm.secureNote("n", "x".repeat(ItemSchema.MAX_TEXT + 1)).validate())
        assertEquals(listOf("name が長すぎる(最大 256)"), ItemForm.secureNote("n".repeat(257), "").validate())
        assertEquals(256, ItemForm.MAX_NAME)
    }

    @Test
    fun displayFieldsMaskSecretsWithFixedLength() {
        val f = ItemForm.login("銀行", "haha", "s3cret", "https://bank.example", "メモ")
        val masked = f.displayFields(revealSecrets = false)
        assertEquals(listOf("name", "username", "password", "url", "notes"), masked.map { it.field })
        assertEquals(listOf(false, false, true, false, true), masked.map { it.isSecret })
        assertEquals(ItemForm.MASK, masked[2].text)
        assertEquals(ItemForm.MASK, masked[4].text)
        assertEquals("s3cret", f.displayFields(revealSecrets = true)[2].text)
        // 任意項目が空なら出さない
        assertEquals(listOf("name", "username", "password"), ItemForm.login("a", "u", "p", "", "").displayFields(false).map { it.field })
        assertEquals(listOf("name", "body"), ItemForm.secureNote("a", "b").displayFields(false).map { it.field })
        assertFalse(f.toString().contains("s3cret"))
    }

    // ---- SyncStatusInfo ----

    @Test
    fun syncStatusInfoMapsEveryCase() {
        fun of(s: SyncStatus) = SyncStatusInfo.of(s)
        assertEquals(SyncStatusKind.NEVER_SYNCED, of(SyncStatus.NeverSynced).kind)
        assertEquals(SyncStatusKind.SYNCING, of(SyncStatus.Syncing).kind)
        of(SyncStatus.Idle(1_700_000_000_000)).let {
            assertEquals(SyncStatusKind.IDLE, it.kind)
            assertEquals(1_700_000_000_000, it.lastSyncedAtMillis)
        }
        of(SyncStatus.Incomplete(1000, 2, 1)).let {
            assertEquals(SyncStatusKind.INCOMPLETE, it.kind)
            assertEquals(listOf(1000L, 2L, 1L), listOf(it.lastSyncedAtMillis, it.rejected.toLong(), it.deferred.toLong()))
        }
        assertEquals(SyncStatusKind.AWAITING_APPROVAL, of(SyncStatus.AwaitingApproval).kind)
        assertEquals(SyncStatusKind.MEMBER_DISABLED, of(SyncStatus.MemberDisabled).kind)
        of(SyncStatus.Offline("network, timeout")).let {
            assertEquals(SyncStatusKind.OFFLINE, it.kind)
            assertEquals("network, timeout", it.detail)
        }
        of(SyncStatus.UpdateRequired(UpdateKind.SERVER, 3, 1)).let {
            assertEquals(SyncStatusKind.UPDATE_REQUIRED, it.kind)
            assertEquals(UpdateTarget.SERVER, it.updateTarget)
            assertEquals(3 to 1, it.serverProto to it.minProto)
        }
        assertEquals(UpdateTarget.APP, of(SyncStatus.UpdateRequired(UpdateKind.APP, 3, 2)).updateTarget)
        assertEquals(SyncStatusKind.TLS_PIN_MISMATCH, of(SyncStatus.TlsPinMismatch).kind)
        of(SyncStatus.AuthFailed("bad_signature")).let {
            assertEquals(SyncStatusKind.AUTH_FAILED, it.kind)
            assertEquals("bad_signature", it.detail)
        }
        // 無効化された端末(401 device_revoked)だけは専用の種類にする(再試行しても直らず、案内が違う)
        of(SyncStatus.AuthFailed("device_revoked")).let {
            assertEquals(SyncStatusKind.DEVICE_REVOKED, it.kind)
            assertEquals("device_revoked", it.detail)
        }
        for (r in RestoreRejectReason.entries) {
            val info = of(SyncStatus.RollbackSuspected("説明, カンマ入り", r))
            assertEquals(SyncStatusKind.ROLLBACK_SUSPECTED, info.kind)
            assertEquals(r.wire, info.rollbackReason)
            assertEquals("説明, カンマ入り", info.detail)
        }
        assertEquals("head_seq_regress", of(SyncStatus.RollbackSuspected("x")).rollbackReason)
        assertEquals(SyncStatusKind.RESTORE_PENDING, of(SyncStatus.RestorePending).kind)
        of(SyncStatus.Failed("boom")).let {
            assertEquals(SyncStatusKind.FAILED, it.kind)
            assertEquals("boom", it.detail)
        }
        // 使わない項目は 0 / null
        of(SyncStatus.NeverSynced).let {
            assertNull(it.lastSyncedAtMillis); assertNull(it.rollbackReason); assertNull(it.updateTarget); assertNull(it.detail)
            assertEquals(0, it.rejected + it.deferred + it.serverProto + it.minProto)
        }
        assertEquals(SyncStatusKind.entries.size, 14, "SyncStatus の case と 1 対 1(AuthFailed の device_revoked だけ分ける)")
    }

    // ---- 書き込みの失敗は例外でなく結果で返る ----

    private fun vaultOf(d: Device, inbox: MemoryInboxFiles = MemoryInboxFiles()) =
        UnlockedVault(
            d.memberId, d.memberId, MemberRole.MEMBER, d.session, d.repo, d.engine, null, null, Dispatchers.Unconfined,
            PasskeyHandoff(d.db, d.session, d.repo, PasskeyInbox(inbox, d.keys), d.clock),
            d.sharing, rosterMissing = { false },
        )

    @Test
    fun pendingPasskeysAreImportedAndListedAsIdentities() {
        val d = Device(M_A, MockServer(), KeyHierarchy().newVaultKey())
        val inbox = MemoryInboxFiles()
        val v = vaultOf(d, inbox)
        assertEquals(PasskeyImportStatus.NONE, v.passkeyImportStatus, "取り込みを試す前")
        assertEquals(PendingPasskeyImport(0, 0), assertIs<AppResult.Ok<PendingPasskeyImport>>(v.importPendingPasskeys()).value)
        assertFalse(v.passkeyImportStatus.needsAttention)
        assertTrue(v.passkeyIdentities().isEmpty())

        // 拡張に相当する側が 2 件置く(同じ置き場・同じ鍵)
        val extension = PasskeyHandoff(d.db, d.session, d.repo, PasskeyInbox(inbox, d.keys), d.clock)
        val a = newTestPasskey("a.example", "alice")
        val (vaultId, idA) = extension.stage(a)
        extension.stage(newTestPasskey("b.example", "bob"))
        inbox.files["broken.json"] = "{"
        assertTrue(v.passkeyIdentities().isEmpty(), "取り込むまでは保管庫に無い")

        assertEquals(PendingPasskeyImport(2, 1), assertIs<AppResult.Ok<PendingPasskeyImport>>(v.importPendingPasskeys()).value)
        assertEquals(3, inbox.files.size, "取り込んだ 2 件のファイルは、サーバーに届くまで置いておく")
        // 取り込めずに残った件数を捨てない(画面が知らせる)
        assertEquals(PasskeyImportStatus(remaining = 1, failed = false), v.passkeyImportStatus)
        assertTrue(v.passkeyImportStatus.needsAttention)
        assertEquals(2, d.db.outbox.size())
        val identities = v.passkeyIdentities()
        assertEquals(listOf("a.example", "b.example"), identities.map { it.relyingParty }.sorted())
        assertEquals(identities.map { it.recordId }.sorted(), identities.map { it.recordId })
        val forA = identities.single { it.relyingParty == "a.example" }
        assertEquals(AutoFillIdentity.recordId(vaultId, idA), forA.recordId, "拡張が決めたアイテム ID のまま")
        assertEquals("alice", forA.username)
        assertContentEquals(a.credentialId, forA.credentialId)
        assertContentEquals(a.userHandle, forA.userHandle)
        assertEquals("PasskeyIdentity(${forA.recordId})", forA.toString())
        // パスワードの候補には混ざらない
        assertTrue(v.autoFillIdentities().isEmpty())

        // ロック中は取り込まず、候補も空(呼び出し側はロック中に候補を消さない)
        extension.stage(newTestPasskey("c.example"))
        v.lock()
        assertIs<AppError.Locked>(assertIs<AppResult.Err>(v.importPendingPasskeys()).error)
        assertEquals(PasskeyImportStatus(1, false), v.passkeyImportStatus, "ロック中は何もしていないので、前の状態のまま")
        assertTrue(v.passkeyIdentities().isEmpty())
        assertEquals(4, inbox.files.size)
    }

    @Test
    fun importWithoutPersonalVaultKeepsTheFiles() {
        val owner = Device(M_A, MockServer(), KeyHierarchy().newVaultKey())
        val inbox = MemoryInboxFiles()
        PasskeyHandoff(owner.db, owner.session, owner.repo, PasskeyInbox(inbox, owner.keys), owner.clock).stage(newTestPasskey())
        val bare = Device(M_A, MockServer(), KeyHierarchy().newVaultKey(), seeded = false)
        val v = vaultOf(bare, inbox)
        assertIs<AppError.NoPersonalVault>(assertIs<AppResult.Err>(v.importPendingPasskeys()).error)
        assertEquals(PasskeyImportStatus(remaining = 0, failed = true), v.passkeyImportStatus, "取り込めなかったことを捨てない")
        assertTrue(v.passkeyImportStatus.needsAttention)
        assertEquals(1, inbox.files.size)
    }

    private val login = ItemForm.login("銀行", "haha", "s3cret", "", "")

    @Test
    fun writeFailuresAreResultsNotExceptions() {
        // 閲覧のみの共有保管庫
        val d = Device(M_A, MockServer(), KeyHierarchy().newVaultKey(), VaultMemberRole.Viewer)
        val v = vaultOf(d)
        assertEquals(AppError.ReadOnly, assertIs<AppResult.Err>(v.updateItem(SHARED, "00000000-0000-4000-8000-000000000001", login)).error)
        assertEquals(AppError.ReadOnly, assertIs<AppResult.Err>(v.deleteItem(SHARED, "00000000-0000-4000-8000-000000000001")).error)
        // 存在しないアイテムの更新・削除
        val personal = assertNotNull(v.personalVaultIdOrNull())
        assertEquals(AppError.NotFound, assertIs<AppResult.Err>(v.updateItem(personal, "00000000-0000-4000-8000-000000000002", login)).error)
        assertEquals(AppError.NotFound, assertIs<AppResult.Err>(v.deleteItem(personal, "00000000-0000-4000-8000-000000000002")).error)
        // 印の付いていない復元前の版
        assertEquals(AppError.NotFound, assertIs<AppResult.Err>(v.restorePreRestoreVersion(999)).error)
        // 拒否された変更でなければ false(例外でない)
        assertEquals(AppResult.Ok(false), v.retryRejected(42))
        assertEquals(AppResult.Ok(false), v.discardRejected(42))
        assertEquals(AppResult.Ok(0), v.keepCurrentVersion(personal, "00000000-0000-4000-8000-000000000002"))
        // 検証に通らない入力は書かない
        val invalid = assertIs<AppError.InvalidItem>(assertIs<AppResult.Err>(v.createItem(ItemForm.secureNote(" ", "x"))).error)
        assertEquals(listOf("name"), invalid.issues.map { it.field })
        assertEquals(0, d.db.outbox.size())
        // 正常系: 作成 → 読み取り → 更新 → 履歴 → 削除
        val id = assertIs<AppResult.Ok<String>>(v.createItem(login)).value
        val view = assertNotNull(v.item(personal, id))
        assertEquals(login, v.itemForm(view))
        assertIs<AppResult.Ok<Unit>>(v.updateItem(personal, id, ItemForm.login("銀行", "haha", "new", "https://b.example", "")))
        assertEquals(listOf(2L, 1L), v.itemHistory(personal, id).map { it.version })
        assertEquals("new", v.itemForm(v.itemHistory(personal, id).first())?.password)
        assertIs<AppResult.Ok<Unit>>(v.deleteItem(personal, id))
        assertNull(v.item(personal, id))
        assertNull(v.itemForm(v.itemHistory(personal, id).first()), "削除の版は内容が無い")
        // ロック中: 書き込みは Locked、読み取りは空
        v.lock()
        assertEquals(AppError.Locked, assertIs<AppResult.Err>(v.createItem(login)).error)
        assertEquals(AppError.Locked, assertIs<AppResult.Err>(v.updateItem(personal, id, login)).error)
        assertEquals(AppError.Locked, assertIs<AppResult.Err>(v.retryRejected(1)).error)
        assertEquals(AppError.Locked, assertIs<AppResult.Err>(v.keepCurrentVersion(personal, id)).error)
        assertEquals(AppError.Locked, assertIs<AppResult.Err>(v.restorePreRestoreVersion(1)).error)
        assertTrue(v.listItems().isEmpty() && v.itemHistory(personal, id).isEmpty() && v.rejectedChanges().isEmpty() && v.restoreMarkedItems().isEmpty())
        assertNull(v.personalVaultIdOrNull())
    }

    @Test
    fun createWithoutPersonalVaultIsAResult() {
        val d = Device(M_A, MockServer(), KeyHierarchy().newVaultKey(), seeded = false)
        val v = vaultOf(d)
        assertNull(v.personalVaultIdOrNull())
        assertEquals(AppError.NoPersonalVault, assertIs<AppResult.Err>(v.createItem(login)).error)
        assertEquals(0, d.db.outbox.size())
    }

    // ---- 他のアプリからの取り込み(FR-027。T112) ----

    private fun imported(title: String, user: String, pass: String, url: String, at: Long? = null) =
        ImportedItem(title, at, listOf(ImportedCredential.Password(user, pass, listOf(url))))

    @Test
    fun importWritesToPersonalVaultAndASecondImportAddsNothing() {
        val server = MockServer()
        val d = Device(M_A, server, KeyHierarchy().newVaultKey())
        val v = vaultOf(d)
        val personal = assertNotNull(v.personalVaultIdOrNull())
        // 3 つの取り込み元を模した入力(同じサイト・同じユーザー名が 3 回)。合成の値
        val input = listOf(
            imported("Bank (Apple)", "hanako", "old", "https://bank.example/login", 100),
            imported("Bank (Chrome)", "hanako", "new", "https://bank.example", 300),
            imported("Bank (1Password)", "hanako", "mid", "bank.example", 200),
            ImportedItem("Wi-Fi", null, listOf(ImportedCredential.Note("ルーターの裏"))),
            ImportedItem("カード", null, listOf(ImportedCredential.Card("4111 1111 1111 1111", "TARO", "07/31", "123"))),
            ImportedItem("GitHub", null, listOf(ImportedCredential.Passkey("github.com", "taro"))),
        )
        val plan = assertIs<AppResult.Ok<ImportPlan>>(v.planImport(input)).value
        assertEquals(3, plan.items.size)
        assertEquals(1, plan.merged.size)
        assertEquals(1, plan.excluded.size)
        assertTrue(plan.alreadyPresent.isEmpty())
        assertEquals(0, d.db.outbox.size(), "計画を作っただけでは何も書かない")
        assertTrue(v.listItems().isEmpty())

        assertEquals(AppResult.Ok(3), v.applyImport(plan))
        val names = v.listItems().filter { it.vaultId == personal }.mapNotNull { v.itemForm(it)?.name }.sorted()
        assertEquals(listOf("Bank (Chrome)", "Wi-Fi", "カード"), names)
        assertEquals(3, d.db.outbox.size(), "送信待ちに積まれる")
        d.sync()
        assertEquals(0, d.db.outbox.size(), "同期で送られる")

        // 同じ入力をもう一度: 何も増えない(保管庫の値も変わらない)
        val again = assertIs<AppResult.Ok<ImportPlan>>(v.planImport(input)).value
        assertTrue(again.items.isEmpty())
        assertEquals(3, again.alreadyPresent.size)
        assertEquals(AppResult.Ok(0), v.applyImport(again))
        assertEquals(3, v.listItems().size)
        assertEquals(0, d.db.outbox.size())

        // 保管庫と違うパスワードの同じログイン: 上書きせず、違いを知らせる
        val changed = assertIs<AppResult.Ok<ImportPlan>>(v.planImport(listOf(imported("Bank", "hanako", "another", "https://bank.example")))).value
        assertTrue(changed.items.isEmpty())
        assertTrue(changed.alreadyPresent.single().passwordsDiffer)
        assertEquals("new", v.listItems().mapNotNull { v.itemForm(it) }.single { it.name == "Bank (Chrome)" }.password)
    }

    @Test
    fun importFailuresAreResults() {
        val d = Device(M_A, MockServer(), KeyHierarchy().newVaultKey())
        val v = vaultOf(d)
        val tooMany = List(ImportPlanner.MAX_ITEMS + 1) { ImportedItem("n", null, emptyList()) }
        assertEquals(AppError.ImportTooLarge(ImportFailure.TOO_MANY_ITEMS), assertIs<AppResult.Err>(v.planImport(tooMany)).error)
        val plan = assertIs<AppResult.Ok<ImportPlan>>(v.planImport(listOf(imported("a", "u", "p", "https://a.example")))).value
        v.lock()
        assertEquals(AppError.Locked, assertIs<AppResult.Err>(v.planImport(emptyList())).error)
        assertEquals(AppError.Locked, assertIs<AppResult.Err>(v.applyImport(plan)).error)
        // 個人保管庫がまだ無い
        val fresh = vaultOf(Device(M_A, MockServer(), KeyHierarchy().newVaultKey(), seeded = false))
        assertEquals(AppError.NoPersonalVault, assertIs<AppResult.Err>(fresh.planImport(emptyList())).error)
        assertEquals(AppError.NoPersonalVault, assertIs<AppResult.Err>(fresh.applyImport(plan)).error)
    }

    @Test
    fun importOfFiveHundredItemsSyncs() {
        val d = Device(M_A, MockServer(), KeyHierarchy().newVaultKey())
        val v = vaultOf(d)
        val input = List(500) { i -> imported("サイト $i", "user$i", "pw$i", "https://s$i.example") }
        val plan = assertIs<AppResult.Ok<ImportPlan>>(v.planImport(input)).value
        assertEquals(AppResult.Ok(500), v.applyImport(plan))
        d.sync()
        assertEquals(0, d.db.outbox.size())
        assertEquals(500, v.listItems().size)
    }

    // ---- パスワード変更を促す一覧(FR-011。本人の端末) ----

    @Test
    fun passwordChangeReviewListsOwnPersonalLoginsOnly() {
        val d = Device(M_A, MockServer(), KeyHierarchy().newVaultKey())
        val v = vaultOf(d)
        assertTrue(v.passwordChangeReview().isEmpty(), "ログインが無ければ空(入口を出さない)")
        val bank = assertIs<AppResult.Ok<String>>(v.createItem(ItemForm.login("銀行", "haha", "s3cret", "https://bank.example", ""))).value
        assertIs<AppResult.Ok<String>>(v.createItem(ItemForm.login("Amazon", "haha@example.com", "pw-2", "", "")))
        assertIs<AppResult.Ok<String>>(v.createItem(ItemForm.secureNote("暗証", "1234")))
        d.repo.create(LoginItem("共有 Netflix", "family", "secret-3"), SHARED)
        // 個人保管庫のログインだけ・名前順・パスワードは含めない
        val review = v.passwordChangeReview()
        assertEquals(listOf("Amazon", "銀行"), review.map { it.name })
        val first = review.single { it.itemId == bank }
        assertEquals("haha" to "https://bank.example", first.username to first.url)
        assertNull(review.first().url, "空の URL は null")
        assertTrue(review.none { it.toString().contains("s3cret") || it.toString().contains("pw-2") })
        // 削除したアイテムは出ない
        assertIs<AppResult.Ok<Unit>>(v.deleteItem(assertNotNull(v.personalVaultIdOrNull()), bank))
        assertEquals(listOf("Amazon"), v.passwordChangeReview().map { it.name })
        // ロック中は空
        v.lock()
        assertTrue(v.passwordChangeReview().isEmpty())
    }

    @Test
    fun passwordChangeReviewWithoutPersonalVaultIsEmpty() {
        val v = vaultOf(Device(M_A, MockServer(), KeyHierarchy().newVaultKey(), seeded = false))
        assertTrue(v.passwordChangeReview().isEmpty())
    }

    @Test
    fun adminRevocationPromptNamesTheReviewScreen() {
        // 管理者の案内(admin)が指す画面の名前と、本人の端末の一覧(vault)の名前を揃える
        assertTrue(gkx.app.admin.RevocationNotices.passwordChangePrompt("子").contains("「${gkx.app.vault.PasswordChangeReview.TITLE}」"))
        assertTrue(gkx.app.admin.RevocationNotices.passwordChangePrompt(null).contains(gkx.app.vault.PasswordChangeReview.TITLE))
    }

    // ---- 自動ロックの時間 ----

    private fun onboardAdmin(setup: AppSetup, invite: String): Pair<UnlockedVault, RecoveryKit> {
        val flow = setup.onboarding
        assertIs<OnboardingResult.Ok<Unit>>(runSync { flow.scanInvite(invite) })
        assertIs<OnboardingResult.Ok<Unit>>(runSync { flow.submitPassword("母", "iPhone", password) })
        val kit = (flow.state as OnboardingState.SavingKit).save.kit
        flow.markKitSaved(KitSaveMethod.PRINTED)
        flow.confirmKit(kit.secretKeyDisplay, kit.recoveryCodeDisplay)
        assertTrue(flow.next())
        return assertIs<AppResult.Ok<UnlockedVault>>(setup.finishOnboarding()).value to kit
    }

    @Test
    fun autoLockTimeIsPassedToTheSession() {
        val server = WiringServer()
        val clock = ManualClock(1_800_000_000_000)
        val factory = testFactory(TestDirs.newTempDir(), server, InMemoryDeviceKeyVault(), clock)
        factory.autoLockAfterMillis = 60_000
        val rt = factory.launch()
        server.auth.invites[gkx.app.onboarding.TOKEN] = "admin"
        val (vault, kit) = onboardAdmin(
            assertIs<AppState.NotEnrolled>(rt.currentState).setup,
            gkx.app.onboarding.inviteQr("admin", sid = WIRING_SID),
        )
        assertEquals(60_000, vault.session.autoLockAfterMillis)
        clock.advanceBy(59_999)
        assertFalse(vault.isLocked)
        clock.advanceBy(60_000)
        assertTrue(vault.isLocked, "設定した 60 秒で自動ロックする")
        assertIs<AppState.Locked>(rt.currentState)

        // 解錠中に変えると今のセッションにもすぐ効く。0 以下は既定(5 分)
        val gate = assertIs<AppState.Locked>(rt.currentState).gate
        val again = assertIs<AppResult.Ok<UnlockedVault>>(runSync { gate.unlockWithPassword(kit.secretKeyDisplay, password, false) }).value
        assertEquals(60_000, again.session.autoLockAfterMillis)
        factory.autoLockAfterMillis = 10_000
        assertEquals(10_000, again.session.autoLockAfterMillis)
        clock.advanceBy(10_000)
        assertTrue(again.isLocked)
        factory.autoLockAfterMillis = 0
        assertEquals(UnlockedSession.DEFAULT_AUTO_LOCK_MILLIS, factory.autoLockAfterMillis)
        rt.close()
    }

    // ---- LoopbackServer(Swift のテストが使う組み立て)----

    @Test
    fun loopbackFactoryRunsTheWholeItemFlowAndMembers() {
        val server = LoopbackServer()
        val rt = AppFactory(TestDirs.newTempDir(), server).launch()
        val (vault, kit) = onboardAdmin(assertIs<AppState.NotEnrolled>(rt.currentState).setup, server.issueInvite("admin"))
        assertNull(vault.personalVaultIdOrNull(), "初回の同期の前は個人保管庫が無い")
        assertEquals(AppError.NoPersonalVault, assertIs<AppResult.Err>(vault.createItem(login)).error)
        runSync { vault.syncNow() }
        assertEquals(SyncStatusKind.IDLE, vault.currentSyncStatus.kind)

        // ロック → パスワードで解錠
        vault.lock()
        val gate = assertIs<AppState.Locked>(rt.currentState).gate
        val v = assertIs<AppResult.Ok<UnlockedVault>>(runSync { gate.unlockWithPassword(kit.secretKeyDisplay, password, false) }).value
        val personal = assertNotNull(v.personalVaultIdOrNull())
        val id = assertIs<AppResult.Ok<String>>(v.createItem(ItemForm.login("銀行", "haha", "s3cret", "https://bank.example", ""))).value
        assertEquals(listOf("銀行"), v.listItems().map { v.itemForm(it)?.name })
        assertIs<AppResult.Ok<Unit>>(v.updateItem(personal, id, ItemForm.login("銀行", "haha", "changed", "https://bank.example", "")))
        runSync { v.syncNow() }
        assertEquals(SyncStatusKind.IDLE, v.currentSyncStatus.kind)
        assertEquals(listOf(2L, 1L), v.itemHistory(personal, id).map { it.version })
        assertFalse(v.itemHistory(personal, id).any { it.isPending }, "送信済み")
        assertIs<AppResult.Ok<Unit>>(v.deleteItem(personal, id))
        runSync { v.syncNow() }
        assertTrue(v.listItems().isEmpty())
        assertEquals(3, server.itemWriteCount)
        // 版の日時は実時刻で付く(固定の日付にしない。固定だと、その日付が過去になったときにゴミ箱から消える)
        val trashed = v.trash().single()
        val realNow = gkx.platform.SystemClock.nowEpochMillis() / 1000
        assertTrue(trashed.deletedAt in (realNow - 600)..realNow, "削除の時刻が今: ${trashed.deletedAt} / $realNow")
        assertEquals(trashed.deletedAt + gkx.app.vault.ItemRepository.TRASH_RETENTION_SECONDS, trashed.expiresAt)

        // 管理者: メンバー全員(端末 0 台のメンバーも)
        val members = assertIs<AdminResult.Ok<List<gkx.app.admin.AdminMember>>>(runSync { assertNotNull(v.admin).members.members() }).value
        assertEquals(listOf(v.memberId), members.map { it.id })
        assertEquals(MemberState.ACTIVE, members.single().state)
        rt.close()
    }

    @Test
    fun loopbackMemberIsAwaitingApprovalUntilApproved() {
        val server = LoopbackServer()
        val rt = AppFactory(TestDirs.newTempDir(), server).launch()
        val (vault, _) = onboardAdmin(assertIs<AppState.NotEnrolled>(rt.currentState).setup, server.issueInvite("member"))
        assertEquals(SyncStatusKind.NEVER_SYNCED, vault.currentSyncStatus.kind)
        runSync { vault.syncNow() }
        assertEquals(SyncStatusKind.AWAITING_APPROVAL, vault.currentSyncStatus.kind)
        // 導入の後半: 承認待ちの人は「承認を待っています」(「確かめられません」ではない)。止めずに自動入力へ進める
        val guide = runSync { vault.setupGuide(autoFillEnabled = false) }
        assertEquals(ApproverSetup.WAITING_FOR_APPROVAL to SetupStep.ENABLE_AUTOFILL, guide.approver to guide.next)
        server.approveMember(vault.memberId)
        runSync { vault.syncNow() }
        assertEquals(SyncStatusKind.IDLE, vault.currentSyncStatus.kind)
        assertNull(vault.admin)
        rt.close()
    }
    /** T55: 管理者が 2 台目(メンバーの端末)を無効化すると案内が返り、その端末の同期は `device_revoked` で止まる。自分の最後の端末は無効化できない。 */
    @Test
    fun loopbackAdminRevokesAnotherDevice() {
        val server = LoopbackServer()
        val adminRt = AppFactory(TestDirs.newTempDir(), server).launch()
        val (admin, _) = onboardAdmin(assertIs<AppState.NotEnrolled>(adminRt.currentState).setup, server.issueInvite("admin"))
        val memberRt = AppFactory(TestDirs.newTempDir(), server).launch()
        val (member, _) = onboardAdmin(assertIs<AppState.NotEnrolled>(memberRt.currentState).setup, server.issueInvite("member"))
        server.approveMember(member.memberId)
        runSync { member.syncNow() }
        assertEquals(SyncStatusKind.IDLE, member.currentSyncStatus.kind)

        val tools = assertNotNull(admin.admin)
        val g = assertIs<AdminResult.Ok<gkx.app.admin.RevocationGuidance>>(runSync { tools.devices.revoke(member.deviceId) }).value
        assertEquals(member.deviceId, g.device.id)
        assertFalse(g.device.active)
        val listed = assertIs<AdminResult.Ok<List<gkx.app.admin.DeviceListing>>>(runSync { tools.devices.devices() }).value
        assertEquals(listOf(true, false), listed.map { it.device.active })

        runSync { member.syncNow() }
        assertEquals(SyncStatusKind.DEVICE_REVOKED, member.currentSyncStatus.kind)
        assertEquals("device_revoked", member.currentSyncStatus.detail)

        assertEquals(
            gkx.app.admin.AdminError.LastActiveDevice,
            assertIs<AdminResult.Err>(runSync { tools.devices.revoke(admin.deviceId) }).error,
        )
        memberRt.close()
        adminRt.close()
    }
}
