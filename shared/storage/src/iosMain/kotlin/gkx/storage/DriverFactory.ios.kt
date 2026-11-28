package gkx.storage

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlSchema
import app.cash.sqldelight.driver.native.NativeSqliteDriver
import platform.Foundation.NSFileManager

/** ネイティブドライバに渡す空のスキーマ。実際の作成・移行は LocalDb.open が行う。 */
private object NoopSchema : SqlSchema<QueryResult.Value<Unit>> {
    override val version: Long = 1
    override fun create(driver: SqlDriver): QueryResult.Value<Unit> = QueryResult.Unit
    override fun migrate(
        driver: SqlDriver,
        oldVersion: Long,
        newVersion: Long,
        vararg callbacks: app.cash.sqldelight.db.AfterVersion,
    ): QueryResult.Value<Unit> = QueryResult.Unit
}

@OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
actual fun createSqlDriver(directory: String, fileName: String): SqlDriver {
    NSFileManager.defaultManager.createDirectoryAtPath(directory, true, null, null)
    return NativeSqliteDriver(
        schema = NoopSchema,
        name = fileName,
        onConfiguration = { config ->
            config.copy(
                extendedConfig = config.extendedConfig.copy(basePath = directory, foreignKeyConstraints = true),
            )
        },
    )
}
