package io.hiki.storage

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteException
import androidx.sqlite.async.executeSQL
import io.hiki.core.model.DeviceId
import io.hiki.core.model.newUuidV7
import io.hiki.core.sql.RowSql
import io.hiki.core.sql.SqlExecutor
import io.hiki.core.sql.SqlValue
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The client's single SQLite connection. A mutex serializes all access, so transactions never interleave and reads
 * never see a half-written operation. Everything runs through [read] or [transaction]; neither may be nested.
 */
internal class ClientDatabase(private val connection: SQLiteConnection) {
    private val mutex = Mutex()
    private val executor = AndroidxSqlExecutor(connection)

    /** Set by [close], under the mutex. */
    private var closed = false

    /** Runs [body] with exclusive access, outside a transaction (each statement commits on its own). */
    suspend fun <Result> read(body: suspend (SqlExecutor) -> Result): Result = mutex.withLock {
        checkOpen()
        body(executor)
    }

    /** How many [transaction]s have started (every write is one): what was read before is current while it stays. */
    var transactionCount: Long = 0
        private set

    /** Runs [body] in one `BEGIN IMMEDIATE … COMMIT` transaction; any exception rolls everything back. */
    suspend fun <Result> transaction(body: suspend (SqlExecutor) -> Result): Result =
        mutex.withLock {
            checkOpen()
            transactionCount++
            connection.immediateTransaction { body(executor) }
        }

    suspend fun close() = mutex.withLock {
        closed = true
        executor.closeStatements()
        connection.close()
    }

    /**
     * After [close]: a caller whose scope is being cancelled (a page's properties reloading while the session closes)
     * stops with a [kotlinx.coroutines.CancellationException], as it would have at its next suspension, instead of
     * failing on the closed connection, which crashed its thread with an uncaught exception. An active caller still
     * fails ([IllegalStateException]): it uses a store that is gone.
     */
    private suspend fun checkOpen() {
        if (!closed) return
        currentCoroutineContext().ensureActive()
        throw IllegalStateException("The store is closed")
    }

    /**
     * Startup: integrity check (when due, [integrityCheckDue]), refuse a newer schema, migrate, create the device identity. Throws
     * [StoreIntegrityException] or [NewerSchemaException]; the connection stays open, the caller closes it.
     */
    suspend fun prepare(nowMillis: Long = 0): DeviceId = mutex.withLock {
        // Another connection on the file (a second app instance, a test's second connection) made every statement
        // fail at once with SQLITE_BUSY, thrown on the UI thread: the desktop app crashed (2026-12-14). SQLite now
        // retries for up to BUSY_TIMEOUT_MILLIS first.
        executor.query("PRAGMA busy_timeout = $BUSY_TIMEOUT_MILLIS") { it.long(0) }
        val databaseVersion = try {
            executor.query("PRAGMA user_version") { it.long(0) }.first().toInt()
        } catch (corrupt: SQLiteException) {
            // Not a database at all (SQLITE_NOTADB) or a damaged header.
            throw StoreIntegrityException(listOf(corrupt.message ?: "user_version failed"), corrupt)
        }
        val checkIntegrity = integrityCheckDue(databaseVersion, nowMillis)
        if (checkIntegrity) {
            val problems = try {
                executor.query("PRAGMA quick_check") { it.text(0) }
            } catch (corrupt: SQLiteException) {
                // Damage bad enough that the check itself fails (SQLITE_CORRUPT, SQLITE_NOTADB).
                throw StoreIntegrityException(listOf(corrupt.message ?: "quick_check failed"), corrupt)
            }
            if (problems != listOf("ok")) throw StoreIntegrityException(problems)
        }
        if (databaseVersion > ClientMigrations.currentVersion) {
            throw NewerSchemaException(databaseVersion, ClientMigrations.currentVersion)
        }
        for (version in databaseVersion until ClientMigrations.currentVersion) {
            connection.immediateTransaction {
                for (sql in ClientMigrations.all[version]) connection.executeSQL(sql)
                connection.executeSQL("PRAGMA user_version = ${version + 1}")
            }
        }
        connection.immediateTransaction {
            if (checkIntegrity) ClientSql.setDeviceValue(executor, ClientSql.INTEGRITY_CHECKED_AT_KEY, nowMillis.toString())
            val existing = ClientSql.deviceValue(executor, ClientSql.DEVICE_ID_KEY)
            if (existing != null) {
                DeviceId(existing)
            } else {
                val created = DeviceId(newUuidV7())
                ClientSql.setDeviceValue(executor, ClientSql.DEVICE_ID_KEY, created.value)
                created
            }
        }
    }

