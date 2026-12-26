package gkx.sync

import gkx.crypto.SignedMessages
import gkx.crypto.Signer
import gkx.domain.RestoreRejectReason
import gkx.platform.ManualClock
import kotlinx.coroutines.runBlocking
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * 差し込み口 [RestoreDeclarationVerifier] を crypto の実体(T74 で app 層が作るものと同じ形)で繋ぎ、
 * ベクタ `restore_declaration.json` の本物の署名で同期エンジンが受け入れ・拒否することを確かめる(JVM のみ。libsodium)。
 */
@OptIn(ExperimentalEncodingApi::class)
class RestoreCryptoVerifierTest {
    private fun vector(id: String) =
        Json.parse(VectorFiles.restoreDeclaration).obj("v")["vectors"].list("vectors").map { it.obj("vec") }.first { it.str("id") == id }

    private fun verifier(ak: ByteArray) = RestoreDeclarationVerifier { d ->
        try {
            Signer.verify(d.sig, SignedMessages.restoreDeclaration(d.serverId, d.restoreId, d.baseRestoreId, d.headSeq, d.declaredAt), ak)
        } catch (e: IllegalArgumentException) {
            false
        }
    }

    private fun run(tamper: (String) -> String): SyncReport = runBlocking {
        val v = vector("restore-first")
        val input = v["input"].obj("input")
        val expected = v["expected"].obj("expected")
        val ak = hex(expected.str("admin_sign_pk_hex"))
        val server = MockServer()
        server.serverId = input.str("server_id")
        repeat(input.long("head_seq").toInt()) { server.serverPut("dev-x", item(it + 1), 0, FakeBlob.seal("s$it", 1)) }
        server.restoreId = input.str("restore_id")
        server.declaration = tamper(
            server.declarationJson(
                restoreId = input.str("restore_id"), baseRestoreId = input.str("base_restore_id"), headSeq = input.long("head_seq"),
                declaredAt = input.long("declared_at"), serverId = input.str("server_id"), sig = Base64.decode(expected.str("signature_b64")),
            ),
        )
        val store = MemoryStore()
        store.cursorValue = 400
        store.restore = RestoreSyncState(input.str("base_restore_id"), 0, 1_790_000_000, input.str("base_restore_id"))
        val clock = ManualClock(1_795_000_600_000)
        val engine = SyncEngine(
            ApiClient(server, RecordingSigner("dev-a"), CountingNonces(), clock), store, clock, FakeRebaser,
            RestoreGuard(input.str("server_id"), verifier(ak)),
        )
        engine.syncOnce()
    }

    @Test
    fun genuineAdminSignatureIsAccepted() {
        val r = run { it }
        assertIs<SyncStatus.Idle>(r.status, "warnings=${r.warnings}")
    }

    @Test
    fun tamperedHeadSeqBreaksTheSignature() {
        // 署名はそのまま、head_seq を書き換えた宣言(宣言より古い状態に見せかける攻撃の準備)
        val r = run { it.replace("\"head_seq\":100", "\"head_seq\":99") }
        assertEquals(RestoreRejectReason.BAD_SIGNATURE, assertIs<SyncStatus.RollbackSuspected>(r.status).kind)
    }
}
