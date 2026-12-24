@file:OptIn(ExperimentalForeignApi::class)

package gkx.crypto

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import platform.CoreCrypto.CCHmac
import platform.CoreCrypto.CC_SHA1_DIGEST_LENGTH
import platform.CoreCrypto.CC_SHA256_DIGEST_LENGTH
import platform.CoreCrypto.CC_SHA512_DIGEST_LENGTH
import platform.CoreCrypto.kCCHmacAlgSHA1
import platform.CoreCrypto.kCCHmacAlgSHA256
import platform.CoreCrypto.kCCHmacAlgSHA512

internal actual object OsMac {
    actual fun hmac(algorithm: OtpAlgorithm, key: ByteArray, message: ByteArray): ByteArray {
        // addressOf(0) は空の配列で範囲外になる(development-patterns §8)
        require(key.isNotEmpty() && message.isNotEmpty()) { "鍵とメッセージは 1 バイト以上" }
        val (alg, len) = when (algorithm) {
            OtpAlgorithm.SHA1 -> kCCHmacAlgSHA1 to CC_SHA1_DIGEST_LENGTH
            OtpAlgorithm.SHA256 -> kCCHmacAlgSHA256 to CC_SHA256_DIGEST_LENGTH
            OtpAlgorithm.SHA512 -> kCCHmacAlgSHA512 to CC_SHA512_DIGEST_LENGTH
        }
        val out = ByteArray(len)
        key.usePinned { k ->
            message.usePinned { m ->
                out.usePinned { o ->
                    CCHmac(alg, k.addressOf(0), key.size.convert(), m.addressOf(0), message.size.convert(), o.addressOf(0))
                }
            }
        }
        return out
    }
}
