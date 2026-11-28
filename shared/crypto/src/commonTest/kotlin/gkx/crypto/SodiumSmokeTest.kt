package gkx.crypto

import gkx.testvectors.Rfc8032
import gkx.testvectors.hexToBytes
import gkx.testvectors.toHex
import kotlin.test.Test
import kotlin.test.assertEquals

class SodiumSmokeTest {
    @Test
    fun initSucceedsAndIsIdempotent() {
        Sodium.init()
        Sodium.init()
    }

    /** RFC 8032 §7.1 TEST 1(空メッセージ)。 */
    @Test
    fun ed25519Rfc8032Test1() {
        val v = Rfc8032.TEST1
        val (pk, sig) = Sodium.ed25519SignWithSeed(v.seed.hexToBytes(), v.message.hexToBytes())
        assertEquals(v.publicKey, pk.toHex())
        assertEquals(v.signature, sig.toHex())
    }
}
