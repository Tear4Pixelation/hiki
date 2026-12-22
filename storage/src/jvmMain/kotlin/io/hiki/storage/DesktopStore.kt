package io.hiki.storage

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import java.io.File

/** `$XDG_DATA_HOME/hiki` (fallback `~/.local/share/hiki`), as in PROTOTYPE.md §4.5. */
fun defaultDataDirectory(): File {
    val xdgDataHome = System.getenv("XDG_DATA_HOME")?.takeIf { it.isNotBlank() }
    val base = xdgDataHome?.let(::File) ?: File(System.getProperty("user.home"), ".local/share")
    return File(base, "hiki")
}

/**
 * Opens a desktop client database in the data directory: [fileName] is `client-<serverKey>-<workspaceId>.db` since
 * M8.4b (one per server and workspace), `client.db` before (the default, kept until it is moved). [writerContext]: see
 * [SqliteHikiStore.open] (tests on virtual time).
 */
suspend fun openDesktopStore(
    dataDirectory: File = defaultDataDirectory(),
    fileName: String = "client.db",
    writerContext: kotlin.coroutines.CoroutineContext = kotlinx.coroutines.Dispatchers.Default,
): HikiStore {
    dataDirectory.mkdirs()
    return SqliteHikiStore.open(BundledSQLiteDriver(), File(dataDirectory, fileName).absolutePath, writerContext = writerContext)
}
