package gkx.platform

import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

class HttpEngineCommonTest {
    @Test
    fun createsClientWithDefaultOptions() {
        val client = createHttpClient()
        assertNotNull(client.engine)
        client.close()
    }

    @Test
    fun rejectsHookFromAnotherPlatform() {
        val foreign = object : TlsHook {}
        assertFailsWith<IllegalArgumentException> { createHttpClient(HttpEngineOptions(tlsHook = foreign)) }
    }
}
