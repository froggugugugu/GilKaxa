package gkx.storage

import kotlin.test.Test
import kotlin.test.assertEquals

class ModuleTest {
    @Test
    fun moduleIsWired() {
        assertEquals("storage", StorageModule.NAME)
    }
}
