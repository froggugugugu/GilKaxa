package gkx.app

import kotlin.test.Test
import kotlin.test.assertEquals

class ModuleTest {
    @Test
    fun moduleIsWired() {
        assertEquals("app", AppModule.NAME)
    }
}
