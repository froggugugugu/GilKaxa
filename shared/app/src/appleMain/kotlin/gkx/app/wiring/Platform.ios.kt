@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package gkx.app.wiring

import gkx.app.device.DeviceKeyVault
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileSize
import platform.Foundation.NSNumber
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.create
import platform.Foundation.stringWithContentsOfFile
import platform.Foundation.writeToFile

/** 仮の Keychain 実装(T32 で Secure Enclave の実装に置き換える。[KeychainDeviceKeyVault] の KDoc を参照)。 */
internal actual fun platformDeviceKeyVault(): DeviceKeyVault = KeychainDeviceKeyVault()

internal actual fun platformSecretKeyStore(): SecretKeyStore = KeychainSecretKeyStore()

/** SwiftUI の状態を書き換えられるよう、メインスレッドで呼ぶ。 */
internal actual val callbackDispatcher: CoroutineDispatcher = Dispatchers.Main

/** 自動同期もメインスレッドで順に処理する(同期の通信の待ちは中断なのでメインスレッドを塞がない)。 */
internal actual val autoSyncDispatcher: CoroutineDispatcher? = Dispatchers.Main

internal actual fun readAppFile(path: String): String? = NSString.stringWithContentsOfFile(path, NSUTF8StringEncoding, null)

internal actual fun writeAppFileAtomically(path: String, text: String) {
    val ok = NSString.create(string = text).writeToFile(path, atomically = true, encoding = NSUTF8StringEncoding, error = null)
    check(ok) { "ファイルを保存できない" }
}

internal actual fun appFileSize(path: String): Long? =
    (NSFileManager.defaultManager.attributesOfItemAtPath(path, null)?.get(NSFileSize) as? NSNumber)?.longLongValue

internal actual fun listAppFiles(directory: String): List<String> =
    NSFileManager.defaultManager.contentsOfDirectoryAtPath(directory, null)?.filterIsInstance<String>() ?: emptyList()

internal actual fun deleteAppFile(path: String) {
    NSFileManager.defaultManager.removeItemAtPath(path, null)
}

internal actual fun ensureAppDirectory(path: String) {
    NSFileManager.defaultManager.createDirectoryAtPath(path, true, null, null)
}
