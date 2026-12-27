package gkx.app.vault

import java.nio.file.Files

actual object TestDirs {
    actual fun newTempDir(): String = Files.createTempDirectory("gkx-app-test").toString()
}
