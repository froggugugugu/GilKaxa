package gkx.app.admin

import gkx.app.AppVectorFiles
import gkx.app.device.AdminRestoreDeclarationVerifier
import gkx.app.vault.LocalSyncStore
import gkx.app.vault.TestDirs
import gkx.app.vault.runSync
import gkx.domain.MemberRole
import gkx.platform.ManualClock
import gkx.storage.LocalDb
import gkx.storage.createSqlDriver
import gkx.sync.Json
import gkx.sync.RestoreDeclaration
import gkx.sync.list
import gkx.sync.long
import gkx.sync.obj
import gkx.sync.str
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * ベクタ `protocol/vectors/restore_declaration.json`(13 件)で、app の本番コードを確かめる(T74):
 * - [AdminRestoreDeclarationVerifier] が正例 5 件を受け入れ、負例 8 件(別のサーバー・別の復元・別の系統・head_seq の改ざん・
 *   declared_at の改ざん・別の鍵・用途の違う署名)を拒否する。
 * - [RestoreAdmin] が admin status の `restore` から計算した確認コードがベクタの `confirm_code` と一致する。
 * - [RestoreAdmin] が登録する宣言の署名が、正例のベクタの署名と一致する(Ed25519 は決定的)。
 */
@OptIn(ExperimentalEncodingApi::class)
class RestoreAdminVectorTest {
    private class Vec(val id: String, val input: Map<String, Any?>, val expected: Map<String, Any?>)

    private val vectors: List<Vec> = Json.parse(AppVectorFiles.restoreDeclaration).obj("v")["vectors"].list("vectors").map {
        val v = it.obj("vec")
        Vec(v.str("id"), v["input"].obj("input"), v["expected"].obj("expected"))
    }

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    @Test
    fun verifierMatchesAllThirteenVectors() {
        assertEquals(13, vectors.size)
        var positives = 0
        for (v in vectors) {
            val d = RestoreDeclaration(
                v.input.str("server_id"), v.input.str("restore_id"), v.input.str("base_restore_id"),
                v.input.long("head_seq"), v.input.long("declared_at"), Base64.decode(v.expected.str("signature_b64")),
            )
            val expected = v.expected["signature_verifies"] as Boolean
            if (expected) positives++
            assertEquals(expected, AdminRestoreDeclarationVerifier(hex(v.expected.str("admin_sign_pk_hex"))).verify(d), v.id)
        }
        assertEquals(5, positives)
    }

    @Test
    fun malformedDeclarationsAreRejectedWithoutThrowing() {
        val v = vectors.first { it.id == "restore-first" }
        val pk = hex(v.expected.str("admin_sign_pk_hex"))
        val sig = Base64.decode(v.expected.str("signature_b64"))
        val verifier = AdminRestoreDeclarationVerifier(pk)
        val good = { sid: String, hs: Long, s: ByteArray -> RestoreDeclaration(sid, v.input.str("restore_id"), v.input.str("base_restore_id"), hs, v.input.long("declared_at"), s) }
        assertEquals(false, verifier.verify(good(v.input.str("server_id").uppercase(), 100, sig)), "正規形でない ID")
        assertEquals(false, verifier.verify(good(v.input.str("server_id"), -1, sig)), "負の head_seq")
        assertEquals(false, verifier.verify(good(v.input.str("server_id"), 100, sig.copyOf(63))), "長さの違う署名")
        assertEquals(true, verifier.verify(good(v.input.str("server_id"), 100, sig)))
    }

    private fun restoreJson(v: Vec, declared: Boolean = false) =
        "{\"restore_epoch\":1,\"restore_id\":\"${v.input.str("restore_id")}\",\"base_restore_id\":\"${v.input.str("base_restore_id")}\"," +
            "\"head_seq\":${v.input.long("head_seq")},\"restored_at\":1794999000,\"declared\":$declared}"

