package gkx.sync.interop

import gkx.app.admin.ApprovalMessage
import gkx.app.device.DeviceKeyVault
import gkx.app.device.DeviceRequestSigner
import gkx.crypto.SignedMessages
import gkx.crypto.Signer
import gkx.sync.Json
import gkx.sync.list
import gkx.sync.long
import gkx.sync.obj
import gkx.sync.str
import java.io.File
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Assume.assumeTrue

/**
 * Kotlin ↔ Go の署名の相互確認(T39)。`make interop-test` が GKX_INTEROP_DIR を渡し、順に:
 * 1. Go(`server/internal/auth` の TestInteropEmit)が `go_signatures.json` を作る
 * 2. このテストが Go の署名を Kotlin で検証し、Kotlin 側の署名を `kotlin_signatures.json` に書く
 * 3. Go(TestInteropVerify)が Kotlin の署名をサーバーの検証コードで検証する
 * 鍵・時刻・nonce は固定(決定論)。GKX_INTEROP_DIR が無い(単体で走らせた)ときは Skip する。
 */
@OptIn(ExperimentalEncodingApi::class)
class SignatureInteropTest {
    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun seed(b: Int) = ByteArray(32) { b.toByte() }

    /** 固定の種から署名するだけの端末鍵置き場(本番の [DeviceRequestSigner] の経路をそのまま通すため)。 */
    private class FixedVault(private val seed: ByteArray) : DeviceKeyVault {
        override fun createKey(deviceId: String): ByteArray = Signer.keyPairFromSeed(seed).publicKey
        override fun contains(deviceId: String) = true
        override fun sign(deviceId: String, message: ByteArray): ByteArray = Signer.signWithSeed(message, seed)
        override fun remove(deviceId: String) = Unit
    }

    @Test
    fun goSignaturesVerifyInKotlinAndKotlinSignaturesAreWrittenForGo() {
        val dir = System.getenv("GKX_INTEROP_DIR")
        assumeTrue("GKX_INTEROP_DIR が無いので Skip(make interop-test から実行すると Go との署名交換まで行う)", !dir.isNullOrEmpty())
        val goFile = File(dir, "go_signatures.json")
        assumeTrue("go_signatures.json が無いので Skip(make interop-test が先に Go の emit を実行する)", goFile.exists())

        // ---- Go が作った署名を Kotlin で検証する ----
        val cases = Json.parse(goFile.readText()).obj("file")["cases"].list("cases").map { it.obj("case") }
        assertEquals("go", Json.parse(goFile.readText()).obj("file").str("producer"))
        val kinds = HashMap<String, Int>()
        for (c in cases) {
            val kind = c.str("kind")
            kinds[kind] = (kinds[kind] ?: 0) + 1
            val pk = hex(c.str("signer_pk_hex"))
            val sig = Base64.decode(c.str("signature_b64"))
            val msg = when (kind) {
                "request" -> SignedMessages.requestCanonical(
                    c.str("method"), c.str("path_and_query"), Base64.decode(c.str("body_b64")), c.long("ts"), c.str("nonce_b64"), c.long("proto").toInt(),
                )
                "enroll" -> SignedMessages.enrollDevice(c.str("member_id"), c.str("challenge_b64"), c.str("device_id"), c.str("device_sign_pk_b64"))
                "approve" -> ApprovalMessage.build(c.str("member_id"), hex(c.str("personal_pk_hex")))
                else -> error("未知の kind: $kind")
            }
            assertEquals(c.str("message_hex"), hex(msg), "${c.str("id")}: 署名対象が Go と一致")
            assertTrue(Signer.verify(sig, msg, pk), "${c.str("id")}: Go の署名を Kotlin が検証できる")
            assertFalse(Signer.verify(sig.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }, msg, pk), "${c.str("id")}: 改ざんは失敗")
        }
        assertEquals(mapOf("request" to 3, "enroll" to 1, "approve" to 1), kinds)

