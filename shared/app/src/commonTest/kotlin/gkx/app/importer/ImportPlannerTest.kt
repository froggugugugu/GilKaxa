package gkx.app.importer

import gkx.app.importer.ImportedCredential.Card
import gkx.app.importer.ImportedCredential.Note
import gkx.app.importer.ImportedCredential.Passkey
import gkx.app.importer.ImportedCredential.Password
import gkx.app.importer.ImportedCredential.Totp
import gkx.app.importer.ImportedCredential.Unsupported
import gkx.crypto.OtpAlgorithm
import gkx.domain.CreditCardItem
import gkx.domain.ItemSchema
import gkx.domain.LoginItem
import gkx.domain.SecureNoteItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 見本はすべて合成の値(実データを入れない)。 */
class ImportPlannerTest {
    private val secret = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ"
    private val totpUri = "otpauth://totp/?secret=$secret"

    private fun plan(vararg items: ImportedItem): ImportPlan = assertIs<ImportPlanResult.Planned>(ImportPlanner.plan(items.toList())).plan
    private fun item(title: String, vararg c: ImportedCredential, at: Long? = null) = ImportedItem(title, at, c.toList())
    private fun login(title: String, user: String, pass: String, url: String, at: Long? = null, vararg extra: ImportedCredential) =
        ImportedItem(title, at, listOf<ImportedCredential>(Password(user, pass, listOf(url))) + extra)

    @Test
    fun convertsEachKind() {
        val p = plan(
            item("銀行", Password("hanako", "pw", listOf("https://bank.example/login", "https://m.bank.example")), Totp(secret.lowercase()), Note("秘密の質問: 犬")),
            item("Wi-Fi", Note("ルーターの裏"), Note("2 階")),
            item("メインのカード", Card("4111 1111 1111 1111", " TARO ", "07/31", "123"), Note("年会費あり")),
            item("コードだけ", Totp(totpUri)),
        )
        assertEquals(
            listOf(
                LoginItem("銀行", "hanako", "pw", "https://bank.example/login", "秘密の質問: 犬", totpUri),
                SecureNoteItem("Wi-Fi", "ルーターの裏\n\n2 階"),
                CreditCardItem("メインのカード", "4111111111111111", "2031-07", "TARO", "123", "年会費あり"),
                LoginItem("コードだけ", "", "", null, null, totpUri),
            ),
            p.items.map { it.content },
        )
        assertEquals(listOf(listOf(0), listOf(1), listOf(2), listOf(3)), p.items.map { it.sources })
        assertTrue(p.merged.isEmpty())
        assertTrue(p.excluded.isEmpty())
        assertEquals(4, p.inputCount)
        for (i in p.items) assertTrue(ItemSchema.validate(i.content).isEmpty())
    }

    @Test
    fun namesFallBackToHostThenUsername() {
        val p = plan(
            login("  ", "u", "p", "https://Example.COM./x"),
            item("", Password("only-user", "p", emptyList())),
            item("", Password("", "p", listOf(" "))),
            item("", Note("n")),
        )
        assertEquals(listOf("example.com", "only-user", ImportPlanner.FALLBACK_NAME, ImportPlanner.FALLBACK_NAME), p.items.map { it.content.name })
        assertNull((p.items[2].content as LoginItem).url)
    }

    @Test
    fun multiplePasswordsInOneItemBecomeSeparateLoginsAndExtrasGoToTheFirst() {
        val p = plan(item("サイト", Password("a", "1", listOf("https://s.example")), Password("b", "2", listOf("https://s.example")), Totp(secret), Note("memo")))
        assertEquals(
            listOf(
                LoginItem("サイト", "a", "1", "https://s.example", "memo", totpUri),
                LoginItem("サイト", "b", "2", "https://s.example"),
            ),
            p.items.map { it.content },
        )
    }

    @Test
    fun passkeysAndUnknownKindsAreReportedNotDropped() {
        val p = plan(
            item("GitHub", Password("taro", "pw", listOf("https://github.com")), Passkey("github.com", "taro")),
            item("パスキーだけ", Passkey("example.org", "")),
            item("免許", Unsupported("driversLicense")),
            item("Wi-Fi", Unsupported("wifi"), Note("メモは取り込む")),
        )
        assertEquals(listOf("GitHub", "Wi-Fi"), p.items.map { it.content.name })
        assertEquals(
            listOf(
                Triple(0, ExclusionReason.PASSKEY_NEEDS_REENROLLMENT, "github.com / taro"),
                Triple(1, ExclusionReason.PASSKEY_NEEDS_REENROLLMENT, "example.org"),
                Triple(2, ExclusionReason.UNSUPPORTED_KIND, "免許"),
                Triple(3, ExclusionReason.UNSUPPORTED_KIND, "Wi-Fi"),
            ),
            p.excluded.map { Triple(it.source, it.reason, it.label) },
        )
        assertEquals(listOf("passkey", "passkey", "driversLicense", "wifi"), p.excluded.map { it.kind })
    }

