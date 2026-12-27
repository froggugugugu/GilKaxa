package gkx.app.admin

import gkx.app.vault.runSync
import gkx.domain.MemberRole
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** FR-028 #3: `GET /v1/admin/status` の `self_check` を画面向けの形にする。 */
class ServerHealthTest {
    private fun member(srv: FakeAdminServer, role: MemberRole = MemberRole.ADMIN, dev: String = ADMIN_DEV) =
        MemberAdmin(srv.api(dev), role, ADMIN_SEED, ServerIdentity("https://gkx.example.ts.net", "00".repeat(32), "srv-1"))

    private fun item(id: String, ok: Boolean, code: String, message: String, fix: String? = null) =
        "{\"id\":\"$id\",\"ok\":$ok,\"code\":\"$code\",\"message\":\"$message\"" + (fix?.let { ",\"fix\":\"$it\"" } ?: "") + "}"

    private fun check(ok: Boolean, vararg items: String) = "{\"checked_at\":1800000000,\"ok\":$ok,\"items\":[${items.joinToString(",")}]}"

    private val okItems = arrayOf(
        item("disk", true, "ok", "空きは十分です。"),
        item("backup", true, "ok", "バックアップは成功しています。"),
        item("cert", true, "ok", "証明書は有効です。"),
        item("tailscale", true, "ok", "つながっています。"),
    )

    @Test
    fun allOkShowsOnlyTheCheckedTime() = runSync {
        val srv = FakeAdminServer().apply { selfCheckJson = check(true, *okItems) }
        val h = member(srv).serverHealth().ok()
        assertTrue(h.reported)
        assertTrue(h.allOk)
        assertEquals(0, h.problemCount)
        assertEquals(1_800_000_000L, h.checkedAt)
    }

    @Test
    fun oneProblemCarriesTitleStateAndFix() = runSync {
        val srv = FakeAdminServer().apply {
            selfCheckJson = check(false, okItems[0], okItems[1], okItems[2], item("tailscale", false, "tailscale_no_address", "つながっていません。", "ops/tailscale.md を見てください。"))
        }
        val h = member(srv).serverHealth().ok()
        assertFalse(h.allOk)
        val p = h.problems.single()
        assertEquals("tailscale", p.id)
        assertEquals("Tailscale の接続", p.title)
        assertEquals("tailscale_no_address", p.code)
        assertEquals("つながっていません。", p.message)
        assertEquals("ops/tailscale.md を見てください。", p.fix)
    }

    @Test
    fun severalProblemsKeepTheServerOrder() = runSync {
        val srv = FakeAdminServer().apply {
            selfCheckJson = check(
                false,
                item("disk", false, "disk_low", "空きが少なくなっています。", "古いバックアップを消してください。"),
                okItems[1],
                item("cert", false, "cert_expiring", "期限が近づいています。", "証明書を作り直してください。"),
                okItems[3],
            )
        }
        val h = member(srv).serverHealth().ok()
        assertEquals(2, h.problemCount)
        assertEquals(listOf("disk", "cert"), h.problems.map { it.id })
        assertEquals(listOf("ディスクの空き", "証明書の期限"), h.problems.map { it.title })
    }

    @Test
    fun missingSelfCheckIsNotReported() = runSync {
        val srv = FakeAdminServer() // 古いサーバー: 項目が無い
        val h = member(srv).serverHealth().ok()
        assertFalse(h.reported)
        assertFalse(h.allOk)
        assertNull(h.checkedAt)
        assertTrue(h.problems.isEmpty())
        // ほかの読み取りは壊れない
        assertEquals(1, member(srv).pendingMembers().ok().size)
    }

    @Test
    fun nullSelfCheckIsNotReported() = runSync {
        val srv = FakeAdminServer().apply { selfCheckJson = "null" } // まだ 1 回も確かめていない
        val h = member(srv).serverHealth().ok()
        assertFalse(h.reported)
        assertTrue(h.problems.isEmpty())
    }

    @Test
    fun unknownIdAndCodeAreShownAsTheyAre() = runSync {
        val srv = FakeAdminServer().apply {
            selfCheckJson = check(false, *okItems, item("memory", false, "memory_low", "メモリが足りません。", "サーバーを再起動してください。"))
        }
        val p = member(srv).serverHealth().ok().problems.single()
        assertEquals("memory", p.id)
        assertEquals("memory", p.title, "未知の項目は ID をそのまま出す")
        assertEquals("memory_low", p.code)
        assertEquals("メモリが足りません。", p.message)
        assertEquals("サーバーを再起動してください。", p.fix)
    }

    @Test
    fun unknownCodeOnAKnownItemAndMissingFixAreKept() = runSync {
        val srv = FakeAdminServer().apply { selfCheckJson = check(false, item("backup", false, "backup_quota", "保存先の容量が上限です。")) }
        val p = member(srv).serverHealth().ok().problems.single()
        assertEquals("バックアップ", p.title)
        assertEquals("backup_quota", p.code)
        assertNull(p.fix)
    }

    @Test
    fun malformedSelfCheckDoesNotBreakTheStatusAndIsNeverShownAsOk() = runSync {
        val srv = FakeAdminServer()
        // 形が違う(オブジェクトでない / checked_at が無い): 結果なしとして扱い、管理画面のほかの読み取りは通る
        for (bad in listOf("\"x\"", "[]", "{\"ok\":true,\"items\":[]}")) {
            srv.selfCheckJson = bad
            assertFalse(member(srv).serverHealth().ok().reported, bad)
            assertEquals(1, member(srv).pendingMembers().ok().size, bad)
        }
        // 項目が読めない・ok が欠けている: 正常として隠さない
        srv.selfCheckJson = "{\"checked_at\":1800000000,\"ok\":true,\"items\":[7,{\"id\":\"disk\"}]}"
        val h = member(srv).serverHealth().ok()
        assertFalse(h.allOk)
        assertEquals(2, h.problemCount)
        assertEquals("ディスクの空き", h.problems[1].title)
        assertTrue(h.problems.all { it.message.isNotBlank() })
        // 全体は異常なのに異常の項目が無い: 正常とは出さない
        srv.selfCheckJson = check(false, *okItems)
        assertEquals(1, member(srv).serverHealth().ok().problemCount)
    }

    @Test
    fun nonAdminIsRefusedWithoutAnyRequest() = runSync {
        val srv = FakeAdminServer().apply { selfCheckJson = check(true, *okItems) }
        assertEquals(AdminError.NotAdmin, member(srv, MemberRole.MEMBER, CAROL_DEV).serverHealth().err())
        assertEquals(0, srv.requests.size)
    }
}
