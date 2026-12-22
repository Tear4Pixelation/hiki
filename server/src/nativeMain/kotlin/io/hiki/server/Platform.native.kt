package io.hiki.server

import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.native.NativeSqliteDriver
import co.touchlab.sqliter.DatabaseConfiguration
import co.touchlab.sqliter.JournalMode
import co.touchlab.sqliter.SynchronousFlag
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.posix.getenv

@OptIn(ExperimentalForeignApi::class)
actual fun environmentVariable(name: String): String? = getenv(name)?.toKString()

actual fun openSqlDriver(dataDirectory: String, fileName: String): SqlDriver {
    val configuration = DatabaseConfiguration(
        name = fileName,
        version = 1,
        create = {},
        journalMode = JournalMode.WAL,
        extendedConfig = DatabaseConfiguration.Extended(
            basePath = dataDirectory,
            busyTimeout = 5_000,
            synchronousFlag = SynchronousFlag.NORMAL,
        ),
    )
    return NativeSqliteDriver(configuration, maxReaderConnections = READER_CONNECTIONS)
}

actual val platformName: String = "native"
