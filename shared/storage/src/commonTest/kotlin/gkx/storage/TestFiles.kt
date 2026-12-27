package gkx.storage

/** テスト用のファイル操作(プラットフォーム別)。 */
expect object TestFiles {
    fun newTempDir(): String
    fun exists(path: String): Boolean
    fun readBytes(path: String): ByteArray
    /** dir 直下のファイル名一覧。 */
    fun list(dir: String): List<String>
}

fun ByteArray.indexOfSub(sub: ByteArray): Int {
    if (sub.isEmpty()) return 0
    outer@ for (i in 0..size - sub.size) {
        for (j in sub.indices) if (this[i + j] != sub[j]) continue@outer
        return i
    }
    return -1
}