    /**
     * Whether this open runs `PRAGMA quick_check` (docs/web-load-perf.md P5): it reads the whole file, so not at every
     * open any more, but when the database has no record of a passed check (new, or from before this rule, or the record
     * can't be read), when the last one is older than [INTEGRITY_CHECK_INTERVAL_MILLIS], when the clock went back, and
     * before a migration (so an upgrade never writes into a damaged file). A crash needs no extra check: SQLite's
     * rollback journal keeps every commit atomic; quick_check is for damage underneath (storage, a bug).
     */
    private suspend fun integrityCheckDue(databaseVersion: Int, nowMillis: Long): Boolean {
        if (databaseVersion != ClientMigrations.currentVersion) return true
        val checkedAt = try {
            ClientSql.deviceValue(executor, ClientSql.INTEGRITY_CHECKED_AT_KEY)?.toLongOrNull()
        } catch (unreadable: SQLiteException) {
            null
        } ?: return true
        val age = nowMillis - checkedAt
        return age < 0 || age > INTEGRITY_CHECK_INTERVAL_MILLIS
    }

    companion object {
        /** How long a passed `quick_check` counts ([integrityCheckDue]): a week. */
        const val INTEGRITY_CHECK_INTERVAL_MILLIS: Long = 7L * 24 * 60 * 60 * 1000

        /**
         * How long a statement waits for another connection's lock before SQLITE_BUSY. Short: the wait blocks the
         * calling thread, which on desktop can be the UI thread; contention is brief (one app instance per data
         * directory, SingleInstance.kt), so this covers a moment's overlap, not a second writer.
         */
        const val BUSY_TIMEOUT_MILLIS: Long = 2_000
    }
}

/** Queries on the client-only tables (docs/operations.md §5.1). */
internal object ClientSql {
    const val DEVICE_ID_KEY = "device_id"

    /** When `PRAGMA quick_check` last passed (epoch ms; [ClientDatabase.prepare]). A key of the `device` table: no migration. */
    const val INTEGRITY_CHECKED_AT_KEY = "integrity_checked_at"
    const val NEXT_DEVICE_SEQUENCE_KEY = "next_device_sequence"

    /**
     * The device's text clock counter (docs/rtc.md §2.4, "Clock allocation", `LocalOperationWriter.textClocks`): past
     * every clock of this device in any operation it wrote. A key of the `device` table, so no migration: absent
     * (before R2 hardening) it starts at 0, and allocation never goes below a block's own next clock anyway.
     */
    const val NEXT_TEXT_CLOCK_KEY = "next_text_clock"
    const val SERVER_WORKSPACE_ID_KEY = "server_workspace_id"

    /** The user the database belongs to ([SyncStorage.claimOwner]); a key of the `device` table, so no migration. */
    const val OWNER_USER_KEY = "owner_user_id"

    /**
     * The refused operations the user has seen and closed ([SyncStorage.acknowledgeRejected]): their ids, one per line.
     * They stay in `rejected_operations` (Export my changes) but no longer need attention. A key of the `device` table,
     * so no migration.
     */
    const val ACKNOWLEDGED_REJECTIONS_KEY = "acknowledged_rejections"

    /** The sealed cursor of the last feed applied (A18); absent: none yet (the next feed is the whole state). */
    const val FEED_CURSOR_KEY = "feed_cursor"

    /** The feed header's `complete`, role and rights (M8.3): the device's replica of its own access. */
    const val ACCESS_COMPLETE_KEY = "access_complete"
    const val ACCESS_ROLE_KEY = "access_role"
    const val ACCESS_CAPABILITIES_KEY = "access_capabilities"

    /** When the device last applied a feed (confirmed its access with the server). */
    const val ACCESS_CONFIRMED_AT_KEY = "access_confirmed_at"

    const val INSERT_OUTBOX =
        "INSERT INTO outbox(device_sequence, operation_id, operation_json, created_at) VALUES (?, ?, ?, ?)"
    const val SELECT_OUTBOX = "SELECT device_sequence, operation_json FROM outbox ORDER BY device_sequence"
    const val SELECT_OUTBOX_ROWS = "SELECT device_sequence, operation_id, operation_json, created_at FROM outbox ORDER BY device_sequence"
    const val SELECT_OUTBOX_BY_OPERATION_ID = "SELECT device_sequence, operation_json FROM outbox WHERE operation_id = ?"
    const val DELETE_OUTBOX = "DELETE FROM outbox WHERE device_sequence = ?"
    const val COUNT_OUTBOX = "SELECT COUNT(*) FROM outbox"
    const val SELECT_OUTBOX_AFTER =
        "SELECT device_sequence, operation_id, operation_json FROM outbox WHERE device_sequence > ? ORDER BY device_sequence LIMIT ?"
    const val SELECT_REJECTED =
        "SELECT operation_id, operation_json, reason, detail, rejected_at FROM rejected_operations ORDER BY rejected_at, operation_id"

