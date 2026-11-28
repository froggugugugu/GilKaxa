package gkx.platform

import kotlin.test.Test
import kotlin.test.assertEquals

class ModuleTest {
    @Test
    fun moduleIsWired() {
        assertEquals("platform", PlatformModule.NAME)
    }
}
