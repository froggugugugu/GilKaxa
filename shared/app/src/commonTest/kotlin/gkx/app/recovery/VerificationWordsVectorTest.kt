package gkx.app.recovery

import gkx.app.AppVectorFiles
import gkx.sync.Json
import gkx.sync.list
import gkx.sync.obj
import gkx.sync.str
import kotlin.test.Test
import kotlin.test.assertEquals

/** `protocol/vectors/family_recovery_complete.json` の `verification_words`(5 件)で照合の文字列を確かめる。 */
class VerificationWordsVectorTest {
    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    @Test
    fun wordsMatchVectorsAndDifferPerInput() {
        val seen = HashSet<String>()
        for (raw in Json.parse(AppVectorFiles.familyRecoveryComplete).obj("v")["vectors"].list("vectors")) {
            val v = raw.obj("vec")
            if (v.str("mode") != "verification_words") continue
            val i = v["input"].obj("input")
            val e = v["expected"].obj("expected")
            val words = VerificationWords.words(i.str("server_id"), i.str("member_id"), i.str("request_id"), hex(i.str("ephemeral_pk_hex")))
            assertEquals(e["words"].list("words").map { it as String }, words, v.str("id"))
            assertEquals(
                e.str("display"),
                VerificationWords.display(i.str("server_id"), i.str("member_id"), i.str("request_id"), hex(i.str("ephemeral_pk_hex"))),
                v.str("id"),
            )
            seen += e.str("display")
        }
        assertEquals(5, seen.size, "入力のどれか 1 つが違えば語も違う")
    }
}