    const val INSERT_BEFORE_IMAGE =
        "INSERT INTO pending_before_images(device_sequence, ordinal, entity_kind, entity_id, before_json) VALUES (?, ?, ?, ?, ?)"
    const val SELECT_BEFORE_IMAGES_NEWEST_FIRST =
        "SELECT entity_kind, entity_id, before_json FROM pending_before_images ORDER BY device_sequence DESC, ordinal DESC"
    const val DELETE_ALL_BEFORE_IMAGES = "DELETE FROM pending_before_images"

    /** This device's own confirmed operations (A22: devices keep only their own; prunable, never needed for correctness). */
    const val INSERT_OWN_OPERATION =
        "INSERT OR IGNORE INTO operation_log(device_sequence, operation_id, operation_json, confirmed_at) VALUES (?, ?, ?, ?)"
    const val SELECT_OUTBOX_THROUGH =
        "SELECT device_sequence, operation_id, operation_json FROM outbox WHERE device_sequence <= ? ORDER BY device_sequence"

    // Removing a scope (A21): a page and everything on it, a type with its properties and description pages, a view.
    const val SELECT_DESCRIPTION_PAGES = "SELECT id FROM pages WHERE description_of = ?"
    const val DELETE_PROPERTIES_OF_TYPE = "DELETE FROM type_properties WHERE type_id = ?"
    const val DELETE_TYPE = "DELETE FROM types WHERE id = ?"
    const val DELETE_SAVED_VIEW = "DELETE FROM saved_views WHERE id = ?"
    /**
     * A page's property values scope (`pageValues`, accounts.md A16 "Property access per share"): every value row but
     * the tags (`n:tags` and its elements stay with the page) and the preview overrides.
     */
    val DELETE_PAGE_VALUES: List<String> = listOf(
        "DELETE FROM property_values WHERE page_id = ? AND path <> 'n:tags' AND substr(path, 1, 7) <> ('n:tags' || char(31))",
        "DELETE FROM page_previews WHERE page_id = ?",
    )

    val DELETE_PAGE_CONTENT: List<String> = listOf(
        "DELETE FROM local_block_state WHERE block_id IN (SELECT id FROM blocks WHERE page_id = ?)",
        "DELETE FROM blocks WHERE page_id = ?",
        "DELETE FROM type_memberships WHERE page_id = ?",
        "DELETE FROM property_values WHERE page_id = ?",
        "DELETE FROM page_previews WHERE page_id = ?",
        // docs/comments.md §8: a page's comments are in its scope and leave with it.
        "DELETE FROM comments WHERE page_id = ?",
        "DELETE FROM comment_threads WHERE page_id = ?",
        // docs/iterations.md §13: iterations are in the page's scope too, and their cached snapshots go with them.
        "DELETE FROM page_iterations WHERE page_id = ?",
        "DELETE FROM iteration_cache WHERE page_id = ?",
        "DELETE FROM local_page_state WHERE page_id = ?",
        "DELETE FROM pages WHERE id = ?",
    )
    const val INSERT_REJECTED =
        "INSERT OR REPLACE INTO rejected_operations(operation_id, operation_json, reason, detail, rejected_at) VALUES (?, ?, ?, ?, ?)"
    const val DELETE_REJECTED = "DELETE FROM rejected_operations WHERE operation_id = ?"

    const val DELETE_SYNC_VALUE = "DELETE FROM sync_state WHERE key = ?"

    // Per-device UI state per page (ui-properties.md B6), never synced.
    const val SELECT_PROPERTIES_EXPANDED = "SELECT properties_expanded FROM local_page_state WHERE page_id = ?"
    const val SELECT_EXPANDED_PAGES = "SELECT page_id FROM local_page_state WHERE properties_expanded = 1"
    const val UPSERT_PROPERTIES_EXPANDED = "INSERT OR REPLACE INTO local_page_state(page_id, properties_expanded) VALUES (?, 1)"
    const val DELETE_PAGE_STATE = "DELETE FROM local_page_state WHERE page_id = ?"

