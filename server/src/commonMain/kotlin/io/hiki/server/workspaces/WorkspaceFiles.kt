package io.hiki.server.workspaces

import io.hiki.core.model.isValidUuid
import io.hiki.core.sql.SqlValue
import io.hiki.server.AccessIndex
import io.hiki.server.DriverSqlExecutor
import io.hiki.server.ServerSchema
import io.hiki.server.SERVER_DATABASE_FILE
import io.hiki.server.openSqlDriver
import io.hiki.server.prepareServerDatabase
import io.hiki.server.restrictToOwner
import kotlinx.io.files.Path
import kotlinx.io.buffered
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray

/** The directory of the workspace files inside the data directory (A11): `workspaces/<workspaceId>.db`. */
const val WORKSPACES_DIRECTORY: String = "workspaces"

/** The SQLite companions of a database file in WAL mode. */
private val SQLITE_COMPANIONS = listOf("-wal", "-shm", "-journal")

/** Where workspace files live (A11). [dataDirectory] is the server's data directory. */
class WorkspaceFiles(val dataDirectory: String) {
    /** `<data dir>/workspaces`. */
    val directory: String = "$dataDirectory/$WORKSPACES_DIRECTORY"

    /** The file name of workspace [workspaceId] inside [directory]. Only UUIDs are accepted (no path tricks). */
    fun fileName(workspaceId: String): String {
        require(isValidUuid(workspaceId)) { "not a workspace id" }
        return "$workspaceId.db"
    }

    /** True if workspace [workspaceId]'s file exists. */
    fun exists(workspaceId: String): Boolean = SystemFileSystem.exists(Path(directory, fileName(workspaceId)))

    /** The workspace ids of every file in [directory] (`<uuid>.db`), sorted. */
    fun list(): List<String> {
        val path = Path(directory)
        if (!SystemFileSystem.exists(path)) return emptyList()
        return SystemFileSystem.list(path).map { it.name }
            .filter { it.endsWith(".db") && isValidUuid(it.removeSuffix(".db")) }
            .map { it.removeSuffix(".db") }
            .sorted()
    }

    /**
     * Workspace [workspaceId]'s icon, `workspaces/<id>.icon.png` beside its database (a 256 × 256 PNG the server
     * re-encoded; never original upload bytes), or null if none is set.
     */
    fun readIcon(workspaceId: String): ByteArray? {
        val path = iconPath(workspaceId)
        if (!SystemFileSystem.exists(path)) return null
        return SystemFileSystem.source(path).buffered().use { it.readByteArray() }
    }

    /** Replaces the icon atomically (a temporary file, then one rename); null removes it. */
    fun writeIcon(workspaceId: String, png: ByteArray?) {
        val path = iconPath(workspaceId)
        if (png == null) {
            if (SystemFileSystem.exists(path)) SystemFileSystem.delete(path)
            return
        }
        prepare()
        val temporary = Path(directory, fileName(workspaceId) + ".icon.tmp")
        SystemFileSystem.sink(temporary).buffered().use { it.write(png) }
        restrictToOwner(temporary.toString(), isDirectory = false)
        SystemFileSystem.atomicMove(temporary, path)
    }

    internal fun iconPath(workspaceId: String): Path = Path(directory, fileName(workspaceId).removeSuffix(".db") + ".icon.png")

    /**
     * Local mode's name of workspace [workspaceId], `workspaces/<id>.name` beside its database (UTF-8; hosted mode keeps
     * names in `accounts.db`), or null if it was never renamed.
     */
    fun readName(workspaceId: String): String? {
        val path = namePath(workspaceId)
        if (!SystemFileSystem.exists(path)) return null
        return SystemFileSystem.source(path).buffered().use { it.readByteArray() }.decodeToString().takeIf { it.isNotBlank() }
    }

    /** Replaces the local name atomically (a temporary file, then one rename). */
    fun writeName(workspaceId: String, name: String) {
        prepare()
        val temporary = Path(directory, fileName(workspaceId) + ".name.tmp")
        SystemFileSystem.sink(temporary).buffered().use { it.write(name.encodeToByteArray()) }
        restrictToOwner(temporary.toString(), isDirectory = false)
        SystemFileSystem.atomicMove(temporary, namePath(workspaceId))
    }

    private fun namePath(workspaceId: String): Path = Path(directory, fileName(workspaceId).removeSuffix(".db") + ".name")

