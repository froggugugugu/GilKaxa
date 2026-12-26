package gkx.platform

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PinnedTlsCommonTest {
    private class Mismatch : Exception("pin"), PinMismatch

    @Test
    fun pinMismatchInCauseChainIsAPinFailureAndUnrelatedErrorsAreNot() {
        val pin = PinnedTls("A".repeat(43) + "=", TestSha256)
        assertTrue(pin.isPinFailure(Mismatch()))
        assertTrue(pin.isPinFailure(RuntimeException("outer", IllegalStateException("mid", Mismatch()))))
        // 判定は例外ごと。前の不一致の記録を「読んで消す」ことはしないので、順序や並行で結果が入れ替わらない
        assertFalse(pin.isPinFailure(RuntimeException("別の失敗")))
        assertTrue(pin.isPinFailure(Mismatch()))
        assertFalse(pin.isPinFailure(RuntimeException("別の失敗")))
    }
}
