package gkx.app.wiring

import gkx.app.device.DeviceKeyVault
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/** JVM(開発・テスト用)はメモリ実装。再起動で鍵が消える(本番の端末では使わない)。 */
internal actual fun platformDeviceKeyVault(): DeviceKeyVault = InMemoryDeviceKeyVault()

internal actual fun platformSecretKeyStore(): SecretKeyStore = InMemorySecretKeyStore()

internal actual val callbackDispatcher: CoroutineDispatcher = Dispatchers.Unconfined

internal actual val autoSyncDispatcher: CoroutineDispatcher? = null

internal actual fun readAppFile(path: String): String? = File(path).takeIf { it.isFile }?.readText(Charsets.UTF_8)

internal actual fun writeAppFileAtomically(path: String, text: String) {
    val target = File(path)
    target.parentFile?.mkdirs()
    val tmp = File(target.parentFile, target.name + ".tmp")
    tmp.writeText(text, Charsets.UTF_8)
    Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
}

internal actual fun appFileSize(path: String): Long? = File(path).takeIf { it.isFile }?.length()

internal actual fun listAppFiles(directory: String): List<String> =
    File(directory).listFiles()?.filter { it.isFile }?.map { it.name } ?: emptyList()

internal actual fun deleteAppFile(path: String) {
    File(path).delete()
}

internal actual fun ensureAppDirectory(path: String) {
    File(path).mkdirs()
}
