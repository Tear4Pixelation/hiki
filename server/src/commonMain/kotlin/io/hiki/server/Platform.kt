package io.hiki.server

import app.cash.sqldelight.db.SqlDriver

/** Reads an environment variable (`System.getenv` on JVM, `getenv(3)` on native). */
expect fun environmentVariable(name: String): String?

/** Connections in the SQLite reader pool; the writer is a separate connection. */
const val READER_CONNECTIONS = 2

/**
 * Opens the SQLite database [fileName] inside [dataDirectory] in WAL mode with `synchronous=NORMAL`: SQLiter
 * (one writer plus [READER_CONNECTIONS] readers) on native, sqlite-jdbc on JVM.
 */
expect fun openSqlDriver(dataDirectory: String, fileName: String): SqlDriver

/** Name of the running platform, reported by the health endpoint ("jvm" or "native"). */
expect val platformName: String

/** Applies process-wide memory settings before the server starts (glibc malloc arenas on Linux; no-op elsewhere). */
expect fun tuneRuntime()

/**
 * Hands memory that is no longer used back to the operating system after a load spike: a full Kotlin/Native GC
 * (frees empty allocator pages) plus `malloc_trim` on Linux. No-op on JVM, whose heap is sized by `-Xmx`.
 */
expect fun releaseUnusedMemory()

/**
 * The default data directory (never relative): `$XDG_DATA_HOME/hiki`, falling back to `~/.local/share/hiki`, on
 * Linux; `%APPDATA%\Hiki` on Windows; `~/Library/Application Support/Hiki` on macOS (JVM only). Throws if the
 * environment gives no absolute base directory.
 */
expect fun defaultDataDirectory(): String

/** Limits [path] to its owner: mode 0700 for a directory, 0600 for a file. No-op where there are no POSIX modes. */
expect fun restrictToOwner(path: String, isDirectory: Boolean)

/**
 * Whether listening sockets (the server's and the port check's, [hikiEngine], [listenProblem]) set `SO_REUSEADDR`:
 * on Linux it lets a restarted server bind while the previous one's closed connections linger in TIME_WAIT, and
 * binding still fails while another socket listens. Off on Windows, where it would let two servers share a port.
 */
expect val reusesListenAddress: Boolean

/** The running `hiki-server` binary's absolute path (`/proc/self/exe` on Linux), or null where unknown (JVM, Windows). */
expect fun executablePath(): String?
