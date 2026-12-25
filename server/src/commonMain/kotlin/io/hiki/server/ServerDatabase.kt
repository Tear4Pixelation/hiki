package io.hiki.server

import app.cash.sqldelight.TransacterImpl
import app.cash.sqldelight.db.SqlDriver
import io.hiki.core.model.DeviceId
import io.hiki.core.model.newUuidV7
import io.hiki.core.operations.CoreProtocol
import io.hiki.core.sql.SharedSchema
import io.hiki.core.sql.SqlValue

/**
 * The server's schema (docs/operations.md §7): materialized `pages`/`blocks` from core's [SharedSchema], the operation
 * log, per-device progress, rejected operations (so a resent rejected operation gets the same answer) and `meta`.
 */
internal object ServerSchema {
    /**
     * Bumped with every change below; stored in `meta` (not `PRAGMA user_version`, which SQLiter manages itself on
     * native). A newer database is refused.
     */
    const val VERSION: Int = 28

    /**
     * Forward-only migrations of an existing database: key `v` migrates from version `v` to `v + 1`, in one
     * transaction. Version 2 (M6): the property tables (docs/properties.md §5.1). Version 3: the preview flag and
     * the per-page preview overrides (ui-properties.md B1, B2). Version 4: `pages.description_of`, the types' hidden
     * description pages (ui-types.md T1). Version 5: `type_properties.parent_id` and `preview_name`, subproperties
     * and preview names (docs/properties.md §1.8). Version 6: a data step, explicit empties at groups become the group
     * (groups are containers, §1.9). The operation log is not rewritten: replaying it applies an empty written to a
     * group as the group, the same result. Version 7: `type_properties.nested_into`, where a Group property's late
     * writes of its old kind go (§1.9). Version 8: `saved_views` (docs/databases.md D11.1). Version 9:
     * `type_properties.formula`, computed properties (docs/databases.md D5). Version 10 (M8.2, accounts.md A18,
     * §11.2): the row feed's `row_versions` (backfilled with `changed_at = 0`) and `row_departures`, the replicas and
     * their client view records, and `devices.incarnation` (offline-first: a device's first push after a restore may
     * start anywhere, like a new device's). Version 11 (M8.3, A13, A22, §11.2): the access tables ([AccessSchema]): settings,
     * members, entries, type grants, the access log, bulk marks, and the level a replica was told per scope. Version 12
     * (M8.7 groups, accounts.md §7a GR1, GR13): `access_group_members` (a group's workspace role) and `access_blocks`.
     * Version 13 (M9.3, accounts.md 17): `access_agent_adders`, who may add agents ([AccessSchema.agentsMigration]).
     * Version 14 (M9.4, accounts.md 17): `access_agent_grants`, agents' workspace-level grants ([AccessSchema.agentGrantsMigration]).
     * Version 15 (accounts.md A16 "Property access per share", 2026-11-21): `access_entries.property_access` and the
     * `pageValues` feed scope ([AccessSchema.propertyAccessMigration]). Version 16 (moves across workspaces,
     * 2026-11-24): `moved_out` ([MoveSchema]). Version 17 (images in pages, docs/images.md §5, 2026-11-26): `file_blobs`,
     * `files` and `file_variants` ([io.hiki.server.files.FileSchema]). Version 18 (docs/rtc.md R2,
     * OPS_VERSION 21): `blocks.text_state`, a block's text CRDT state ([SharedSchema.ADD_BLOCK_TEXT_STATE]); existing
     * blocks stay plain. Version 19 (docs/comments.md §7, OPS_VERSION 22): `comment_threads` and `comments`
     * ([SharedSchema.commentsM9]); only adds tables. Version 20 (docs/rtc-r5.md R5.1, no OPS bump): `sequence_times`,
     * `page_activity` and `devices.author_id` ([LogRetentionSchema]), backfilled from the log. Version 21 (docs/rtc-r5.md
     * R5.2, OPS_VERSION 23): `blocks.reseeded_at` and the epoch archive `text_epochs` ([EpochSchema]); only adds. Version 22 (docs/rtc-r5.md §6,
     * OPS_VERSION 24): `pages.title_version` and `pages.title_state` ([SharedSchema.liveTitlesR53]); existing titles stay
     * plain. Version 23 (security review S1, no OPS bump): `devices.principal_key`, the principal a device belongs to
     * ([DeviceOwnerSchema]). Version 24 (accounts.md 17, page-level "May add agents", 2026-11-30, no OPS bump):
     * `access_entries.may_add_agents` ([AccessSchema.pageAgentsMigration]). Version 25 (docs/rtc-r5.md §5, OPS_VERSION
     * 25): the routing table `text_moves` ([TextMoveSchema]); only adds. Version 26 (docs/canvas.md §2, OPS_VERSION 26):
     * `pages.layout` and `blocks.canvas` ([SharedSchema.canvasC1]); only adds columns. Version 27 (docs/iterations.md
     * §15, OPS_VERSION 27): `page_iterations` ([SharedSchema.iterationsI1]), `iteration_objects` and `iteration_files`
     * ([io.hiki.server.iterations.IterationSchema]); only adds tables. Version 28 (docs/files.md §4, §5, no OPS bump):
     * `files.name`, `home_page_id`, `on_files`, `kept_until`, `deleted_at` and the state `deleted`; existing files get the
     * page that references them as their home, unreferenced ones start their 7 days now
     * ([io.hiki.server.files.FileSchema.anyFilesMigration]).
     */
    val migrations: Map<Int, List<String>> = mapOf(
        1 to SharedSchema.propertyTablesM6,
        2 to SharedSchema.previewTablesM6b,
        3 to SharedSchema.typeEditorM6c,
        4 to SharedSchema.subpropertiesM6d,
        5 to SharedSchema.groupsAreContainersM6e,
        6 to SharedSchema.nestedIntoM6f,
        7 to SharedSchema.savedViewsM7,
        8 to SharedSchema.computedPropertiesM7,
        9 to RowFeedSchema.tables + RowFeedSchema.backfill + RowFeedSchema.devicesIncarnation,
        10 to AccessSchema.migration,
        11 to AccessSchema.groupsMigration,
        12 to AccessSchema.agentsMigration,
        13 to AccessSchema.agentGrantsMigration,
        14 to AccessSchema.propertyAccessMigration,
        15 to MoveSchema.migration,
        16 to io.hiki.server.files.FileSchema.migration,
        17 to listOf(SharedSchema.ADD_BLOCK_TEXT_STATE),
        18 to SharedSchema.commentsM9,
        19 to LogRetentionSchema.tables + LogRetentionSchema.backfill,
        20 to EpochSchema.migration,
        21 to SharedSchema.liveTitlesR53,
        22 to DeviceOwnerSchema.migration,
        23 to AccessSchema.pageAgentsMigration,
        24 to TextMoveSchema.migration,
        25 to SharedSchema.canvasC1,
        26 to io.hiki.server.iterations.IterationSchema.migration,
        27 to io.hiki.server.files.FileSchema.anyFilesMigration,
    )