    @Test
    fun invalidValuesAndEmptyItemsAreExcludedWithReasons() {
        val p = plan(
            item("壊れたカード", Card("4111-xxxx", "", "", "")),
            item("長すぎる", Password("u", "p".repeat(ItemSchema.MAX_FIELD + 1), listOf("https://a.example"))),
            item("読めないコード", Password("u", "p", listOf("https://b.example")), Totp("!!")),
            item("空"),
            item("空のメモ", Note("")),
            item("孤立サロゲート", Note("\uD800")),
            item("期限が変", Card("4111111111111111", "", "13/99", "")),
        )
        // 読めないコードはログイン本体を取り込み、コードだけを値の不正として報告する
        assertEquals(listOf(LoginItem("読めないコード", "u", "p", "https://b.example")), p.items.map { it.content })
        assertEquals(
            listOf(
                0 to ExclusionReason.INVALID_VALUE, 1 to ExclusionReason.INVALID_VALUE, 2 to ExclusionReason.INVALID_VALUE,
                3 to ExclusionReason.EMPTY, 4 to ExclusionReason.EMPTY, 5 to ExclusionReason.INVALID_VALUE, 6 to ExclusionReason.INVALID_VALUE,
            ),
            p.excluded.map { it.source to it.reason },
        )
    }

    @Test
    fun duplicatesMergeBySiteAndUsernameKeepingTheNewer() {
        // 3 つの取り込み元を模した並び(Apple → Chrome → 1Password)
        val p = plan(
            login("Bank (Apple)", "hanako", "old", "https://bank.example/login", 100),
            login("別のサイト", "hanako", "x", "https://other.example", 100),
            login("Bank (Chrome)", "hanako", "new", "https://BANK.example./", 300),
            login("Bank (1Password)", "hanako", "mid", "bank.example:443/path?q=1", 200, Totp(secret), Note("メモ")),
            login("同じサイトの別の人", "taro", "t", "https://bank.example", 100),
        )
        assertEquals(
            listOf(
                LoginItem("Bank (Chrome)", "hanako", "new", "https://BANK.example./", "メモ", totpUri),
                LoginItem("別のサイト", "hanako", "x", "https://other.example"),
                LoginItem("同じサイトの別の人", "taro", "t", "https://bank.example"),
            ),
            p.items.map { it.content },
        )
        assertEquals(listOf(2, 3, 0), p.items[0].sources)
        assertEquals(300, p.items[0].modifiedAt)
        val g = p.merged.single()
        assertEquals(2, g.kept)
        assertEquals(listOf(3, 0), g.dropped)
        assertTrue(g.passwordsDiffer)
    }

    @Test
    fun tiesKeepInputOrderAndSamePasswordIsNotFlagged() {
        val p = plan(
            login("A", "u", "same", "https://a.example", null),
            login("B", "u", "same", "https://a.example", null, Note("後のメモ")),
            login("C", "u", "same", "https://a.example", 5),
        )
        // 更新が分かるものを優先し、分からないもの同士は入力の順
        assertEquals(listOf(LoginItem("C", "u", "same", "https://a.example", "後のメモ")), p.items.map { it.content })
        assertEquals(listOf(2, 0, 1), p.items[0].sources)
        assertFalse(p.merged.single().passwordsDiffer)
    }

    @Test
    fun loginsWithoutHostOrUsernameAreNeverMerged() {
        val p = plan(
            login("a", "", "1", "https://a.example"), login("b", "", "2", "https://a.example"),
            item("c", Password("u", "1", emptyList())), item("d", Password("u", "2", emptyList())),
            item("n1", Note("same")), item("n2", Note("same")),
            item("k1", Card("4111111111111111", "", "", "")), item("k2", Card("4111111111111111", "", "", "")),
        )
        assertEquals(8, p.items.size)
        assertTrue(p.merged.isEmpty())
    }

