package gkx.storage

import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import java.io.File
import java.util.Properties

actual fun createSqlDriver(directory: String, fileName: String): SqlDriver {
    File(directory).mkdirs()
    val props = Properties().apply { put("foreign_keys", "true") }
    return JdbcSqliteDriver("jdbc:sqlite:${File(directory, fileName).path}", props)
}
