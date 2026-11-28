package gkx.domain

import kotlin.test.Test
import kotlin.test.assertEquals

class ModuleTest {
    @Test
    fun moduleIsWired() {
        assertEquals("domain", DomainModule.NAME)
    }
}
