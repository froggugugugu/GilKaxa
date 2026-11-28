package gkx.sync

import gkx.domain.VaultRole
import gkx.platform.ManualClock
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * `version_sequence.json` の操作列を、`ApiClient` → 模擬サーバー(`VersionLedger`)に通して
 * 状態・版・seq・409 の最新版・最終履歴が一致することを確かめる(付録 B.3)。
 */
class VersionSequenceVectorTest {
    @Test
    fun allScenariosMatchThroughApiClient() = runTest {
        val scenarios = Json.parse(VectorFiles.versionSequence).obj("v")["vectors"].list("vectors").map { it.obj("s") }
        assertEquals(5, scenarios.size)
        for (sc in scenarios) {
            val id = sc.str("id")
            // ベクタのアイテム名はラベル。API は正規形の UUID しか受けないので対応付ける
            val ids = HashMap<String, String>()
            fun idOf(label: String) = ids.getOrPut(label) { item(ids.size + 1) }
            val server = MockServer()
            server.roles["editor"] = VaultRole.EDITOR
            server.roles["viewer"] = VaultRole.VIEWER
            val clients = listOf("editor", "viewer").associateWith {
                ApiClient(server, RecordingSigner(it), CountingNonces(), ManualClock(0))
            }
            for ((n, st) in sc["input"].obj("input")["steps"].list("steps").map { it.obj("step") }.withIndex()) {
                val api = clients.getValue(st.str("actor_role"))
                val item = idOf(st.str("item"))
                val exp = st["expected"].obj("expected")
                val where = "$id step ${n + 1}"
                val base = st.long("base_version")
                val r = if (st.str("op") == "put") api.putItem(VAULT, item, base, hex(st.str("blob_hex"))) else api.deleteItem(VAULT, item, base)
                when (exp.long("status").toInt()) {
                    200 -> {
                        val ok = (r as ApiResult.Ok).value
                        assertEquals(exp.long("version"), ok.version, where)
                        assertEquals(exp.long("seq"), ok.seq, where)
                    }
                    409 -> {
                        val latest = ((r as ApiResult.Failure).error as ApiError.Conflict).latest
                        val l = exp["latest"].obj("latest")
                        assertEquals(l.long("version"), latest.version, where)
                        assertEquals(l.long("seq"), latest.seq, where)
                        assertEquals(l.str("blob_hex"), latest.blob.toHex(), where)
                        assertEquals(l.bool("deleted"), latest.deleted, where)
                    }
                    403 -> assertEquals(ApiError.Forbidden(exp.str("error_code")), (r as ApiResult.Failure).error, where)
                    404 -> assertEquals(ApiError.NotFound, (r as ApiResult.Failure).error, where)
                    else -> error("未対応の status: $where")
                }
            }
            val expected = sc["expected"].obj("expected")
            assertEquals(expected.long("final_seq"), server.ledger.seq, id)
            val editor = clients.getValue("editor")
            for ((item, hist) in expected["histories"].obj("histories")) {
                val got = (editor.itemVersions(VAULT, idOf(item)) as ApiResult.Ok).value.map { it.version }
                val want = hist.list("h").map { it.obj("e") }
                assertEquals(want.map { it.long("version") }, got.map { it.version }, "$id $item versions")
                assertEquals(want.map { it.long("seq") }, got.map { it.seq }, "$id $item seqs")
                assertEquals(want.map { it.str("blob_hex") }, got.map { it.blob.toHex() }, "$id $item blobs")
                assertEquals(want.map { it.bool("deleted") }, got.map { it.deleted }, "$id $item deleted")
            }
        }
    }
}
