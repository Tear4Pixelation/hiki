package io.hiki.server.admin.backups

import io.hiki.core.sql.SqlValue
import io.hiki.server.DriverSqlExecutor
import io.hiki.server.SERVER_VERSION
import io.hiki.server.ServerSchema
import io.hiki.server.accounts.ACCOUNTS_DATABASE_FILE
import io.hiki.server.accounts.AccountsSchema
import io.hiki.server.accounts.SERVER_ICON_FILE_NAME
import io.hiki.server.openSqlDriver
import io.hiki.server.restrictToOwner
import io.hiki.server.workspaces.WorkspaceFiles
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlin.time.Clock

/** The pre-update backup could not be written: nothing was migrated, and the server must not start. */
class PreUpdateBackupException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

/** What [backUpBeforeMigration] did: the new backup, and the older automatic pre-update backups it removed. */
class PreUpdateBackup(val backup: BackupInfo, val removedIds: List<String>)

/** How many automatic pre-update backups stay; manual, safety and uploaded backups are never removed by this. */
const val KEEP_PRE_UPDATE_BACKUPS: Int = 3

/**
 * **The automatic backup before an update** (deploy.md §8): at startup, before anything opens a database, reads the
 * stored schema versions (read only, nothing migrated) of every workspace file and `accounts.db`. If any is older than
 * this server ([ServerSchema.VERSION], [AccountsSchema.VERSION]), writes a whole-server backup in the admin panel's own
 * format ([BackupManifest], kind [BackupKind.PreUpdate], note "Before update to <version>"; with the published sites'
 * blobs, [copyPublishedBlobs]), so it is listed in
 * `/admin/backups` and restorable there; then keeps only the newest [KEEP_PRE_UPDATE_BACKUPS] pre-update backups.
 *
 * Returns null when nothing needs migrating (a normal restart, a fresh data directory, or a newer database, which the
 * normal startup refuses). Throws [PreUpdateBackupException] if the backup can't be written: the caller must not migrate.
 * Runs before the server serves anything, so no writer is active; snapshots are still `VACUUM INTO` copies.
 */
fun backUpBeforeMigration(dataDirectory: String, files: WorkspaceFiles, clock: Clock = Clock.System, log: (String) -> Unit = {}): PreUpdateBackup? {
    val workspaceVersions = files.list().associateWith { storedSchemaVersion(files.directory, files.fileName(it)) }
    val accountsPresent = SystemFileSystem.exists(Path(dataDirectory, ACCOUNTS_DATABASE_FILE))
    val accountsVersion = if (accountsPresent) storedSchemaVersion(dataDirectory, ACCOUNTS_DATABASE_FILE) else null
    val workspacesBehind = workspaceVersions.values.any { it != null && it < ServerSchema.VERSION }
    val accountsBehind = accountsVersion != null && accountsVersion < AccountsSchema.VERSION
    if (!workspacesBehind && !accountsBehind) return null

    val directory = "$dataDirectory/${Backups.BACKUPS_DIRECTORY}"
    val now = clock.now()
    var incomplete: Path? = null
    try {
        val root = Path(directory)
        if (!SystemFileSystem.exists(root)) SystemFileSystem.createDirectories(root)
        restrictToOwner(directory, isDirectory = true)
        val id = newBackupId(directory, now, BackupKind.PreUpdate)
        val target = Path(directory, ".incomplete-$id").also { incomplete = it }
        SystemFileSystem.createDirectories(Path(target, BackupNames.WORKSPACES))
        restrictToOwner(target.toString(), isDirectory = true)
        restrictToOwner(Path(target, BackupNames.WORKSPACES).toString(), isDirectory = true)
        val names = if (accountsPresent) workspaceNames(dataDirectory) else emptyMap()
        val backupFiles = ArrayList<BackupFile>()
        for (workspaceId in workspaceVersions.keys) {
            val name = names[workspaceId]
            vacuumInto(files.directory, files.fileName(workspaceId), Path(target, BackupNames.workspace(workspaceId)))
            backupFiles += describe(target, BackupNames.workspace(workspaceId), workspaceId, name, "workspace")
            val icon = Path(files.directory, "$workspaceId.icon.png")
            if (SystemFileSystem.exists(icon)) {
                copyFile(icon, Path(target, BackupNames.workspaceIcon(workspaceId)))
                backupFiles += describe(target, BackupNames.workspaceIcon(workspaceId), workspaceId, name, "icon")
            }
        }
        if (accountsPresent) {
            vacuumInto(dataDirectory, ACCOUNTS_DATABASE_FILE, Path(target, BackupNames.ACCOUNTS))
            // The published sites' blobs the snapshot lists (docs/publish.md §10); before it is described (this opens it).
            backupFiles += copyPublishedBlobs(dataDirectory, target, log)
            backupFiles += describe(target, BackupNames.ACCOUNTS, null, null, "accounts")
            val serverIcon = Path(dataDirectory, SERVER_ICON_FILE_NAME)
            if (SystemFileSystem.exists(serverIcon)) {
                copyFile(serverIcon, Path(target, BackupNames.SERVER_ICON))
                backupFiles += describe(target, BackupNames.SERVER_ICON, null, null, "serverIcon")
            }
            val serverKey = Path(dataDirectory, Backups.SERVER_KEY_FILE)
            if (includesServerKey(dataDirectory) && SystemFileSystem.exists(serverKey)) {
                copyFile(serverKey, Path(target, BackupNames.SERVER_KEY))
                backupFiles += describe(target, BackupNames.SERVER_KEY, null, null, "serverKey")
            }
        }
        // The versions the files had when they were copied (older than this server's): a restore migrates them again.
        val manifest = BackupManifest(
            BackupManifest.FORMAT, BackupManifest.FORMAT_VERSION, now.toEpochMilliseconds(), BackupKind.PreUpdate.wireName,
            "Before update to $SERVER_VERSION", SERVER_VERSION,
            workspaceVersions.values.filterNotNull().minOrNull() ?: ServerSchema.VERSION, accountsVersion, backupFiles,
        )
        writeManifest(target, manifest)
        SystemFileSystem.atomicMove(target, Path(directory, id))
        incomplete = null
        val info = BackupInfo(id, manifest)
        log("Backup $id written before updating the databases to server $SERVER_VERSION: ${backupFiles.size} files, ${info.totalBytes} bytes")
        val removed = prunePreUpdateBackups(directory)
        for (removedId in removed) log("Backup $removedId removed (only the last $KEEP_PRE_UPDATE_BACKUPS pre-update backups stay)")
        return PreUpdateBackup(info, removed)
    } catch (problem: Throwable) {
        incomplete?.let { runCatching { deleteRecursively(it) } }
        throw PreUpdateBackupException(
            "Could not write the backup before updating the databases (${problem::class.simpleName}: ${problem.message?.take(200)}). " +
                "Nothing was migrated and the server did not start. Check free disk space and the permissions of $directory, then start again.",
            problem,
        )
    }
}

