package gkx.app.onboarding

import gkx.app.common.Percent
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class InviteQrTest {
    private fun ok(text: String) = (InviteQrParser.parse(text) as InviteQrResult.Ok).qr
    private fun reason(text: String) = (InviteQrParser.parse(text) as InviteQrResult.Invalid).reason

    @Test
    fun parsesServerGeneratedAdminInvite() {
        val qr = ok(inviteQr("admin"))
        assertEquals("https://gk.example.ts.net/", qr.serverUrl)
        assertEquals(FP, qr.fingerprint)
        assertEquals("srv-1", qr.serverId)
        assertEquals(TOKEN, qr.token)
        assertEquals(InviteRole.ADMIN, qr.role)
        assertNull(qr.adminSignPk)
    }

    @Test
    fun memberInviteCarriesAdminSignKey() {
        val ak = ByteArray(32) { it.toByte() }
        val qr = ok(inviteQr("member", ak = ak))
        assertEquals(InviteRole.MEMBER, qr.role)
        assertContentEquals(ak, qr.adminSignPk)
    }

    @Test
    fun memberInviteWithoutOrWithBadAdminKeyIsRejected() {
        assertEquals(InviteQrError.MISSING_ADMIN_KEY, reason(inviteQr("member")))
        assertEquals(InviteQrError.INVALID_ADMIN_KEY, reason(inviteQr("member", ak = ByteArray(31))))
    }

    @Test
    fun unknownVersionIsRejected() {
        assertEquals(InviteQrError.UNSUPPORTED_VERSION, reason(inviteQr().replace("v=1", "v=2")))
        assertEquals(InviteQrError.MALFORMED, reason(inviteQr().replace("&v=1", "")))
    }

    @Test
    fun missingOrBrokenFingerprintIsRejected() {
        assertEquals(InviteQrError.MISSING_FINGERPRINT, reason(inviteQr().replace("fp=${urlEnc(FP)}&", "")))
        assertEquals(InviteQrError.INVALID_FINGERPRINT, reason(inviteQr(fp = "short")))
        assertEquals(InviteQrError.MISSING_FINGERPRINT, reason(inviteQr().replace(urlEnc(FP), "")))
    }

    @Test
    fun malformedInputsAreRejected() {
        assertEquals(InviteQrError.NOT_AN_INVITE, reason("https://example.com"))
        assertEquals(InviteQrError.NOT_AN_INVITE, reason(""))
        assertEquals(InviteQrError.MALFORMED, reason("gkx://invite?"))
        assertEquals(InviteQrError.MALFORMED, reason("gkx://invite?v=1&v=1"), "重複キーは曖昧なので拒否")
        assertEquals(InviteQrError.MALFORMED, reason("gkx://invite?v=1&u"))
        assertEquals(InviteQrError.MALFORMED, reason("gkx://invite?v=%ZZ"))
        assertEquals(InviteQrError.INVALID_SERVER_URL, reason(inviteQr().replace("https%3A", "http%3A")))
        assertEquals(InviteQrError.INVALID_TOKEN, reason(inviteQr(token = "short")))
        assertEquals(InviteQrError.INVALID_ROLE, reason(inviteQr(role = "root")))
        assertEquals(InviteQrError.MISSING_SERVER_ID, reason(inviteQr().replace("sid=srv-1&", "")))
        assertEquals(InviteQrError.MISSING_TOKEN, reason(inviteQr().replace("t=$TOKEN&", "")))
    }

    @Test
    fun tokenIsRedactedInToString() {
        assertEquals(false, ok(inviteQr()).toString().contains(TOKEN))
        assertIs<InviteQrResult.Ok>(InviteQrParser.parse("  " + inviteQr() + "\n"))
    }

    @Test
    fun percentRoundTrip() {
        val s = "https://例.example/a b?x=1&y=+"
        assertEquals(s, Percent.decode(Percent.encode(s)))
    }
}