    @Test
    fun exactDuplicatesMergeForAnyKind() {
        val p = plan(
            item("Wi-Fi", Note("ルーターの裏")), item("Wi-Fi", Note("ルーターの裏")),
            item("c", Card("4111111111111111", "", "", "")), item("c", Card("4111 1111 1111 1111", "", "", "")),
            item("x", Password("", "p", listOf("https://a.example"))), item("x", Password("", "p", listOf("https://a.example"))),
            item("Wi-Fi", Note("別の内容")),
        )
        assertEquals(listOf("Wi-Fi", "c", "x", "Wi-Fi"), p.items.map { it.content.name })
        assertEquals(listOf(0 to listOf(1), 2 to listOf(3), 4 to listOf(5)), p.merged.map { it.kept to it.dropped })
        assertTrue(p.merged.none { it.passwordsDiffer })
    }

    @Test
    fun itemsAlreadyInTheVaultAreNotImportedAgain() {
        val existing = listOf(
            ExistingItem("id-bank", LoginItem("銀行", "hanako", "vault-pw", "https://bank.example")),
            ExistingItem("id-note", SecureNoteItem("Wi-Fi", "ルーターの裏")),
            ExistingItem("id-bank-2", LoginItem("銀行(古い)", "hanako", "x", "https://bank.example")),
        )
        val input = listOf(
            login("Bank", "hanako", "vault-pw", "https://BANK.example/login"),
            login("Bank 2", "taro", "t", "https://bank.example"),
            item("Wi-Fi", Note("ルーターの裏")),
            item("Wi-Fi", Note("別の内容")),
            login("Bank 3", "hanako", "different", "bank.example"),
        )
        val p = assertIs<ImportPlanResult.Planned>(ImportPlanner.plan(input, existing)).plan
        assertEquals(listOf("Bank 2", "Wi-Fi"), p.items.map { it.content.name })
        // 入力の中の重複は先にまとまり(Bank と Bank 3)、まとめた 1 件が保管庫の先頭の一致と照合される
        assertEquals(listOf(Triple(listOf(0, 4), "id-bank", false), Triple(listOf(2), "id-note", false)), p.alreadyPresent.map { Triple(it.sources, it.existingItemId, it.passwordsDiffer) })
        // 保管庫と違うパスワードだけが来たとき
        val q = assertIs<ImportPlanResult.Planned>(ImportPlanner.plan(listOf(login("Bank", "hanako", "different", "bank.example")), existing)).plan
        assertTrue(q.items.isEmpty())
        assertTrue(q.alreadyPresent.single().passwordsDiffer)
        // 保管庫が空なら従来どおり
        assertTrue(plan(*input.toTypedArray()).alreadyPresent.isEmpty())
    }

    @Test
    fun totpFromPartsBecomesAUri() {
        val secretBytes = "12345678901234567890".encodeToByteArray()
        val defaultAlgorithm = OtpAlgorithm.DEFAULT.wire.lowercase() // 取り込み元は小文字の名前で渡す
        val p = plan(
            item("a", Password("u", "p", listOf("https://a.example")), Totp(secretBytes, "sha256", 8, 60)),
            item("b", Password("u", "p", listOf("https://b.example")), Totp(secretBytes, defaultAlgorithm, 6, 30)),
            item("c", Password("u", "p", listOf("https://c.example")), Totp(secretBytes, "x-999", 6, 30)),
            item("d", Password("u", "p", listOf("https://d.example")), Totp(secretBytes, defaultAlgorithm, 12, 30)),
            item("e", Password("u", "p", listOf("https://e.example")), Totp(ByteArray(0), defaultAlgorithm, 6, 30)),
        )
        assertEquals("otpauth://totp/?secret=$secret&algorithm=SHA256&digits=8&period=60", (p.items[0].content as LoginItem).totp)
        assertEquals("otpauth://totp/?secret=$secret&algorithm=${OtpAlgorithm.DEFAULT.wire}&digits=6&period=30", (p.items[1].content as LoginItem).totp)
        // 読めない組み合わせ: ログインは取り込み、コードだけを値の不正として報告する
        assertEquals(listOf(null, null, null), p.items.drop(2).map { (it.content as LoginItem).totp })
        assertEquals(listOf(2, 3, 4), p.excluded.filter { it.reason == ExclusionReason.INVALID_VALUE }.map { it.source })
    }

