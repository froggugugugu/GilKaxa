package gkx.app.vault

/** テスト用の一時ディレクトリ(プラットフォーム別)。 */
expect object TestDirs {
    fun newTempDir(): String
}