    // Per-device UI state per database block (docs/databases.md D1.2), never synced.
    const val SELECT_ACTIVE_SLOT = "SELECT active_slot FROM local_block_state WHERE block_id = ?"
    const val UPSERT_ACTIVE_SLOT = "INSERT OR REPLACE INTO local_block_state(block_id, active_slot) VALUES (?, ?)"

    // Database blocks (D12's rename rewrite): the fence prefix narrows, Kotlin confirms.
    const val SELECT_DATABASE_BLOCKS = "SELECT id, page_id, text FROM blocks WHERE deleted = 0 AND text LIKE '```hiki-database%' ORDER BY id"
    const val SELECT_PAGE_TYPE_IDS = "SELECT type_id FROM type_memberships WHERE page_id = ? AND deleted = 0 ORDER BY type_id"

    /** Candidates for inline formulas (D9): blocks whose text contains `{=` (checked by the parser after). */
    const val SELECT_INLINE_FORMULA_BLOCKS = "SELECT id, page_id, text FROM blocks WHERE deleted = 0 AND instr(text, '{=') > 0 ORDER BY id"

    /** Every block that may hold a formula (G20's reference index): database blocks and `{=` candidates. */
    const val SELECT_FORMULA_BLOCKS =
        "SELECT id, text FROM blocks WHERE deleted = 0 AND (text LIKE '```hiki-database%' OR instr(text, '{=') > 0) ORDER BY id"

    const val INSERT_STAGED_PAGE =
        "INSERT OR REPLACE INTO snapshot_pages(${RowSql.PAGE_COLUMNS}) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
    const val INSERT_STAGED_BLOCK =
        "INSERT OR REPLACE INTO snapshot_blocks(${RowSql.BLOCK_COLUMNS}) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
    const val INSERT_STAGED_TYPE = "INSERT OR REPLACE INTO snapshot_types(${RowSql.TYPE_COLUMNS}) VALUES (?, ?, ?, ?)"
    const val INSERT_STAGED_PROPERTY =
        "INSERT OR REPLACE INTO snapshot_type_properties(${RowSql.PROPERTY_COLUMNS}) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
    const val INSERT_STAGED_PREVIEW = "INSERT OR REPLACE INTO snapshot_page_previews(${RowSql.PREVIEW_COLUMNS}) VALUES (?, ?, ?, ?)"
    const val INSERT_STAGED_SAVED_VIEW = "INSERT OR REPLACE INTO snapshot_saved_views(${RowSql.SAVED_VIEW_COLUMNS}) VALUES (?, ?, ?)"
    const val INSERT_STAGED_COMMENT_THREAD =
        "INSERT OR REPLACE INTO snapshot_comment_threads(${RowSql.COMMENT_THREAD_COLUMNS}) VALUES (?, ?, ?, ?, ?)"
    const val INSERT_STAGED_COMMENT = "INSERT OR REPLACE INTO snapshot_comments(${RowSql.COMMENT_COLUMNS}) VALUES (?, ?, ?, ?, ?)"
    const val INSERT_STAGED_PAGE_ITERATION =
        "INSERT OR REPLACE INTO snapshot_page_iterations(${RowSql.PAGE_ITERATION_COLUMNS}) VALUES (?, ?, ?, ?, ?)"

    /** Live database blocks that mention [1] (a saved view id) in their text (D11.3, "used on N pages"). */
    const val SELECT_DATABASE_BLOCKS_MENTIONING =
        "SELECT ${RowSql.BLOCK_COLUMNS} FROM blocks " +
            "WHERE deleted = 0 AND text LIKE '```hiki-database%' AND instr(text, ?) > 0 ORDER BY id"

    /** Live embed blocks whose text names [1] (a page id): what embeds a page (docs/embeds.md §6.2 "Embedded in"). */
    const val SELECT_EMBED_BLOCKS_MENTIONING =
        "SELECT ${RowSql.BLOCK_COLUMNS} FROM blocks " +
            "WHERE deleted = 0 AND text LIKE '```hiki-embed%' AND instr(text, ?) > 0 ORDER BY id"

