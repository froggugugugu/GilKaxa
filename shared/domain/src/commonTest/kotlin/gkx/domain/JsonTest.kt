package gkx.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class JsonTest {
    @Test
    fun parsesProtocolVectorFiles() {
        for (f in listOf(VectorFiles.itemAead, VectorFiles.rollbackDetection, VectorFiles.versionSequence, VectorFiles.seal, VectorFiles.eWrap)) {
            Json.parse(f)
        }
    }

    @Test
    fun stringifyRoundTrip() {
        val s = """{"a":[1,-2.5e+3,true,false,null],"b":{"c":"\u0041\n\"\\ 例 😀"}}"""
        val v = Json.parse(s)
        assertEquals(v, Json.parse(Json.stringify(v)))
    }

    @Test
    fun rejectsMalformed() {
        for (bad in listOf("", "{", "[1,]", "{\"a\":1,}", "01", "1.", "-", "\"\\u12\"", "tru", "{\"a\" 1}", "[1 2]", "'a'")) {
            assertFailsWith<JsonException>(bad) { Json.parse(bad) }
        }
    }
}
