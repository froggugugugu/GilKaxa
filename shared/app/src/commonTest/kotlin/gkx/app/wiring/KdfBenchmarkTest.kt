package gkx.app.wiring

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class KdfBenchmarkTest {
    @Test
    fun measuresEachRoundAtTheGivenParams() {
        val samples = KdfBenchmark.measure(opsLimit = 2, memLimitMiB = 64, rounds = 2)
        assertEquals(listOf(1, 2), samples.map { it.round })
        assertTrue(samples.all { it.opsLimit == 2 && it.memLimitMiB == 64 && it.millis >= 0 })
    }

    @Test
    fun refusesParamsOutsideThePolicy() {
        assertFailsWith<IllegalArgumentException> { KdfBenchmark.measure(opsLimit = 1, memLimitMiB = 64, rounds = 1) }
        assertFailsWith<IllegalArgumentException> { KdfBenchmark.measure(opsLimit = 3, memLimitMiB = 2048, rounds = 1) }
        assertFailsWith<IllegalArgumentException> { KdfBenchmark.measure(opsLimit = 3, memLimitMiB = 64, rounds = 0) }
    }
}