    /** Every live database block, as whole rows (D11.3). */
    const val SELECT_DATABASE_BLOCK_ROWS =
        "SELECT ${RowSql.BLOCK_COLUMNS} FROM blocks " +
            "WHERE deleted = 0 AND text LIKE '```hiki-database%' ORDER BY id"
    const val INSERT_STAGED_MEMBERSHIP = "INSERT OR REPLACE INTO snapshot_type_memberships(${RowSql.MEMBERSHIP_COLUMNS}) VALUES (?, ?, ?, ?, ?)"
    const val INSERT_STAGED_VALUE =
        "INSERT OR REPLACE INTO snapshot_property_values(${RowSql.VALUE_COLUMNS}) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"

    private class StagingTable(val live: String, val staging: String, val columns: String)

    /** Live table, staging table and columns, in the order of [io.hiki.core.sync.SnapshotEnd]'s counts. */
    private val stagingTables: List<StagingTable> = listOf(
        StagingTable("pages", "snapshot_pages", RowSql.PAGE_COLUMNS),
        StagingTable("blocks", "snapshot_blocks", RowSql.BLOCK_COLUMNS),
        StagingTable("types", "snapshot_types", RowSql.TYPE_COLUMNS),
        StagingTable("type_properties", "snapshot_type_properties", RowSql.PROPERTY_COLUMNS),
        StagingTable("type_memberships", "snapshot_type_memberships", RowSql.MEMBERSHIP_COLUMNS),
        StagingTable("property_values", "snapshot_property_values", RowSql.VALUE_COLUMNS),
        StagingTable("page_previews", "snapshot_page_previews", RowSql.PREVIEW_COLUMNS),
        StagingTable("saved_views", "snapshot_saved_views", RowSql.SAVED_VIEW_COLUMNS),
        StagingTable("comment_threads", "snapshot_comment_threads", RowSql.COMMENT_THREAD_COLUMNS),
        StagingTable("comments", "snapshot_comments", RowSql.COMMENT_COLUMNS),
        StagingTable("page_iterations", "snapshot_page_iterations", RowSql.PAGE_ITERATION_COLUMNS),
    )

    /** The number of staging tables ([COUNT_STAGED_ROWS]'s columns). */
    val STAGED_TABLE_COUNT: Int get() = stagingTables.size

    val CLEAR_STAGED_TABLES: List<String> = stagingTables.map { "DELETE FROM ${it.staging}" }

    /** Row counts of the staging tables, in the order of [io.hiki.core.sync.SnapshotEnd]'s fields. */
    val COUNT_STAGED_ROWS: String = "SELECT " + stagingTables.joinToString(", ") { "(SELECT COUNT(*) FROM ${it.staging})" }

    /** A staged feed that is the whole state (`replace`, A18): the confirmed rows become exactly the staged ones. */
    val REPLACE_WITH_STAGED_FEED: List<String> =
        stagingTables.map { "DELETE FROM ${it.live}" } +
            stagingTables.map { "INSERT INTO ${it.live}(${it.columns}) SELECT ${it.columns} FROM ${it.staging}" } +
            CLEAR_STAGED_TABLES

    /** A staged diff (A18): the staged rows replace or add to the confirmed ones. */
    val MERGE_STAGED_FEED: List<String> =
        stagingTables.map { "INSERT OR REPLACE INTO ${it.live}(${it.columns}) SELECT ${it.columns} FROM ${it.staging}" } +
            CLEAR_STAGED_TABLES

    private const val SELECT_DEVICE_VALUE = "SELECT value FROM device WHERE key = ?"
    private const val UPSERT_DEVICE_VALUE = "INSERT OR REPLACE INTO device(key, value) VALUES (?, ?)"
    private const val SELECT_SYNC_VALUE = "SELECT value FROM sync_state WHERE key = ?"
    private const val UPSERT_SYNC_VALUE = "INSERT OR REPLACE INTO sync_state(key, value) VALUES (?, ?)"

    suspend fun deviceValue(executor: SqlExecutor, key: String): String? =
        executor.query(SELECT_DEVICE_VALUE, listOf(SqlValue.Text(key))) { it.text(0) }.firstOrNull()

    suspend fun setDeviceValue(executor: SqlExecutor, key: String, value: String) =
        executor.execute(UPSERT_DEVICE_VALUE, listOf(SqlValue.Text(key), SqlValue.Text(value)))

    suspend fun syncValue(executor: SqlExecutor, key: String): String? =
        executor.query(SELECT_SYNC_VALUE, listOf(SqlValue.Text(key))) { it.text(0) }.firstOrNull()

    suspend fun setSyncValue(executor: SqlExecutor, key: String, value: String) =
        executor.execute(UPSERT_SYNC_VALUE, listOf(SqlValue.Text(key), SqlValue.Text(value)))
}
