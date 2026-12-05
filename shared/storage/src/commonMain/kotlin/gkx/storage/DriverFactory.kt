package gkx.storage

import app.cash.sqldelight.db.SqlDriver

/**
 * [directory] 配下の [fileName] に SQLite ファイルを開く(外部キー有効)。
 * スキーマの作成・移行はドライバに任せず [LocalDb.open] が行う(移行前の複製のため)。
 */
expect fun createSqlDriver(directory: String, fileName: String): SqlDriver