    val createAll: List<String> = SharedSchema.createAll + listOf(
        """CREATE TABLE operations(
            server_sequence INTEGER PRIMARY KEY NOT NULL,
            operation_id TEXT NOT NULL UNIQUE,
            device_id TEXT NOT NULL,
            device_sequence INTEGER NOT NULL,
            author_id TEXT,
            received_at INTEGER NOT NULL,
            operation_json TEXT NOT NULL)""",
        """CREATE TABLE devices(
            device_id TEXT PRIMARY KEY NOT NULL,
            last_device_sequence INTEGER NOT NULL,
            compacted_device_sequence INTEGER NOT NULL DEFAULT 0)""",
        """CREATE TABLE rejected_operations(
            operation_id TEXT PRIMARY KEY NOT NULL,
            device_id TEXT NOT NULL,
            device_sequence INTEGER NOT NULL,
            reason TEXT NOT NULL,
            detail TEXT NOT NULL,
            received_at INTEGER NOT NULL)""",
        "CREATE TABLE meta(key TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL)",
    ) + RowFeedSchema.tables + RowFeedSchema.devicesIncarnation + AccessSchema.migration + AccessSchema.groupsMigration + AccessSchema.agentsMigration +
        AccessSchema.agentGrantsMigration + AccessSchema.propertyAccessMigration + MoveSchema.migration + io.hiki.server.files.FileSchema.tables + LogRetentionSchema.tables +
        EpochSchema.tables + DeviceOwnerSchema.column + AccessSchema.pageAgentsMigration + TextMoveSchema.migration +
        io.hiki.server.iterations.IterationSchema.tables

