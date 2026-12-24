package gkx.app.vault

import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUUID

@OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
actual object TestDirs {
    actual fun newTempDir(): String {
        val dir = NSTemporaryDirectory().trimEnd('/') + "/gkx-app-test-" + NSUUID().UUIDString
        NSFileManager.defaultManager.createDirectoryAtPath(dir, true, null, null)
        return dir
    }
}
