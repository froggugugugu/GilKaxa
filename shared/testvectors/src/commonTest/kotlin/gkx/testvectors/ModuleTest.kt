package gkx.testvectors

import kotlin.test.Test
import kotlin.test.assertEquals

class ModuleTest {
    @Test
    fun moduleIsWired() {
        assertEquals("testvectors", TestvectorsModule.NAME)
    }
}