    @Test
    fun confirmCodeAndSignatureMatchTheVectors() = runSync {
        for (v in vectors) {
            val srv = FakeAdminServer()
            srv.serverId = v.input.str("server_id")
            srv.restoreJson = restoreJson(v)
            val declaredAt = v.input.long("declared_at")
            val db = LocalDb.open(createSqlDriver(TestDirs.newTempDir(), "gk.db"), { "bak-$it.db" })
            // 受け入れ済みの宣言時刻(下限)は declared_at より前: 宣言時刻 = 端末の時計 = ベクタの declared_at になる
            db.setRestoreLineage(v.input.str("base_restore_id"), 0, declaredAt - 86_400, null)
            val clock = ManualClock(declaredAt * 1000)
            val ra = RestoreAdmin(
                srv.api(ADMIN_DEV), MemberRole.ADMIN, hex(v.input.str("admin_sign_seed_hex")), v.input.str("server_id"),
                LocalSyncStore(db, ADMIN_ID, clock), clock,
            )
            val draft = ra.prepare().ok()
            assertEquals(v.expected.str("confirm_code"), draft.confirmCode, v.id)
            assertEquals(v.input.long("head_seq"), draft.headSeq)
            assertEquals(RestoreChecklist.items().map { it.kind }, draft.checklist.map { it.kind })
            if (v.expected["signature_verifies"] != true) continue
            val out = ra.declare(draft, draft.confirmCode, checklistAcknowledged = true).ok()
            assertEquals(declaredAt, out.declaration.declaredAt, v.id)
            assertEquals(v.expected.str("signature_b64"), Base64.encode(out.declaration.sig), "${v.id}: 署名がベクタと一致する")
            assertTrue(srv.declarations.single().contains("\"sig\":\"${v.expected.str("signature_b64")}\""))
            db.close()
        }
    }

    @Test
    fun checklistCoversRolledBackAdminOperationsAndLateMembers() {
        val kinds = RestoreChecklist.items().map { it.kind }.toSet()
        assertEquals(
            setOf(
                RestoreCheckKind.REVOKED_DEVICES, RestoreCheckKind.PASSWORD_CHANGES, RestoreCheckKind.RECOVERY_CODE_CHANGES,
                RestoreCheckKind.MEMBERS_JOINED_AFTER, RestoreCheckKind.DEVICES_ENROLLED_AFTER,
            ),
            kinds,
        )
        assertTrue(RestoreChecklist.items().all { it.title.isNotBlank() && it.detail.isNotBlank() })
    }

    @Test
    fun clientAndServerBothRefuseNonAdmins() = runSync {
        val v = vectors.first()
        val srv = FakeAdminServer()
        srv.serverId = v.input.str("server_id")
        srv.restoreJson = restoreJson(v)
        val db = LocalDb.open(createSqlDriver(TestDirs.newTempDir(), "gk.db"), { "bak-$it.db" })
        val clock = ManualClock(1_800_000_000_000)
        val store = LocalSyncStore(db, CAROL_ID, clock)
        val seed = hex(v.input.str("admin_sign_seed_hex"))
        // クライアントの判定
        val member = RestoreAdmin(srv.api(CAROL_DEV), MemberRole.MEMBER, null, srv.serverId, store, clock)
        assertEquals(AdminError.NotAdmin, member.prepare().err())
        assertEquals(0, srv.requests.size)
        // クライアントの判定を偽っても、サーバーが 403 not_admin
        val bypass = RestoreAdmin(srv.api(CAROL_DEV), MemberRole.ADMIN, seed, srv.serverId, store, clock)
        assertEquals(AdminError.NotAdmin, bypass.prepare().err())
        assertTrue(srv.declarations.isEmpty())
        // 端末の固定値と違うサーバー
        val other = RestoreAdmin(srv.api(ADMIN_DEV), MemberRole.ADMIN, seed, "f1ddb90a1cce44917d558e2634f55e5f", store, clock)
        assertEquals(AdminError.ServerIdMismatch, other.prepare().err())
        db.close()
    }
}
