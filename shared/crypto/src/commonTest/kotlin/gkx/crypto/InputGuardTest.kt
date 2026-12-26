package gkx.crypto

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** レビュー指摘(SHOULD 1〜3): 公開関数の長さ検査、KDF パラメータの方針、libsodium の版。 */
class InputGuardTest {
    @Test
    fun x25519RejectsWrongKeyLengths() {
        for (n in listOf(0, 1, 31, 33)) {
            assertFailsWith<IllegalArgumentException>("base $n") { X25519.scalarMultBase(ByteArray(n) { 1 }) }
            assertFailsWith<IllegalArgumentException>("sk $n") { X25519.scalarMult(ByteArray(n) { 1 }, ByteArray(32) { 9 }) }
            assertFailsWith<IllegalArgumentException>("pk $n") { X25519.scalarMult(ByteArray(32) { 1 }, ByteArray(n) { 9 }) }
            assertFailsWith<IllegalArgumentException>("publicKeyOf $n") { SealedBox.publicKeyOf(ByteArray(n)) }
            assertFailsWith<IllegalArgumentException>("seal $n") { SealedBox.seal(byteArrayOf(1), ByteArray(n)) }
            assertFailsWith<IllegalArgumentException>("open $n") { SealedBox.open(ByteArray(60), ByteArray(n), ByteArray(32)) }
        }
        assertEquals(32, X25519.scalarMultBase(ByteArray(32) { 1 }).size)
    }

    @Test
    fun accountKeyRejectsEmptyOrShortSecretKeyX() {
        val k1 = ByteArray(32) { 3 }
        // 空の SKx は「鍵なし BLAKE2b」になり、SK を知らなくても AK を計算できてしまう
        for (n in listOf(0, 16, 31, 33, 64)) {
            assertFailsWith<IllegalArgumentException>("skx $n") { Kdf.accountKey(ByteArray(n) { 1 }, k1) }
            assertFailsWith<IllegalArgumentException>("k1 $n") { Kdf.accountKey(ByteArray(32) { 1 }, ByteArray(n)) }
            assertFailsWith<IllegalArgumentException>("ak $n") { Kdf.wrapKey(ByteArray(n)) }
            assertFailsWith<IllegalArgumentException>("ak $n") { Kdf.authSeed(ByteArray(n)) }
            assertFailsWith<IllegalArgumentException>("rcm $n") { Kdf.recoveryWrapKey(ByteArray(n)) }
            assertFailsWith<IllegalArgumentException>("rcm $n") { Kdf.recoveryAuthSeed(ByteArray(n)) }
            assertFailsWith<IllegalArgumentException>("K_rc_wrap $n") { Kdf.recoveryEnvelopeKey(ByteArray(n), ByteArray(16) { 1 }) }
        }
        // 空や短い SK を混ぜると、SK を知らなくても包みの鍵を計算できてしまう
        for (n in listOf(0, 1, 15, 17, 32)) {
            assertFailsWith<IllegalArgumentException>("sk $n") { Kdf.recoveryEnvelopeKey(ByteArray(32) { 1 }, ByteArray(n) { 1 }) }
            assertFailsWith<IllegalArgumentException>("sk $n") { Kdf.deriveRecoveryKeys(ByteArray(16) { 1 }, ByteArray(n) { 1 }, "00000000-0000-4000-8000-000000000000") }
        }
        assertEquals(32, Kdf.accountKey(ByteArray(32) { 1 }, k1).size)
    }

    @Test
    fun kdfParamsPolicyBounds() {
        val mib = 1024L * 1024
        assertTrue(KdfParams.DEFAULT.isAcceptable())
        assertTrue(KdfParams(KdfParams.MIN_OPS_LIMIT, KdfParams.MIN_MEM_LIMIT_BYTES).isAcceptable())
        assertTrue(KdfParams(KdfParams.MAX_OPS_LIMIT, KdfParams.MAX_MEM_LIMIT_BYTES).isAcceptable())
        // 下限より弱い(格下げ)
        assertFalse(KdfParams(1UL, 256 * mib).isAcceptable())
        assertFalse(KdfParams(3UL, 64 * mib - 1).isAcceptable())
        assertFalse(KdfParams(1UL, 8192L).isAcceptable())
        assertTrue(KdfParams(1UL, 8192L).isBelowPolicyMinimum())
        assertFalse(KdfParams(1UL, 8192L).exceedsPolicyMaximum())
        // 上限を超える(端末を止める)
        assertFalse(KdfParams(11UL, 256 * mib).isAcceptable())
        assertFalse(KdfParams(3UL, 1024 * mib + 1).isAcceptable())
        assertFalse(KdfParams(ULong.MAX_VALUE, 256 * mib).isAcceptable())
        assertFalse(KdfParams(3UL, Long.MAX_VALUE).isAcceptable())
        assertTrue(KdfParams(3UL, Long.MAX_VALUE).exceedsPolicyMaximum())
        // 構築時の下限(libsodium の制約)は従来どおり
        assertFailsWith<IllegalArgumentException> { KdfParams(0UL, 256 * mib) }
        assertFailsWith<IllegalArgumentException> { KdfParams(3UL, -1L) }
    }

    @Test
    fun stretchRefusesParamsAbovePolicyMaximumWithoutRunning() {
        val pw = "pw".encodeToByteArray()
        val salt = ByteArray(16) { 1 }
        // 実行すれば数十秒〜メモリ不足になる値。即座に拒否されること
        assertFailsWith<IllegalArgumentException> { Kdf.stretch(pw, salt, KdfParams(ULong.MAX_VALUE, 64L * 1024 * 1024)) }
        assertFailsWith<IllegalArgumentException> { Kdf.stretch(pw, salt, KdfParams(3UL, 1024L * 1024 * 1024 + 1)) }
        assertFailsWith<IllegalArgumentException> {
            Kdf.deriveAccountKeys(pw, ByteArray(16), "a0c45baf-fc95-4dd3-b220-73076c133f3a", salt, KdfParams(11UL, 8192L))
        }
        // 下限未満(テスト用の軽い値)は stretch 自体は実行できる。本番の検査は isAcceptable
        assertEquals(32, Kdf.stretch(pw, salt, KdfParams(1UL, 8192L)).size)
    }

    @Test
    fun loadedLibsodiumIsTheExpectedVersion() {
        Sodium.init()
        assertEquals(EXPECTED_SODIUM_VERSION, Sodium.versionString())
        assertEquals("1.0.22", EXPECTED_SODIUM_VERSION)
    }
}
