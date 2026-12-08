package gkx.crypto

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal actual object OsMac {
    actual fun hmac(algorithm: OtpAlgorithm, key: ByteArray, message: ByteArray): ByteArray {
        val name = when (algorithm) {
            OtpAlgorithm.SHA1 -> "HmacSHA1"
            OtpAlgorithm.SHA256 -> "HmacSHA256"
            OtpAlgorithm.SHA512 -> "HmacSHA512"
        }
        return Mac.getInstance(name).apply { init(SecretKeySpec(key, name)) }.doFinal(message)
    }
}