    /**
     * M8.10 (G43): workspace [workspaceId]'s access tables (`access_members`, `access_entries`, grants, group roles,
     * blocks) read through **one plain connection**, closed afterwards: no writer, no readers, no access index. Null
     * when the file is missing, isn't at the current schema (opening the workspace migrates it), or can't be read.
     * Blocking: call it on an IO dispatcher.
     */
    internal fun readAccessState(workspaceId: String): io.hiki.core.access.AccessState? {
        if (!exists(workspaceId)) return null
        val driver = openSqlDriver(directory, fileName(workspaceId))
        return try {
            val executor = DriverSqlExecutor(driver)
            val version = executor.queryBlocking(ServerSchema.SELECT_META, listOf(SqlValue.Text(ServerSchema.SCHEMA_VERSION_KEY))) { it.text(0) }
                .firstOrNull()?.toIntOrNull()
            if (version != ServerSchema.VERSION) null else AccessIndex.loadAccessState(executor)
        } catch (failure: Exception) {
            null
        } finally {
            driver.close()
        }
    }

    /** Creates [directory] (owner-only) if needed. */
    fun prepare() {
        val path = Path(directory)
        if (!SystemFileSystem.exists(path)) {
            SystemFileSystem.createDirectories(path)
            restrictToOwner(directory, isDirectory = true)
        }
    }
}

/** What [migrateLegacyWorkspace] did. */
sealed interface LegacyMigration {
    /** No `hiki-server.db`: a fresh data directory, or one migrated before. */
    data object NothingToDo : LegacyMigration

    /** `hiki-server.db` became `workspaces/<workspaceId>.db` (same id). */
    data class Moved(val workspaceId: String) : LegacyMigration
}

/** The data directory can't be migrated safely; the server refuses to start rather than guess (nothing was changed). */
class WorkspaceMigrationException(message: String) : IllegalStateException(message)

/**
 * **A12 step 2: move the M3–M8.4a workspace file into the per-workspace layout**, keeping its id.
 *
 * Today's single `hiki-server.db` (with `meta.workspace_id`) becomes `workspaces/<workspace_id>.db`:
 *
 * 1. open it, bring its schema up to date (the same forward-only migrations every start ran) and read its id;
 * 2. checkpoint the WAL into the main file (`wal_checkpoint(TRUNCATE)`) and close every connection, so the main file
 *    holds everything; a WAL that still has content afterwards stops the migration (nothing moved);
 * 3. delete the then-empty `-wal`/`-shm` companions;
 * 4. **one rename** of the main file to `workspaces/<id>.db`: the commit point.
 *
 * **Atomic and resumable:** before step 4 the old file is where it was (steps 1–3 are idempotent: a crash anywhere
 * reruns them on the next start); after it the old name no longer exists, so the next start finds nothing to do. A
 * target that already exists while the old file does too (a copy made by hand) is refused, never overwritten. The
 * schema version does not change here: the file keeps server schema 11 (accounts.md §11.2).
 *
 * Runs before anything opens a workspace, in both modes (local mode serves `workspaces/<id>.db` too).
 */
fun migrateLegacyWorkspace(files: WorkspaceFiles, log: (String) -> Unit = {}): LegacyMigration {
    val legacy = Path(files.dataDirectory, SERVER_DATABASE_FILE)
    if (!SystemFileSystem.exists(legacy)) return LegacyMigration.NothingToDo
    val driver = openSqlDriver(files.dataDirectory, SERVER_DATABASE_FILE)
    val workspaceId = try {
        val metadata = prepareServerDatabase(driver)
        DriverSqlExecutor(driver).queryBlocking("PRAGMA wal_checkpoint(TRUNCATE)") { it.long(0) }
        metadata.workspaceId
    } finally {
        driver.close()
    }
    val wal = Path(files.dataDirectory, SERVER_DATABASE_FILE + "-wal")
    val walBytes = SystemFileSystem.metadataOrNull(wal)?.size ?: 0L
    if (walBytes > 0L) {
        throw WorkspaceMigrationException("$SERVER_DATABASE_FILE still has a write-ahead log after a checkpoint; is another server using it?")
    }
    files.prepare()
    val target = Path(files.directory, files.fileName(workspaceId))
    if (SystemFileSystem.exists(target)) {
        throw WorkspaceMigrationException(
            "Both $SERVER_DATABASE_FILE and $WORKSPACES_DIRECTORY/${files.fileName(workspaceId)} exist; move one away (nothing was changed)",
        )
    }
    for (suffix in SQLITE_COMPANIONS) {
        val companion = Path(files.dataDirectory, SERVER_DATABASE_FILE + suffix)
        if (SystemFileSystem.exists(companion)) SystemFileSystem.delete(companion)
    }
    SystemFileSystem.atomicMove(legacy, target)
    log("Moved $SERVER_DATABASE_FILE to $WORKSPACES_DIRECTORY/${files.fileName(workspaceId)} (workspace $workspaceId, A12)")
    return LegacyMigration.Moved(workspaceId)
}
