@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package gkx.app.wiring

import gkx.app.vault.TestDirs
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.Foundation.NSData
import platform.Foundation.create
import platform.Foundation.writeToFile
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Apple の読み取りは、文字列として読めないファイルを例外でなく null で返す。そのときも印を「無効化されている」に倒すこと
 * (JVM は置換文字で読めてしまい差が出ないので、Apple 側で確かめる)。
 */
class DeviceRevokedMarkAppleTest {
    private val deviceId = "00000000-0000-4000-8000-0000000003e7"

    private fun writeBytes(path: String, bytes: ByteArray) {
        val data = bytes.usePinned { NSData.create(bytes = it.addressOf(0), length = bytes.size.toULong()) }
        assertTrue(data.writeToFile(path, atomically = true))
    }

    @Test
    fun markThatCannotBeReadAsTextCountsAsRevoked() {
        val dir = TestDirs.newTempDir()
        assertFalse(DeviceRevokedMark.isSet(dir, deviceId), "印が無ければ無効化ではない")

        val path = "$dir/${DeviceRevokedMark.FILE_NAME}"
        writeBytes(path, byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0xC3.toByte(), 0x28)) // UTF-8 として読めない
        assertNull(readAppFile(path), "前提: Apple の読み取りは null を返す(例外にしない)")
        assertTrue(DeviceRevokedMark.exists(dir))
        assertTrue(DeviceRevokedMark.isSet(dir, deviceId), "読めない印は無効化に倒す")

        // 消せば元に戻る。別の端末の ID の印は、これまでどおり数えない
        DeviceRevokedMark.clear(dir)
        assertFalse(DeviceRevokedMark.isSet(dir, deviceId))
        DeviceRevokedMark.set(dir, "00000000-0000-4000-8000-000000000001")
        assertFalse(DeviceRevokedMark.isSet(dir, deviceId))
    }
}