    @Test
    fun summaryCountsEveryOutcome() {
        val existing = listOf(ExistingItem("id-1", LoginItem("x", "u", "vault", "https://x.example")))
        val p = assertIs<ImportPlanResult.Planned>(
            ImportPlanner.plan(
                listOf(
                    login("A", "u", "1", "https://a.example", 1), login("A2", "u", "2", "https://a.example", 2), login("A3", "u", "2", "https://a.example", 3),
                    login("X", "u", "other", "https://x.example"),
                    item("GitHub", Passkey("github.com", "taro")),
                    item("免許", Unsupported("driversLicense")), item("Wi-Fi", Unsupported("wifi")), item("Wi-Fi 2", Unsupported("wifi")),
                    item("壊れたカード", Card("x", "", "", "")),
                    item("空"),
                    item("メモ", Note("n")),
                ),
                existing,
            ),
        ).plan
        val s = p.summary()
        assertEquals(11, s.inputCount)
        assertEquals(2, s.importCount)
        assertEquals(2, s.mergedCount)
        assertEquals(1, s.mergedWithDifferentPasswords)
        assertEquals(1, s.alreadyPresentCount)
        assertEquals(1, s.alreadyPresentWithDifferentPasswords)
        assertEquals(listOf("github.com / taro"), s.passkeyLabels)
        assertEquals(3, s.unsupportedCount)
        assertEquals(listOf("driversLicense", "wifi"), s.unsupportedKinds)
        assertEquals(listOf("壊れたカード"), s.invalidLabels)
        assertEquals(1, s.emptyCount)
    }

    @Test
    fun hostExtraction() {
        val cases = mapOf(
            "https://Example.com/login" to "example.com", "example.com" to "example.com", "http://user:pw@a.example:8080/x" to "a.example",
            "https://example.com." to "example.com", "https://[::1]:8443/x" to "[::1]", "android://hash@com.example.app/" to "com.example.app",
            "https://例え.jp/" to "例え.jp", "" to null, "https:///path" to null, "a b" to null, "?q=1" to null,
        )
        for ((url, host) in cases) assertEquals(host, ImportPlanner.hostOf(url), url)
    }

    @Test
    fun samePlanForSameInputIncludingOrder() {
        val input = (0 until 300).map { i ->
            when (i % 4) {
                0 -> login("L$i", "u${i % 7}", "p$i", "https://s${i % 5}.example", (i % 3).toLong())
                1 -> item("N$i", Note("n$i"))
                2 -> item("C$i", Card("4111111111111111", "H", "07/31", "123"))
                else -> item("P$i", Passkey("rp$i.example", "u"), Unsupported("wifi"))
            }
        }
        fun render(p: ImportPlan) = p.items.map { it.sources to ItemSchema.encode(it.content).decodeToString() } to
            (p.merged.map { Triple(it.kept, it.dropped, it.passwordsDiffer) } to p.excluded.map { listOf(it.source, it.reason, it.label, it.kind) })
        val a = assertIs<ImportPlanResult.Planned>(ImportPlanner.plan(input)).plan
        val b = assertIs<ImportPlanResult.Planned>(ImportPlanner.plan(input.toList())).plan
        assertEquals(render(a), render(b))
        // どの入力も、計画のどこか(取り込む・まとめた・除外)に必ず現れる
        val seen = a.items.flatMap { it.sources }.toSet() + a.excluded.map { it.source }
        assertEquals(input.indices.toSet(), seen)
    }

    @Test
    fun limitsFailTheWholeImport() {
        fun failure(items: List<ImportedItem>) = assertIs<ImportPlanResult.Failed>(ImportPlanner.plan(items)).reason
        val one = item("n", Note("x"))
        assertEquals(ImportFailure.TOO_MANY_ITEMS, failure(List(ImportPlanner.MAX_ITEMS + 1) { one }))
        assertIs<ImportPlanResult.Planned>(ImportPlanner.plan(List(ImportPlanner.MAX_ITEMS) { one }))
        assertEquals(ImportFailure.TOO_MANY_CREDENTIALS, failure(listOf(ImportedItem("n", null, List(ImportPlanner.MAX_CREDENTIALS_PER_ITEM + 1) { Note("x") }))))
        val big = "x".repeat(1024 * 1024)
        assertEquals(ImportFailure.TOO_LARGE, failure(List(65) { item("n", Note(big)) }))
        assertIs<ImportPlanResult.Planned>(ImportPlanner.plan(emptyList()))
    }

    @Test
    fun toStringNeverShowsSecrets() {
        val it = login("銀行", "hanako", "s3cret-pw", "https://bank.example", 1, Totp(secret), Note("memo-secret"), Card("4111111111111111", "TARO", "", "987"))
        val p = plan(it)
        val text = listOf(it.toString(), it.credentials.joinToString(), p.toString(), p.items.joinToString(), p.excluded.joinToString()).joinToString()
        for (s in listOf("s3cret-pw", secret, "memo-secret", "4111111111111111", "987", "hanako", "銀行")) assertFalse(text.contains(s), s)
    }
}
