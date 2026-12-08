package gkx.platform

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** 注入した Clock / Random で決定論的に動くことの確認(T31 受け入れ条件)。 */
class ClockRandomTest {
    /** Clock と RandomSource だけに依存する小さな利用側(決定論性を確かめる題材)。 */
    private class IdGenerator(private val clock: Clock, private val random: RandomSource) {
        fun next(): String = "${clock.nowEpochMillis()}-${random.nextBytes(4).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }}"
    }

    @Test
    fun manualClockIsDeterministic() {
        val clock = ManualClock(1_000)
        assertEquals(1_000, clock.nowEpochMillis())
        clock.advanceBy(250)
        assertEquals(1_250, clock.nowEpochMillis())
        clock.set(5)
        assertEquals(5, clock.nowEpochMillis())
        assertFailsWith<IllegalArgumentException> { clock.advanceBy(-1) }
    }

    @Test
    fun seededRandomReproducesSameSequence() {
        val a = SeededRandomSource(42)
        val b = SeededRandomSource(42)
        assertContentEquals(a.nextBytes(16), b.nextBytes(16))
        assertEquals(a.nextLong(), b.nextLong())
        assertNotEquals(SeededRandomSource(1).nextLong(), SeededRandomSource(2).nextLong())
    }

    @Test
    fun injectedDependenciesYieldReproducibleOutput() {
        val first = IdGenerator(ManualClock(10), SeededRandomSource(7))
        val second = IdGenerator(ManualClock(10), SeededRandomSource(7))
        assertEquals(first.next(), second.next())
        assertEquals(first.next(), second.next())
    }

    @Test
    fun systemClockReturnsPlausibleTime() {
        // 2020-01-01 以降
        assertTrue(SystemClock.nowEpochMillis() > 1_577_836_800_000)
    }

    @Test
    fun defaultRandomReturnsRequestedSize() {
        assertEquals(32, NonCryptoRandomSource.nextBytes(32).size)
    }

    @Test
    fun osCryptoIsInterfaceOnlyInM1() {
        val crypto = platformOsCrypto()
        assertFailsWith<UnsupportedOperationException> { crypto.es256Sign("k", ByteArray(1)) }
        assertFailsWith<UnsupportedOperationException> { crypto.hmacSha256("k", ByteArray(1)) }
        assertFailsWith<UnsupportedOperationException> { crypto.es256PublicKey("k") }
    }
}