    /**
     * What schemas 10 to 14 added (the row feed, M8.2; the access tables, M8.3; groups and blocks, M8.7; who may add
     * agents, M9.3; agents' workspace-level grants, M9.4), for tests that build older databases from [createAll].
     */
    val rowFeedM8: List<String> = RowFeedSchema.tables + RowFeedSchema.devicesIncarnation + AccessSchema.migration + AccessSchema.groupsMigration +
        AccessSchema.agentsMigration + AccessSchema.agentGrantsMigration + AccessSchema.propertyAccessMigration + MoveSchema.migration + io.hiki.server.files.FileSchema.tables +
        AccessSchema.pageAgentsMigration

    const val SCHEMA_VERSION_KEY = "schema_version"
    const val WORKSPACE_ID_KEY = "workspace_id"
    const val SERVER_DEVICE_ID_KEY = "server_device_id"

    /** Every operation with a lower server sequence has been removed from the log (1 = nothing removed). */
    const val COMPACTED_BEFORE_KEY = "compacted_before"

    /** The highest [CoreProtocol.OPS_VERSION] that ever wrote to this database. */
    const val OPS_VERSION_KEY = "ops_version"

    /**
     * Changes when the workspace's history is replaced (a restore from a backup, A33): every cursor sealed before is
     * refused (its replica gets the whole state again, `replace`), and every device may start its pushes anywhere.
     */
    const val INCARNATION_KEY = "incarnation"

    const val SELECT_META = "SELECT value FROM meta WHERE key = ?"
    const val UPSERT_META = "INSERT OR REPLACE INTO meta(key, value) VALUES (?, ?)"
}

/**
 * Security review S1: `devices.principal_key`, the principal a device belongs to (set by its first push, never changed;
 * another principal's push with it is refused). Existing devices get the author of their newest logged operation;
 * one without any stays unbound until its next push.
 */
internal object DeviceOwnerSchema {
    val column: List<String> = listOf("ALTER TABLE devices ADD COLUMN principal_key TEXT")

    val migration: List<String> = column + "UPDATE devices SET principal_key = author_id WHERE author_id IS NOT NULL AND author_id <> 'system'"
}

/** Identity and log bounds read at startup. */
internal class ServerMetadata(
    val workspaceId: String,
    val serverDeviceId: DeviceId,
    val compactedBefore: Long,
    val incarnation: String,
)

/** The database was written by a newer server (schema or operation kinds); opening it could lose data. */
class NewerServerDatabaseException(message: String) : IllegalStateException(message)

/**
 * Creates or checks the schema and the identity rows. Runs once when the workspace opens, before the writer starts. A new
 * file gets [expectedWorkspaceId] (or a fresh id); an existing one must hold it (`workspaces/<id>.db`, A11). A database with
 * tables but no `meta` (the M1 spike's opaque log) is refused rather than guessed at.
 */
