@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package gkx.app.wiring

import gkx.app.device.DeviceKeyVault
import gkx.crypto.RandomSource
import gkx.crypto.Signer
import gkx.crypto.SystemRandom
import gkx.crypto.Wipe
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.CoreFoundation.CFDictionaryAddValue
import platform.CoreFoundation.CFDictionaryCreateMutable
import platform.CoreFoundation.CFMutableDictionaryRef
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFTypeRefVar
import platform.CoreFoundation.kCFBooleanTrue
import platform.CoreFoundation.kCFTypeDictionaryKeyCallBacks
import platform.CoreFoundation.kCFTypeDictionaryValueCallBacks
import platform.Foundation.CFBridgingRelease
import platform.Foundation.CFBridgingRetain
import platform.Foundation.NSData
import platform.Foundation.dataWithBytes
import platform.Security.SecItemAdd
import platform.Security.SecItemCopyMatching
import platform.Security.SecItemDelete
import platform.Security.errSecItemNotFound
import platform.Security.errSecSuccess
import platform.Security.kSecAttrAccessible
import platform.Security.kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
import platform.Security.kSecAttrAccount
import platform.Security.kSecAttrService
import platform.Security.kSecClass
import platform.Security.kSecClassGenericPassword
import platform.Security.kSecMatchLimit
import platform.Security.kSecMatchLimitOne
import platform.Security.kSecReturnData
import platform.Security.kSecUseDataProtectionKeychain
import platform.Security.kSecValueData
import platform.posix.memcpy

/**
 * **仮の実装(M1 の実機検証前の暫定)**: 端末署名鍵(Ed25519 の種 32 バイト)を Keychain の汎用パスワード項目にそのまま保存する。
 * **Secure Enclave は使わない**(付録 A.6 の「Secure Enclave の P-256 鍵で端末秘密を包む」は T32 の範囲)。
 * そのため、端末のバックアップ・脱獄端末からの取り出しに対する保護は Keychain の保護クラス
 * (`kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`。この端末だけ・初回のロック解除後)に限られる。
 * T32 で Secure Enclave の実装に置き換えるまで、配布(TestFlight を含む)には使わない。
 *
 * 項目は service = [service]、account = 端末 ID。Keychain のアクセスグループ(AutoFill 拡張との共有。A.6)は未設定。
 */
class KeychainDeviceKeyVault internal constructor(
    private val service: String,
    private val random: RandomSource,
) : DeviceKeyVault {
    /** [service] は Keychain の項目の service 名(テストでは一意の値にして、前の実行の項目と混ざらないようにする)。 */
    constructor(service: String) : this(service, SystemRandom)

    constructor() : this(DEFAULT_SERVICE)

    override fun createKey(deviceId: String): ByteArray {
        check(!contains(deviceId)) { "端末鍵が既にある" }
        val seed = random.nextBytes(Signer.SEED_BYTES)
        try {
            val kp = Signer.keyPairFromSeed(seed)
            Wipe.wipe(kp.secretKey)
            val data = seed.usePinned { NSData.dataWithBytes(it.addressOf(0), seed.size.toULong()) }
            val status = withQuery(deviceId) { q ->
                val value = CFBridgingRetain(data)
                try {
                    CFDictionaryAddValue(q, kSecValueData, value)
                    CFDictionaryAddValue(q, kSecAttrAccessible, kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly)
                    SecItemAdd(q, null)
                } finally {
                    CFRelease(value)
                }
            }
            check(status == errSecSuccess) { "Keychain に端末鍵を保存できない(OSStatus $status)" }
            return kp.publicKey
        } finally {
            Wipe.wipe(seed)
        }
    }

    override fun contains(deviceId: String): Boolean {
        val status = withQuery(deviceId) { q -> SecItemCopyMatching(q, null) }
        return when (status) {
            errSecSuccess -> true
            errSecItemNotFound -> false
            else -> error("Keychain を読めない(OSStatus $status)")
        }
    }

    override fun sign(deviceId: String, message: ByteArray): ByteArray {
        val seed = checkNotNull(load(deviceId)) { "端末鍵が無い" }
        try {
            return Signer.signWithSeed(message, seed)
        } finally {
            Wipe.wipe(seed)
        }
    }

    override fun remove(deviceId: String) {
        val status = withQuery(deviceId) { q -> SecItemDelete(q) }
        check(status == errSecSuccess || status == errSecItemNotFound) { "Keychain から端末鍵を消せない(OSStatus $status)" }
    }

    private fun load(deviceId: String): ByteArray? = withQuery(deviceId) { q ->
        CFDictionaryAddValue(q, kSecReturnData, kCFBooleanTrue)
        CFDictionaryAddValue(q, kSecMatchLimit, kSecMatchLimitOne)
        memScoped {
            val out = alloc<CFTypeRefVar>()
            when (val status = SecItemCopyMatching(q, out.ptr)) {
                errSecSuccess -> {
                    val data = CFBridgingRelease(out.value) as NSData
                    val len = data.length.toInt()
                    check(len == Signer.SEED_BYTES) { "Keychain の端末鍵の長さが違う" }
                    ByteArray(len).also { b -> b.usePinned { memcpy(it.addressOf(0), data.bytes, data.length) } }
                }
                errSecItemNotFound -> null
                else -> error("Keychain を読めない(OSStatus $status)")
            }
        }
    }

    /** service・account(端末 ID)で項目を指す問い合わせを作り、[block] の後に解放する。 */
    private fun <T> withQuery(deviceId: String, block: (CFMutableDictionaryRef?) -> T): T {
        val q = CFDictionaryCreateMutable(null, 0, kCFTypeDictionaryKeyCallBacks.ptr, kCFTypeDictionaryValueCallBacks.ptr)
        val svc = CFBridgingRetain(service)
        val acct = CFBridgingRetain(deviceId)
        try {
            CFDictionaryAddValue(q, kSecClass, kSecClassGenericPassword)
            CFDictionaryAddValue(q, kSecAttrService, svc)
            CFDictionaryAddValue(q, kSecAttrAccount, acct)
            // data protection keychain に固定する(ADR-022 (a))。macOS は指定が無いと利用者のログイン Keychain を使う。iOS は無視する
            CFDictionaryAddValue(q, kSecUseDataProtectionKeychain, kCFBooleanTrue)
            return block(q)
        } finally {
            CFRelease(svc)
            CFRelease(acct)
            CFRelease(q)
        }
    }

    companion object {
        /** 【仮定】Keychain の service 名。T32 で Secure Enclave の実装にするときに改める。 */
        const val DEFAULT_SERVICE: String = "app.gilkaxa.device-sign.provisional"
    }
}