/** Removes all but the newest [KEEP_PRE_UPDATE_BACKUPS] pre-update backups (by id: the time, then the counter). */
private fun prunePreUpdateBackups(directory: String): List<String> {
    val preUpdate = SystemFileSystem.list(Path(directory)).map { it.name }
        .filter { Backups.ID.matches(it) && it.substringAfter("Z-").startsWith(BackupKind.PreUpdate.wireName) }
        .sortedWith(compareByDescending<String> { it.substringBefore("Z-") }.thenByDescending { it.substringAfter("Z-").substringAfter('-', "1").toIntOrNull() ?: 1 })
    val surplus = preUpdate.drop(KEEP_PRE_UPDATE_BACKUPS)
    for (id in surplus) deleteRecursively(Path(directory, id))
    return surplus
}

/** `meta.schema_version` of [directoryPath]/[fileName], or null if it has none (empty, or not a Hiki database). */
private fun storedSchemaVersion(directoryPath: String, fileName: String): Int? = readOnly(directoryPath, fileName) { executor ->
    val tables = executor.queryBlocking("SELECT name FROM sqlite_master WHERE type = 'table'") { it.text(0) }.toSet()
    if ("meta" !in tables) {
        null
    } else {
        executor.queryBlocking("SELECT value FROM meta WHERE key = ?", listOf(SqlValue.Text(ServerSchema.SCHEMA_VERSION_KEY))) { it.text(0) }
            .firstOrNull()?.toIntOrNull()
    }
}

/** The workspaces' names from `accounts.db` (best effort: an older schema without them gives ids in the manifest). */
private fun workspaceNames(dataDirectory: String): Map<String, String> = runCatching {
    readOnly(dataDirectory, ACCOUNTS_DATABASE_FILE) { executor ->
        executor.queryBlocking("SELECT id, name FROM workspaces") { it.text(0) to it.text(1) }.toMap()
    }
}.getOrDefault(emptyMap())

/** The admin's "include the server key" choice (best effort, off when it can't be read). */
private fun includesServerKey(dataDirectory: String): Boolean = runCatching {
    readOnly(dataDirectory, ACCOUNTS_DATABASE_FILE) { executor ->
        executor.queryBlocking("SELECT value FROM server_settings WHERE key = ?", listOf(SqlValue.Text(Backups.INCLUDE_KEY))) { it.text(0) }.firstOrNull() == "true"
    }
}.getOrDefault(false)

private fun <Result> readOnly(directoryPath: String, fileName: String, read: (DriverSqlExecutor) -> Result): Result {
    val driver = openSqlDriver(directoryPath, fileName)
    try {
        return read(DriverSqlExecutor(driver))
    } finally {
        driver.close()
    }
}