internal fun prepareServerDatabase(driver: SqlDriver, expectedWorkspaceId: String? = null): ServerMetadata {
    val executor = DriverSqlExecutor(driver)
    fun meta(key: String): String? = executor.queryBlocking(ServerSchema.SELECT_META, listOf(SqlValue.Text(key))) { it.text(0) }.firstOrNull()
    fun setMeta(key: String, value: String) =
        executor.executeBlocking(ServerSchema.UPSERT_META, listOf(SqlValue.Text(key), SqlValue.Text(value)))

    val tableNames = executor.queryBlocking("SELECT name FROM sqlite_master WHERE type = 'table'") { it.text(0) }.toSet()
    if (tableNames.isEmpty()) {
        object : TransacterImpl(driver) {}.transaction {
            ServerSchema.createAll.forEach { executor.executeBlocking(it) }
            setMeta(ServerSchema.SCHEMA_VERSION_KEY, ServerSchema.VERSION.toString())
        }
    }
    check("meta" in tableNames || tableNames.isEmpty()) {
        "The server database has tables but no meta table (written by the M1 spike?). Move it away to start fresh."
    }
    var version = meta(ServerSchema.SCHEMA_VERSION_KEY)?.toInt() ?: 0
    if (version > ServerSchema.VERSION) {
        throw NewerServerDatabaseException("Server database schema $version is newer than this server (${ServerSchema.VERSION})")
    }
    while (version < ServerSchema.VERSION) {
        val statements = ServerSchema.migrations[version]
            ?: throw IllegalStateException("No migration from server database schema $version")
        object : TransacterImpl(driver) {}.transaction {
            statements.forEach { statement -> if (!addsExistingColumn(executor, statement)) executor.executeBlocking(statement) }
            setMeta(ServerSchema.SCHEMA_VERSION_KEY, (version + 1).toString())
        }
        version++
    }

    val storedOpsVersion = meta(ServerSchema.OPS_VERSION_KEY)?.toInt() ?: 0
    if (storedOpsVersion > CoreProtocol.OPS_VERSION) {
        throw NewerServerDatabaseException(
            "The server database holds operation kinds of version $storedOpsVersion; this server knows ${CoreProtocol.OPS_VERSION}",
        )
    }
    if (storedOpsVersion < CoreProtocol.OPS_VERSION) setMeta(ServerSchema.OPS_VERSION_KEY, CoreProtocol.OPS_VERSION.toString())
    val workspaceId = meta(ServerSchema.WORKSPACE_ID_KEY)
        ?: (expectedWorkspaceId ?: newUuidV7()).also { setMeta(ServerSchema.WORKSPACE_ID_KEY, it) }
    // `workspaces/<id>.db` must hold workspace <id> (A11): a file copied under another name is refused, never served.
    check(expectedWorkspaceId == null || workspaceId == expectedWorkspaceId) {
        "The workspace file for $expectedWorkspaceId holds workspace $workspaceId"
    }
    val serverDeviceId = meta(ServerSchema.SERVER_DEVICE_ID_KEY) ?: newUuidV7().also { setMeta(ServerSchema.SERVER_DEVICE_ID_KEY, it) }
    val compactedBefore = meta(ServerSchema.COMPACTED_BEFORE_KEY)?.toLong() ?: 1L
    val incarnation = meta(ServerSchema.INCARNATION_KEY) ?: newUuidV7().also { setMeta(ServerSchema.INCARNATION_KEY, it) }
    // Devices that pushed before incarnations existed (schema ≤ 9) belong to this one.
    executor.executeBlocking("UPDATE devices SET incarnation = ? WHERE incarnation IS NULL", listOf(SqlValue.Text(incarnation)))
    return ServerMetadata(workspaceId, DeviceId(serverDeviceId), compactedBefore, incarnation)
}

/**
 * Starts a new incarnation of the workspace in [driver]'s database (accounts.md A33, A18): run on a database restored
 * from a backup, before the server opens it. The workspace id stays; every cursor sealed before is refused, so each
 * replica receives the whole restored state (`replace`), and every device's next push is accepted at any device
 * sequence (its outbox survives, offline-first). Returns the new incarnation.
 */
fun startNewIncarnation(driver: SqlDriver): String {
    val executor = DriverSqlExecutor(driver)
    val incarnation = newUuidV7()
    object : TransacterImpl(driver) {}.transaction {
        executor.executeBlocking(ServerSchema.UPSERT_META, listOf(SqlValue.Text(ServerSchema.INCARNATION_KEY), SqlValue.Text(incarnation)))
        // The restored client view records describe replicas as they were then: forget them (each gets the whole state).
        executor.executeBlocking("DELETE FROM replica_scopes")
        executor.executeBlocking("DELETE FROM replicas")
    }
    return incarnation
}

private val addColumnStatement = Regex("""^\s*ALTER\s+TABLE\s+(\w+)\s+ADD\s+COLUMN\s+(\w+)""", RegexOption.IGNORE_CASE)

/**
 * True if [statement] is an `ALTER TABLE t ADD COLUMN c` whose column already exists: SQLite has no `ADD COLUMN IF NOT
 * EXISTS`, so migrations skip it instead of failing on a database that already has the column (one whose schema
 * version was set back by hand or by a tool, e.g. a test that downgrades a current file). Keeps every additive step
 * idempotent.
 */
private fun addsExistingColumn(executor: DriverSqlExecutor, statement: String): Boolean {
    val match = addColumnStatement.find(statement) ?: return false
    val (table, column) = match.destructured
    val columns = executor.queryBlocking("SELECT name FROM pragma_table_info(?)", listOf(SqlValue.Text(table))) { it.text(0) }
    return columns.any { it.equals(column, ignoreCase = true) }
}
