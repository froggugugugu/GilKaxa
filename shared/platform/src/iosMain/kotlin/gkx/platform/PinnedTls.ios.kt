@file:OptIn(ExperimentalForeignApi::class, ExperimentalEncodingApi::class, kotlinx.cinterop.BetaInteropApi::class)

package gkx.platform

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.refTo
import kotlinx.cinterop.toCValues
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.get
import platform.Foundation.CFBridgingRelease
import platform.Foundation.CFBridgingRetain
import platform.CoreFoundation.CFDataRef
import platform.Foundation.NSData
import platform.Foundation.serverTrust
import platform.Foundation.NSURLAuthenticationMethodServerTrust
import platform.Foundation.NSURLCredential
import platform.Foundation.NSURLSessionAuthChallengeCancelAuthenticationChallenge
import platform.Foundation.NSURLSessionAuthChallengePerformDefaultHandling
import platform.Foundation.NSURLSessionAuthChallengeUseCredential
import platform.Foundation.create
import platform.Foundation.credentialForTrust
import platform.Security.SecCertificateCopyKey
import platform.Security.SecCertificateCreateWithData
import platform.Security.SecCertificateRef
import platform.Security.SecKeyCopyExternalRepresentation
import platform.Security.SecTrustGetCertificateAtIndex
import platform.posix.uint8_tVar
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * P-256(secp256r1)の SubjectPublicKeyInfo の固定前置(DER 26 バイト)。SecKey の外部表現は生の点(0x04 ‖ X ‖ Y、65 バイト)なので、
 * これを前置すると証明書の SPKI DER と同じになる。M1 のサーバー鍵は ECDSA P-256(spike と同じ)。
 */
private val P256_SPKI_PREFIX = byteArrayOf(
    0x30, 0x59, 0x30, 0x13, 0x06, 0x07, 0x2a, 0x86.toByte(), 0x48, 0xce.toByte(), 0x3d, 0x02, 0x01,
    0x06, 0x08, 0x2a, 0x86.toByte(), 0x48, 0xce.toByte(), 0x3d, 0x03, 0x01, 0x07, 0x03, 0x42, 0x00,
)

private fun ByteArray.toNSData(): NSData = usePinned { NSData.create(bytes = if (isEmpty()) null else it.addressOf(0), length = size.toULong()) }

private fun NSData.toByteArray(): ByteArray = if (length.toInt() == 0) ByteArray(0) else bytes!!.readBytes(length.toInt())

/**
 * 証明書の SPKI 指紋(SPKI DER の SHA-256 の標準 Base64)。P-256 以外の鍵(RSA など)は null(= 固定できない → 拒否)。
 */
internal fun spkiFingerprintOf(cert: SecCertificateRef, sha256: Sha256): String? {
    val key = SecCertificateCopyKey(cert) ?: return null
    val rep: CFDataRef = SecKeyCopyExternalRepresentation(key, null) ?: return null
    val raw = (CFBridgingRelease(rep) as NSData).toByteArray()
    if (raw.size != 65 || raw[0] != 0x04.toByte()) return null
    return Base64.encode(sha256.digest(P256_SPKI_PREFIX + raw))
}

/** 証明書(DER)から指紋を求める(テスト・QR 検証用)。 */
fun spkiFingerprintFromCertificateDer(der: ByteArray, sha256: Sha256): String? {
    val cfData = CFBridgingRetain(der.toNSData()) ?: return null
    val cert = SecCertificateCreateWithData(null, cfData.reinterpret()) ?: run {
        CFBridgingRelease(cfData)
        return null
    }
    val fp = spkiFingerprintOf(cert, sha256)
    CFBridgingRelease(cfData)
    platform.CoreFoundation.CFRelease(cert)
    return fp
}

internal actual fun createPinnedHook(expectedFingerprint: String, sha256: Sha256, onMismatch: () -> Unit): TlsHook =
    DarwinEngineHook {
        handleChallenge { _, _, challenge, completionHandler ->
            val space = challenge.protectionSpace
            val trust = space.serverTrust
            if (space.authenticationMethod != NSURLAuthenticationMethodServerTrust || trust == null) {
                completionHandler(NSURLSessionAuthChallengePerformDefaultHandling, null)
            } else {
                val leaf = SecTrustGetCertificateAtIndex(trust, 0)
                val actual = leaf?.let { spkiFingerprintOf(it, sha256) }
                if (actual != null && actual == expectedFingerprint) {
                    // 指紋が一致したら、システム CA の評価結果に関係なく受け入れる
                    completionHandler(NSURLSessionAuthChallengeUseCredential, NSURLCredential.credentialForTrust(trust))
                } else {
                    onMismatch()
                    completionHandler(NSURLSessionAuthChallengeCancelAuthenticationChallenge, null)
                }
            }
        }
    }
