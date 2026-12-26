package gkx.storage

import java.io.File
import java.nio.file.Files

actual object TestFiles {
    actual fun newTempDir(): String = Files.createTempDirectory("gkx-storage-test").toString()
    actual fun exists(path: String): Boolean = File(path).exists()
    actual fun readBytes(path: String): ByteArray = File(path).readBytes()
    actual fun list(dir: String): List<String> = File(dir).list()?.toList() ?: emptyList()
}
