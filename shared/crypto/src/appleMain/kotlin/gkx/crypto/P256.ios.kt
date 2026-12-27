@file:OptIn(ExperimentalForeignApi::class)

package gkx.crypto

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import libsodium.sodium_memzero
import platform.CoreFoundation.CFDataAppendBytes
import platform.CoreFoundation.CFDataCreate
import platform.CoreFoundation.CFDataCreateMutable
import platform.CoreFoundation.CFDataGetBytePtr
import platform.CoreFoundation.CFDataGetLength
import platform.CoreFoundation.CFDataGetMutableBytePtr
import platform.CoreFoundation.CFDataRef
import platform.CoreFoundation.CFDictionaryAddValue
import platform.CoreFoundation.CFDictionaryCreateMutable
import platform.CoreFoundation.CFMutableDataRef
import platform.CoreFoundation.CFMutableDictionaryRef
import platform.CoreFoundation.CFNumberCreate
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFStringRef
import platform.CoreFoundation.kCFNumberIntType
import platform.CoreFoundation.kCFTypeDictionaryKeyCallBacks
import platform.CoreFoundation.kCFTypeDictionaryValueCallBacks
import platform.Security.SecKeyCopyExternalRepresentation
import platform.Security.SecKeyCreateRandomKey
import platform.Security.SecKeyCreateSignature
import platform.Security.SecKeyCreateWithData
import platform.Security.SecKeyVerifySignature
import platform.Security.kSecAttrKeyClass
import platform.Security.kSecAttrKeyClassPrivate
import platform.Security.kSecAttrKeyClassPublic
import platform.Security.kSecAttrKeySizeInBits
import platform.Security.kSecAttrKeyType
import platform.Security.kSecAttrKeyTypeECSECPrimeRandom
import platform.Security.kSecKeyAlgorithmECDSASignatureMessageX962SHA256

/**
 * Security フレームワークの SecKey で P-256 を扱う。鍵は Keychain に入れない(`kSecAttrIsPermanent` を付けない)。
 * 秘密鍵の外部表現は X9.63 の並び(`04 || X || Y || K`)で、署名は X9.62 の DER。
 */
internal actual object OsP256 {
    private const val KEY_BITS = 256

    actual fun generate(): ByteArray {
        val attrs = attributes(null)
        val key = try {
            val bits = memScoped {
                val v = alloc<IntVar>()
                v.value = KEY_BITS
                CFNumberCreate(null, kCFNumberIntType, v.ptr)
            }
            checkNotNull(bits) { "領域を確保できない" }
            try {
                CFDictionaryAddValue(attrs, kSecAttrKeySizeInBits, bits)
                SecKeyCreateRandomKey(attrs, null)
            } finally {
                CFRelease(bits)
            }
        } finally {
            CFRelease(attrs)
        }
        checkNotNull(key) { "P-256 の鍵を作れない" }
        // OS が返す写し(CFData)は読み取り専用なのでゼロ化できない。すぐ解放する(best-effort)
        val rep = try {
            SecKeyCopyExternalRepresentation(key, null)
        } finally {
            CFRelease(key)
        }
        checkNotNull(rep) { "P-256 の鍵を取り出せない" }
        try {
            return rep.toByteArray()
        } finally {
            CFRelease(rep)
        }
    }

    /** 鍵を読めない([SecKeyCreateWithData] が null)・署名できない([SecKeyCreateSignature] が null)は null。 */
    actual fun sign(x963PrivateKey: ByteArray, message: ByteArray): ByteArray? {
        // 鍵の写しは書き換えられる CFData に置き、使い終わったらゼロにしてから解放する
        val keyData: CFMutableDataRef = checkNotNull(CFDataCreateMutable(null, 0)) { "領域を確保できない" }
        try {
            x963PrivateKey.usePinned { CFDataAppendBytes(keyData, it.addressOf(0).reinterpret(), x963PrivateKey.size.convert()) }
            val attrs = attributes(kSecAttrKeyClassPrivate)
            val key = try {
                SecKeyCreateWithData(keyData, attrs, null)
            } finally {
                CFRelease(attrs)
            } ?: return null
            try {
                val msg = message.toCFData()
                val sig = try {
                    SecKeyCreateSignature(key, kSecKeyAlgorithmECDSASignatureMessageX962SHA256, msg, null)
                } finally {
                    CFRelease(msg)
                } ?: return null
                try {
                    return sig.toByteArray()
                } finally {
                    CFRelease(sig)
                }
            } finally {
                CFRelease(key)
            }
        } finally {
            val len = CFDataGetLength(keyData)
            if (len > 0) sodium_memzero(CFDataGetMutableBytePtr(keyData), len.convert())
            CFRelease(keyData)
        }
    }

    actual fun verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
        val keyData = publicKey.toCFData()
        val key = try {
            val attrs = attributes(kSecAttrKeyClassPublic)
            try {
                SecKeyCreateWithData(keyData, attrs, null)
            } finally {
                CFRelease(attrs)
            }
        } finally {
            CFRelease(keyData)
        } ?: return false
        try {
            val msg = message.toCFData()
            try {
                val sig = signature.toCFData()
                try {
                    return SecKeyVerifySignature(key, kSecKeyAlgorithmECDSASignatureMessageX962SHA256, msg, sig, null)
                } finally {
                    CFRelease(sig)
                }
            } finally {
                CFRelease(msg)
            }
        } finally {
            CFRelease(key)
        }
    }

    /** 鍵の属性(楕円曲線の鍵。[keyClass] が null なら種類を付けない = 生成用)。呼び出し側が解放する。 */
    private fun attributes(keyClass: CFStringRef?): CFMutableDictionaryRef {
        val d = checkNotNull(CFDictionaryCreateMutable(null, 0, kCFTypeDictionaryKeyCallBacks.ptr, kCFTypeDictionaryValueCallBacks.ptr)) { "領域を確保できない" }
        CFDictionaryAddValue(d, kSecAttrKeyType, kSecAttrKeyTypeECSECPrimeRandom)
        if (keyClass != null) CFDictionaryAddValue(d, kSecAttrKeyClass, keyClass)
        return d
    }

    /** 中身を複製した CFData。空の配列は `addressOf(0)` が範囲外になるので、ポインタなしで作る(development-patterns §8)。 */
    private fun ByteArray.toCFData(): CFDataRef = checkNotNull(
        if (isEmpty()) CFDataCreate(null, null, 0) else usePinned { CFDataCreate(null, it.addressOf(0).reinterpret(), size.convert()) },
    ) { "領域を確保できない" }

    private fun CFDataRef.toByteArray(): ByteArray {
        val len = CFDataGetLength(this).toInt()
        return if (len == 0) ByteArray(0) else CFDataGetBytePtr(this)!!.readBytes(len)
    }
}
