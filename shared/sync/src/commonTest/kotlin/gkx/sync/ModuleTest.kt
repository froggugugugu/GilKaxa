package gkx.sync

import kotlin.test.Test
import kotlin.test.assertEquals

class ModuleTest {
    @Test
    fun moduleIsWired() {
        assertEquals("sync", SyncModule.NAME)
    }
}
