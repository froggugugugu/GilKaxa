@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package gkx.app.wiring

import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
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
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.create
import platform.Foundation.dataUsingEncoding
import platform.Security.SecItemAdd
import platform.Security.SecItemCopyMatching
import platform.Security.SecItemDelete
import platform.Security.errSecItemNotFound
import platform.Security.errSecSuccess
import platform.Security.kSecAttrAccessible
import platform.Security.kSecAttrAccessibleWhenUnlockedThisDeviceOnly
import platform.Security.kSecAttrAccount
import platform.Security.kSecAttrService
import platform.Security.kSecClass
import platform.Security.kSecClassGenericPassword
import platform.Security.kSecMatchLimit
import platform.Security.kSecMatchLimitOne
import platform.Security.kSecReturnData
import platform.Security.kSecUseDataProtectionKeychain
import platform.Security.kSecValueData

/**
 * シークレットキーを Keychain の汎用パスワード項目に置く([SecretKeyStore])。保護クラスは
 * `kSecAttrAccessibleWhenUnlockedThisDeviceOnly`(この端末だけ・端末のロック解除中だけ。バックアップ・別の端末へ移らない)。
 * 生体の認証は付けない(パスワードでの解錠のための値で、SK だけでは鍵を開けない。T-04)。
 *
 * 項目は service = [service]、account = メンバー ID。値はキットと同じ表示形の UTF-8。
 * Kotlin/Native のテスト(ホストのアプリ無し)では Keychain を使えないので、アプリをホストにした Swift のテストで確かめる。
 */
class KeychainSecretKeyStore(private val service: String) : SecretKeyStore {
    constructor() : this(DEFAULT_SERVICE)

    override fun save(memberId: String, secretKey: String) {
        remove(memberId)
        val data = checkNotNull(NSString.create(string = secretKey).dataUsingEncoding(NSUTF8StringEncoding))
        val status = withQuery(memberId) { q ->
            val value = CFBridgingRetain(data)
            try {
                CFDictionaryAddValue(q, kSecValueData, value)
                CFDictionaryAddValue(q, kSecAttrAccessible, kSecAttrAccessibleWhenUnlockedThisDeviceOnly)
                SecItemAdd(q, null)
            } finally {
                CFRelease(value)
            }
        }
        check(status == errSecSuccess) { "Keychain にシークレットキーを保存できない(OSStatus $status)" }
    }

    override fun load(memberId: String): String? = withQuery(memberId) { q ->
        CFDictionaryAddValue(q, kSecReturnData, kCFBooleanTrue)
        CFDictionaryAddValue(q, kSecMatchLimit, kSecMatchLimitOne)
        memScoped {
            val out = alloc<CFTypeRefVar>()
            when (val status = SecItemCopyMatching(q, out.ptr)) {
                errSecSuccess -> {
                    val data = CFBridgingRelease(out.value) as NSData
                    NSString.create(data = data, encoding = NSUTF8StringEncoding)?.toString()
                }
                errSecItemNotFound -> null
                else -> error("Keychain を読めない(OSStatus $status)")
            }
        }
    }

    override fun remove(memberId: String) {
        val status = withQuery(memberId) { q -> SecItemDelete(q) }
        check(status == errSecSuccess || status == errSecItemNotFound) { "Keychain からシークレットキーを消せない(OSStatus $status)" }
    }

    private fun <T> withQuery(memberId: String, block: (CFMutableDictionaryRef?) -> T): T {
        val q = CFDictionaryCreateMutable(null, 0, kCFTypeDictionaryKeyCallBacks.ptr, kCFTypeDictionaryValueCallBacks.ptr)
        val svc = CFBridgingRetain(service)
        val acct = CFBridgingRetain(memberId)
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
        const val DEFAULT_SERVICE: String = "app.gilkaxa.secret-key"
    }
}
