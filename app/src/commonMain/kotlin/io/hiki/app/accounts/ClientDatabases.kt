package io.hiki.app.accounts

/**
 * One local database per (server, workspace) (A27, proposal (52), M8.4b): `client-<serverKey>-<workspaceId>.db` on
 * desktop and Android (next to each other in the app's data or database directory), one OPFS file of the same name on
 * the web. Each has its own device row, outbox, cursor and access replica; deleting the file is the purge (A21).
 */
object ClientDatabaseNames {
    /** The single database of the apps before M8.4b (desktop and Android). */
    const val LEGACY_NAME = "client.db"

    /** The single OPFS database of the web app before M8.4b. */
    const val LEGACY_WEB_NAME = "hiki-client.db"

    /** The server key of the desktop's in-process server (local mode). */
    const val EMBEDDED_SERVER_KEY = "local"

    /** The server key of the server that serves the web app (same origin; the browser's storage is per origin anyway). */
    const val WEB_SERVER_KEY = "web"

    /** `client-<serverKey>-<workspaceId>.db`. Both parts must be [isSafePart] (ids are UUIDs, keys are generated). */
    fun of(serverKey: String, workspaceId: String): String {
        require(isSafePart(serverKey)) { "server key with unsafe characters" }
        require(isSafePart(workspaceId)) { "workspace id with unsafe characters" }
        return "client-$serverKey-$workspaceId.db"
    }

    /**
     * The database of [workspaceId] for the account [accountKey] of [serverKey] (multi-account, 2026-11-17): the server's
     * first account (`accountKey == serverKey`) keeps M8.4b's `client-<serverKey>-<workspaceId>.db`; every other account
     * gets `client-<serverKey>-<accountKey>-<workspaceId>.db`. So two accounts never share a database, even for the same
     * workspace (a member and a guest of it, say), and nothing M8.4b created moves.
     *
     * Example: `ClientDatabaseNames.of("k3x9", "m2q7", workspaceId)` → `client-k3x9-m2q7-<workspaceId>.db`.
     */
    fun of(serverKey: String, accountKey: String, workspaceId: String): String {
        if (accountKey == serverKey) return of(serverKey, workspaceId)
        require(isSafePart(serverKey)) { "server key with unsafe characters" }
        require(isSafePart(accountKey)) { "account key with unsafe characters" }
        require(isSafePart(workspaceId)) { "workspace id with unsafe characters" }
        return "client-$serverKey-$accountKey-$workspaceId.db"
    }

    /** Letters, digits and `-`/`_`, 1–64 characters: no path separators or dots ever reach a file name. */
    fun isSafePart(part: String): Boolean = part.length in 1..64 && part.all { it.isLetterOrDigit() || it == '-' || it == '_' }

    /** True for a per-workspace database name of [serverKey] (for listing and removing a server's databases). */
    fun belongsTo(name: String, serverKey: String): Boolean = name.startsWith("client-$serverKey-") && name.endsWith(".db")

    /** True for a per-workspace database of any server and account (never [LEGACY_NAME] or [LEGACY_WEB_NAME]). */
    fun isWorkspaceDatabase(name: String): Boolean = name.startsWith("client-") && name.endsWith(".db")
}

/**
 * The databases the accounts registry still uses: every shown workspace's and every parked account's (they wait for
 * its next sign-in). A hidden workspace's copy is unused (Hide purges it where it was open; Show syncs it again), and a
 * removed account's or lost workspace's database isn't named any more. The tab-slot sweep deletes the per-workspace
 * databases outside this set ([ClientDatabaseNames.isWorkspaceDatabase]), only with nothing unsynced in them
 * (docs/operations.md §5.4).
 */
fun AccountRegistryState.databasesInUse(): Set<String> = buildSet {
    for (server in servers.map { it.normalized() }) {
        for (slot in server.slots) {
            slot.workspaces.filter { !it.hidden }.mapTo(this) { it.databaseName }
            slot.parkedWorkspaces.mapTo(this) { it.databaseName }
        }
    }
}

/**
 * The platform's database files (desktop: the data directory; Android: the app's database directory; web: OPFS
 * through the SQLite worker). Deleting a database deletes its journal files too.
 */
interface ClientDatabaseFiles {
    suspend fun exists(name: String): Boolean

    /** Deletes [name] and its `-wal`, `-shm` and `-journal` files; true if nothing of it is left. */
    suspend fun delete(name: String): Boolean

