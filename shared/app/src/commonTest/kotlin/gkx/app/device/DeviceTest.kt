package gkx.app.device

import gkx.crypto.SignedMessages
import gkx.crypto.Signer
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalEncodingApi::class)
class DeviceTest {
    @Test
    fun signerSignsRequestCanonicalWithDeviceKey() {
        val vault = MemoryDeviceKeyVault()
        val pk = vault.createKey("dev-1")
        val signer = DeviceRequestSigner("dev-1", vault)
        val body = "{\"a\":1}".encodeToByteArray()
        val sig = signer.sign("POST", "/v1/x?y=1", body, 1_800_000_000L, "bm9uY2U=", 1)
        val msg = SignedMessages.requestCanonical("POST", "/v1/x?y=1", body, 1_800_000_000L, "bm9uY2U=", 1)
        assertTrue(Signer.verify(sig, msg, pk))
        assertFalse(Signer.verify(sig, SignedMessages.requestCanonical("POST", "/v1/x?y=2", body, 1_800_000_000L, "bm9uY2U=", 1), pk))
    }

    @Test
    fun vaultLifecycle() {
        val vault = MemoryDeviceKeyVault()
        vault.createKey("d")
        assertTrue(vault.contains("d"))
        assertFailsWith<IllegalStateException> { vault.createKey("d") }
        vault.remove("d")
        assertFalse(vault.contains("d"))
        assertFailsWith<IllegalStateException> { vault.sign("d", ByteArray(1)) }
        vault.remove("d") // 無くてもよい
    }

    @Test
    fun nonceIs16RandomBytesAs24CharBase64() {
        val n = RandomNonceSource()
        val a = n.newNonceB64()
        assertEquals(24, a.length)
        assertEquals(16, Base64.decode(a).size)
        assertNotEquals(a, n.newNonceB64())
    }
}
