package io.hiki.server

import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermissions
import java.util.Properties

actual fun environmentVariable(name: String): String? = System.getenv(name)

actual fun openSqlDriver(dataDirectory: String, fileName: String): SqlDriver {
    // sqlite-jdbc applies these as PRAGMAs on every connection it opens (one per thread).
    val connectionProperties = Properties().apply {
        setProperty("journal_mode", "WAL")
        setProperty("synchronous", "NORMAL")
        setProperty("busy_timeout", "5000")
    }
    return JdbcSqliteDriver("jdbc:sqlite:$dataDirectory/$fileName", connectionProperties)
}

actual val platformName: String = "jvm"

/** JVM heap limits come from JAVA_OPTS (-Xmx, -XX:+UseSerialGC). */
actual fun tuneRuntime() = Unit

actual fun releaseUnusedMemory() = Unit

actual fun defaultDataDirectory(): String {
    val operatingSystem = System.getProperty("os.name").lowercase()
    val home = System.getProperty("user.home")
    return when {
        operatingSystem.startsWith("windows") -> windowsDataDirectory(System.getenv("APPDATA"))
        operatingSystem.startsWith("mac") -> {
            require(isAbsolutePath(home)) { "user.home is not an absolute path" }
            "$home/Library/Application Support/Hiki"
        }
        else -> linuxDataDirectory(System.getenv("XDG_DATA_HOME"), System.getenv("HOME") ?: home)
    }
}

actual fun restrictToOwner(path: String, isDirectory: Boolean) {
    val file = Paths.get(path)
    if (!file.fileSystem.supportedFileAttributeViews().contains("posix")) return
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString(if (isDirectory) "rwx------" else "rw-------"))
}

/** The JDK binds with exclusive-address semantics on Windows, so this is safe everywhere. */
actual val reusesListenAddress: Boolean = true

/** The JVM build has no binary of its own; its web app comes from `HIKI_WEB_DIR`. */
actual fun executablePath(): String? = null