    /**
     * Renames a **closed** database [from] to [to] (with its journal files); false if the platform can't (the web's SAH
     * pool has no rename), [to] exists, or the rename failed. Never overwrites.
     */
    suspend fun rename(from: String, to: String): Boolean

    /** True if [name] has a write-ahead log left (not cleanly closed): it isn't moved then. */
    suspend fun hasPendingJournal(name: String): Boolean

    /** Opens the closed database [name], reads the workspace id it synced with (null: never synced) and closes it. */
    suspend fun storedWorkspaceId(name: String): String?

    /**
     * Opens the closed database [name], reads the user it belongs to (`SyncStorage.ownerUserId`; null: not recorded)
     * and closes it. Default: null (not checked).
     */
    suspend fun storedOwnerUserId(name: String): String? = null

    /**
     * True where no database can be read while another is open (the web's SAH pool is exclusive to the worker holding
     * it): the accounts backend then never reads a closed database's owner before opening it (on a switch that waited
     * for the pool the open session holds, ~5 s, and failed), and the platform checks the owner on the database it has
     * just opened, before any session uses it ([HikiAccountBackend.relocateForeignDatabase]). Default: false.
     */
    val ownerCheckedOnOpen: Boolean get() = false

    /**
     * Opens the closed database [name] and reads its unsynced work (outbox plus refused operations) as a count and the
     * Markdown of "Export my changes", then closes it; null where the platform can't open a database that isn't the
     * open one (a workspace lost in the background then reports no changes). Default: null.
     */
    suspend fun unsyncedChanges(name: String): Pair<Int, String>? = null
}

/** What [LegacyDatabaseMigration.migrate] did with the pre-M8.4b single database. */
sealed interface LegacyMigration {
    /** There is no legacy database. */
    data object NoLegacy : LegacyMigration

    /**
     * The legacy database has never synced (its workspace id is unknown) or wasn't cleanly closed: it stays where it is
     * and is opened as it is ([name]); it is moved at a later start, once its workspace id is known.
     */
    data class KeptUntilKnown(val name: String) : LegacyMigration

    /** Renamed to [name], the database of [workspaceId]. */
    data class Migrated(val name: String, val workspaceId: String) : LegacyMigration

    /** The platform can't rename (web): [name] (the legacy file) is recorded as [workspaceId]'s database. */
    data class MappedInPlace(val name: String, val workspaceId: String) : LegacyMigration

    /**
     * A database of that workspace already exists ([existingName]): the legacy one is left untouched ([legacyName]) and
     * the existing one is used. Nothing is deleted.
     */
    data class Conflict(val legacyName: String, val existingName: String, val workspaceId: String) : LegacyMigration
}

/**
 * Moves the existing single client database to its per-workspace name **once its workspace id is known**, without
 * data loss (M8.4b): its stored workspace id (the server's, from its first feed) decides the name
 * `client-<serverKey>-<workspaceId>.db`. A database that never synced, or still has a write-ahead log, is opened as
 * it is and moved at a later start. Never overwrites and never deletes.
 */
object LegacyDatabaseMigration {
    /** Moves [legacyName] (if it exists) to `client-<serverKey>-<its workspace id>.db`; see [LegacyMigration]. */
    suspend fun migrate(files: ClientDatabaseFiles, legacyName: String, serverKey: String): LegacyMigration {
        if (!files.exists(legacyName)) return LegacyMigration.NoLegacy
        // Before opening it: opening would replay or reset the log. The app opens it as it is; it moves next start.
        if (files.hasPendingJournal(legacyName)) return LegacyMigration.KeptUntilKnown(legacyName)
        val workspaceId = files.storedWorkspaceId(legacyName)?.takeIf(ClientDatabaseNames::isSafePart)
            ?: return LegacyMigration.KeptUntilKnown(legacyName)
        val target = ClientDatabaseNames.of(serverKey, workspaceId)
        if (files.exists(target)) return LegacyMigration.Conflict(legacyName, target, workspaceId)
        if (files.hasPendingJournal(legacyName)) return LegacyMigration.KeptUntilKnown(legacyName)
        return if (files.rename(legacyName, target)) {
            LegacyMigration.Migrated(target, workspaceId)
        } else {
            LegacyMigration.MappedInPlace(legacyName, workspaceId)
        }
    }
}