        // ---- Kotlin が作った署名を書き出す(Go が検証する) ----
        fun b64(b: ByteArray) = Base64.encode(b)
        fun q(s: String) = Json.quote(s)
        val deviceSeed = seed(0x4a)
        val devicePk = Signer.keyPairFromSeed(deviceSeed).publicKey
        val authSeed = seed(0x4b)
        val adminSeed = seed(0x4c)
        val memberId = "aaaaaaaa-1111-4222-8333-444444444444"
        val deviceId = "bbbbbbbb-5555-4666-8777-888888888888"
        val nonce = b64(ByteArray(16) { 0x2b })
        val signer = DeviceRequestSigner(deviceId, FixedVault(deviceSeed))
        val out = ArrayList<String>()
        val reqs = listOf(
            Triple("kt-get-sync", "GET", "/v1/sync?since=12&limit=200") to ByteArray(0),
            Triple("kt-put-item", "PUT", "/v1/vaults/aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee/items/ffffffff-0000-4111-8222-333333333333") to
                """{"base_version":0,"blob":"${b64("暗号文を模した値".encodeToByteArray())}"}""".encodeToByteArray(),
            Triple("kt-delete-item", "DELETE", "/v1/vaults/aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee/items/ffffffff-0000-4111-8222-333333333333?base_version=2") to ByteArray(0),
        )
        reqs.forEachIndexed { i, (head, body) ->
            val (id, method, path) = head
            val ts = 1795100000L + i
            val canon = SignedMessages.requestCanonical(method, path, body, ts, nonce, 1)
            val sig = signer.sign(method, path, body, ts, nonce, 1) // ApiClient が使う経路そのもの
            assertTrue(Signer.verify(sig, canon, devicePk))
            out += """{"id":${q(id)},"kind":"request","method":${q(method)},"path_and_query":${q(path)},"body_b64":${q(b64(body))},"ts":$ts,"nonce_b64":${q(nonce)},""" +
                """"proto":1,"device_id":${q(deviceId)},"canonical_hex":${q(hex(canon))},"signer_pk_hex":${q(hex(devicePk))},"signature_b64":${q(b64(sig))},"message_hex":${q(hex(canon))}}"""
        }
        val challenge = b64(ByteArray(32) { 0x34 })
        val enroll = SignedMessages.enrollDevice(memberId, challenge, deviceId, b64(devicePk))
        val authPk = Signer.keyPairFromSeed(authSeed).publicKey
        out += """{"id":"kt-enroll","kind":"enroll","member_id":${q(memberId)},"challenge_b64":${q(challenge)},"device_id":${q(deviceId)},"device_sign_pk_b64":${q(b64(devicePk))},""" +
            """"signer_pk_hex":${q(hex(authPk))},"signature_b64":${q(b64(Signer.signWithSeed(enroll, authSeed)))},"message_hex":${q(hex(enroll))}}"""
        val personalPk = ByteArray(32) { (0x60 + it).toByte() }
        val approve = ApprovalMessage.build(memberId, personalPk)
        val adminPk = Signer.keyPairFromSeed(adminSeed).publicKey
        val approveSig = Signer.signWithSeed(approve, adminSeed)
        assertTrue(ApprovalMessage.verify(approveSig, memberId, personalPk, adminPk))
        out += """{"id":"kt-approve","kind":"approve","member_id":${q(memberId)},"personal_pk_hex":${q(hex(personalPk))},"signer_pk_hex":${q(hex(adminPk))},""" +
            """"signature_b64":${q(b64(approveSig))},"message_hex":${q(hex(approve))}}"""
        File(dir, "kotlin_signatures.json").writeText("""{"producer":"kotlin","cases":[${out.joinToString(",\n")}]}""" + "\n")
        assertContentEquals(devicePk, Signer.keyPairFromSeed(deviceSeed).publicKey)
    }
}
