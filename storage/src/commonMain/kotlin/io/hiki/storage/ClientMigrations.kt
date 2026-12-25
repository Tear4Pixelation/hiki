package io.hiki.storage

import io.hiki.core.sql.SharedSchema

/**
 * The client schema's forward-only migrations (docs/operations.md §5.1); index `i` migrates from version `i` to
 * `i + 1`. Each runs in its own transaction and is tracked with `PRAGMA user_version`.
 *
 * Released migrations never change: a database that ran them must end up identical to a fresh one. The `pages` and
 * `blocks` tables must end up as [SharedSchema] defines them (checked by a test).
 */
internal object ClientMigrations {
    /** Version 1 (M1, the prototype schema). Frozen. */
    private val toVersion1: List<String> = listOf(
        """CREATE TABLE pages(
                    id TEXT PRIMARY KEY NOT NULL,
                    parent_id TEXT,
                    position TEXT NOT NULL,
                    title TEXT NOT NULL,
                    deleted INTEGER NOT NULL DEFAULT 0)""",
        """CREATE TABLE blocks(
                    id TEXT PRIMARY KEY NOT NULL,
                    page_id TEXT NOT NULL,
                    position TEXT NOT NULL,
                    text TEXT NOT NULL,
                    text_version INTEGER NOT NULL DEFAULT 0,
                    deleted INTEGER NOT NULL DEFAULT 0)""",
        "CREATE INDEX blocks_by_page ON blocks(page_id, deleted, position, id)",
        """CREATE TABLE outbox(
                    sequence INTEGER PRIMARY KEY AUTOINCREMENT,
                    operation_id TEXT NOT NULL UNIQUE,
                    operation_json TEXT NOT NULL)""",
        "CREATE TABLE sync_state(key TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL)",
        "CREATE TABLE device(key TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL)",
    )

    /**
     * Version 2 (M2): operations. Trash columns, the text writer, the page tree index, and the outbox, before-image,
     * operation log and rejected operation tables. `sync_state` and `device` stay key-value tables.
     *
     * The version 1 outbox is dropped: no version 1 code ever wrote to it (operations did not exist yet), and its
     * rows would have no operation format to convert from.
     */
    private val toVersion2: List<String> = listOf(
        "ALTER TABLE pages ADD COLUMN deleted_at TEXT",
        "ALTER TABLE blocks ADD COLUMN text_device_id TEXT",
        SharedSchema.CREATE_PAGES_BY_PARENT,
        "DROP TABLE outbox",
        """CREATE TABLE outbox(
            device_sequence INTEGER PRIMARY KEY NOT NULL,
            operation_id TEXT NOT NULL UNIQUE,
            operation_json TEXT NOT NULL,
            created_at TEXT NOT NULL,
            push_attempts INTEGER NOT NULL DEFAULT 0,
            last_error TEXT)""",
        """CREATE TABLE pending_before_images(
            device_sequence INTEGER NOT NULL,
            ordinal INTEGER NOT NULL,
            entity_kind TEXT NOT NULL,
            entity_id TEXT NOT NULL,
            before_json TEXT,
            PRIMARY KEY(device_sequence, ordinal))""",
        """CREATE TABLE operation_log(
            server_sequence INTEGER PRIMARY KEY NOT NULL,
            operation_id TEXT NOT NULL UNIQUE,
            operation_json TEXT NOT NULL)""",
        """CREATE TABLE rejected_operations(
            operation_id TEXT PRIMARY KEY NOT NULL,
            operation_json TEXT NOT NULL,
            reason TEXT NOT NULL,
            detail TEXT NOT NULL,
            rejected_at TEXT NOT NULL)""",
    )

    /**
     * Version 3 (M3): staging tables for a snapshot download (§6.2). Rows are streamed into them in small
     * transactions, then swapped into `pages`/`blocks` in one rebase, so the download never holds the database.
     */
    private val toVersion3: List<String> = listOf(
        """CREATE TABLE snapshot_pages(
            id TEXT PRIMARY KEY NOT NULL,
            parent_id TEXT,
            position TEXT NOT NULL,
            title TEXT NOT NULL,
            deleted INTEGER NOT NULL DEFAULT 0,
            deleted_at TEXT)""",
        """CREATE TABLE snapshot_blocks(
            id TEXT PRIMARY KEY NOT NULL,
            page_id TEXT NOT NULL,
            position TEXT NOT NULL,
            text TEXT NOT NULL,
            text_version INTEGER NOT NULL DEFAULT 0,
            deleted INTEGER NOT NULL DEFAULT 0,
            text_device_id TEXT)""",
    )

    /**
     * Version 4 (M6): the property tables (docs/properties.md §5.1, frozen in [SharedSchema.propertyTablesM6]) and
     * their snapshot staging copies.
     */
    private val toVersion4: List<String> = SharedSchema.propertyTablesM6 + listOf(
        """CREATE TABLE snapshot_types(
            id TEXT PRIMARY KEY NOT NULL,
            name TEXT NOT NULL,
            deleted INTEGER NOT NULL DEFAULT 0)""",
        """CREATE TABLE snapshot_type_properties(
            id TEXT PRIMARY KEY NOT NULL,
            type_id TEXT NOT NULL,
            name TEXT NOT NULL,
            value_type TEXT NOT NULL,
            may_be_empty INTEGER NOT NULL,
            shareable INTEGER NOT NULL,
            default_value TEXT,
            position TEXT NOT NULL,
            deleted INTEGER NOT NULL DEFAULT 0)""",
        """CREATE TABLE snapshot_type_memberships(
            id TEXT PRIMARY KEY NOT NULL,
            page_id TEXT NOT NULL,
            type_id TEXT NOT NULL,
            deleted INTEGER NOT NULL DEFAULT 0)""",
        """CREATE TABLE snapshot_property_values(
            id TEXT PRIMARY KEY NOT NULL,
            page_id TEXT NOT NULL,
            path TEXT NOT NULL,
            property_id TEXT,
            instance_type_id TEXT,
            value TEXT NOT NULL,
            position TEXT,
            version INTEGER NOT NULL DEFAULT 0,
            device_id TEXT,
            deleted INTEGER NOT NULL DEFAULT 0,
            bulk_mark TEXT,
            bulk_previous TEXT)""",
    )

    /**
     * Version 5 (M6, the page-properties UI's backend, ui-properties.md B1, B2, B6): the preview flag and the per-page
     * preview overrides ([SharedSchema.previewTablesM6b]) with their snapshot staging copies, and `local_page_state`,
     * per-device UI state per page (whether its properties are expanded). `local_page_state` is never synced, never
     * part of a snapshot, and survives a snapshot swap.
     */
    private val toVersion5: List<String> = SharedSchema.previewTablesM6b + listOf(
        "ALTER TABLE snapshot_type_properties ADD COLUMN preview INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE snapshot_types ADD COLUMN icon TEXT",
        "ALTER TABLE snapshot_type_memberships ADD COLUMN position TEXT",
        "ALTER TABLE snapshot_property_values ADD COLUMN declared_type TEXT",
        """CREATE TABLE snapshot_page_previews(
            id TEXT PRIMARY KEY NOT NULL,
            page_id TEXT NOT NULL,
            path TEXT NOT NULL,
            show INTEGER)""",
        """CREATE TABLE local_page_state(
            page_id TEXT PRIMARY KEY NOT NULL,
            properties_expanded INTEGER NOT NULL DEFAULT 0)""",
    )

    /**
     * Version 6 (the type editor's backend, ui-types.md T1): `pages.description_of`, which marks a type's hidden
     * description page ([SharedSchema.typeEditorM6c]), and its snapshot staging copy.
     */
    private val toVersion6: List<String> = SharedSchema.typeEditorM6c + listOf(
        "ALTER TABLE snapshot_pages ADD COLUMN description_of TEXT",
    )

    /**
     * Version 7 (subproperties and preview names, docs/properties.md §1.8): `type_properties.parent_id` and
     * `preview_name` ([SharedSchema.subpropertiesM6d]), and their snapshot staging copies.
     */
    private val toVersion7: List<String> = SharedSchema.subpropertiesM6d + listOf(
        "ALTER TABLE snapshot_type_properties ADD COLUMN parent_id TEXT",
        "ALTER TABLE snapshot_type_properties ADD COLUMN preview_name TEXT",
    )

    /**
     * Version 8 (groups are containers, docs/properties.md §1.9): a data step only, [SharedSchema.groupsAreContainersM6e]
     * (explicit empties at groups become the group). The snapshot staging tables need nothing: they are emptied
     * before every download, and snapshots come from a server that ran the same step.
     */
    private val toVersion8: List<String> = SharedSchema.groupsAreContainersM6e

    /**
     * Version 9 (databases, docs/databases.md D1.2): `local_block_state`, the view slot shown in each database block on
     * this device. Like `local_page_state`: never synced, never in a snapshot, survives a snapshot swap. (The database
     * config itself is block text and needs no table.)
     */
    private val toVersion9: List<String> = listOf(
        """CREATE TABLE local_block_state(
            block_id TEXT PRIMARY KEY NOT NULL,
            active_slot TEXT)""",
    )

    /**
     * Version 10 (late writes after a conversion to Group, docs/properties.md §1.9): `type_properties.nested_into`
     * ([SharedSchema.nestedIntoM6f]) and its snapshot staging copy.
     */
    private val toVersion10: List<String> = SharedSchema.nestedIntoM6f + listOf(
        "ALTER TABLE snapshot_type_properties ADD COLUMN nested_into TEXT",
    )

    /**
     * Version 11 (saved views, docs/databases.md D11.1): `saved_views` ([SharedSchema.savedViewsM7]) and its snapshot
     * staging copy.
     */
    private val toVersion11: List<String> = SharedSchema.savedViewsM7 + listOf(
        """CREATE TABLE snapshot_saved_views(
            id TEXT PRIMARY KEY NOT NULL,
            config TEXT NOT NULL,
            deleted INTEGER NOT NULL DEFAULT 0)""",
    )

    /**
     * Version 12 (computed properties, docs/databases.md D5.1): `type_properties.formula`
     * ([SharedSchema.computedPropertiesM7]) and its snapshot staging copy.
     */
    private val toVersion12: List<String> = SharedSchema.computedPropertiesM7 + listOf(
        "ALTER TABLE snapshot_type_properties ADD COLUMN formula TEXT",
    )

    /**
     * Version 13 (the row feed, accounts.md A18, M8.2): the device no longer pulls confirmed operations, it receives rows
     * after a sealed cursor (`sync_state.feed_cursor`). The sequence bookkeeping goes; without a cursor the next feed
     * is the whole state (`replace`), applied under the outbox, which survives. `operation_log` now holds this device's
     * own confirmed operations by device sequence (A22: devices keep only their own); the old log of every device's
     * operations is dropped (prunable, never needed for correctness). The snapshot staging tables stage large feeds.
     */
    private val toVersion13: List<String> = listOf(
        "DROP TABLE operation_log",
        """CREATE TABLE operation_log(
            device_sequence INTEGER PRIMARY KEY NOT NULL,
            operation_id TEXT NOT NULL UNIQUE,
            operation_json TEXT NOT NULL,
            confirmed_at TEXT NOT NULL)""",
        "DELETE FROM sync_state WHERE key IN ('last_applied_sequence', 'snapshot_sequence')",
    )

    /**
     * Version 14 (filtered sync, accounts.md M8.3): the principal's own level on every scope it holds, as the feed's
     * `level` lines told it (`changed_at`: when this device learned it), so the device decides locally what may be
     * edited (offline-first) and explains refused changes. Removed with its scope. The feed header's role, rights and
     * `complete` go to `sync_state`.
     */
    private val toVersion14: List<String> = listOf(
        """CREATE TABLE access_levels(
            scope_kind TEXT NOT NULL,
            scope_id TEXT NOT NULL,
            level TEXT NOT NULL,
            changed_at TEXT NOT NULL,
            PRIMARY KEY(scope_kind, scope_id))""",
    )

    /**
     * Version 15 (images in pages, docs/images.md §5): this device's file cache. `local_files` holds originals:
     * `pending` (inserted here, not uploaded: never evicted), `uploaded` (this device's own upload, its nonce kept so it
     * can upload it again), `cached` (downloaded); `failed` (refused for good). `local_file_variants` holds thumbnails:
     * `origin` `upload` (made here, waiting to be uploaded), `uploaded`, `server` (downloaded), `local` (made here for
     * viewing only). Never synced, never in a snapshot, survives a snapshot swap.
     */
    private val toVersion15: List<String> = listOf(
        """CREATE TABLE local_files(
            id TEXT PRIMARY KEY NOT NULL,
            nonce TEXT,
            mime TEXT NOT NULL,
            width INTEGER NOT NULL,
            height INTEGER NOT NULL,
            animated INTEGER NOT NULL DEFAULT 0,
            byte_size INTEGER NOT NULL,
            bytes BLOB NOT NULL,
            state TEXT NOT NULL,
            page_id TEXT,
            failure TEXT,
            created_at INTEGER NOT NULL,
            last_used_at INTEGER NOT NULL)""",
        "CREATE INDEX local_files_by_state ON local_files(state, created_at)",
        """CREATE TABLE local_file_variants(
            file_id TEXT NOT NULL,
            width INTEGER NOT NULL,
            height INTEGER NOT NULL,
            mime TEXT NOT NULL,
            bytes BLOB NOT NULL,
            origin TEXT NOT NULL,
            last_used_at INTEGER NOT NULL,
            PRIMARY KEY(file_id, width))""",
    )

    /**
     * Version 16 (real-time collaboration R2, docs/rtc.md §3): `blocks.text_state`, a block's text CRDT state
     * ([SharedSchema.ADD_BLOCK_TEXT_STATE]), and its snapshot staging copy. Existing blocks stay plain (NULL): their
     * implicit state is the seed of their text and version, so nothing is rewritten.
     */
    private val toVersion16: List<String> = listOf(
        SharedSchema.ADD_BLOCK_TEXT_STATE,
        "ALTER TABLE snapshot_blocks ADD COLUMN text_state TEXT",
    )

    /**
     * Version 17 (comments, docs/comments.md §7, OPS_VERSION 22): `comment_threads` and `comments`
     * ([SharedSchema.commentsM9]) and their snapshot staging copies. Only adds tables.
     */
    private val toVersion17: List<String> = SharedSchema.commentsM9 + listOf(
        """CREATE TABLE snapshot_comment_threads(
            id TEXT PRIMARY KEY NOT NULL,
            page_id TEXT NOT NULL,
            block_id TEXT,
            data TEXT NOT NULL,
            deleted INTEGER NOT NULL DEFAULT 0)""",
        """CREATE TABLE snapshot_comments(
            id TEXT PRIMARY KEY NOT NULL,
            thread_id TEXT NOT NULL,
            page_id TEXT NOT NULL,
            data TEXT NOT NULL,
            deleted INTEGER NOT NULL DEFAULT 0)""",
    )

    /**
     * Version 18 (epoch reset, docs/rtc-r5.md §3.1, OPS_VERSION 23): `blocks.reseeded_at`
     * ([SharedSchema.ADD_BLOCK_RESEEDED_AT]) and its snapshot staging copy. Only adds columns (NULL: never reset).
     */
    private val toVersion18: List<String> = listOf(
        SharedSchema.ADD_BLOCK_RESEEDED_AT,
        "ALTER TABLE snapshot_blocks ADD COLUMN reseeded_at INTEGER",
    )

    /**
     * Version 19 (live titles, docs/rtc-r5.md §6, OPS_VERSION 24): `pages.title_version` and `pages.title_state`
     * ([SharedSchema.liveTitlesR53]) and the same on the snapshot staging copy. Existing pages stay plain (0 / NULL):
     * their implicit state is the seed of their title. Rows this device stored while it was an older app may lack a
     * title state the server has: the server answers this app's first feed with the whole state again (its cursor was
     * issued to an older app, CoreProtocol.LIVE_TITLES_OPS_VERSION), which replaces them.
     */
    private val toVersion19: List<String> = SharedSchema.liveTitlesR53 + listOf(
        "ALTER TABLE snapshot_pages ADD COLUMN title_version INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE snapshot_pages ADD COLUMN title_state TEXT",
    )

    /**
     * Version 20 (canvas, docs/canvas.md §2, OPS_VERSION 26): `pages.layout` and `blocks.canvas`
     * ([SharedSchema.canvasC1]) and the same on the snapshot staging copies. Only adds columns. Rows this device stored
     * while it was an older app lack them: the server answers this app's first feed with the whole state again (its
     * cursor was issued to an older app, CoreProtocol.CANVAS_OPS_VERSION), which replaces them.
     */
    private val toVersion20: List<String> = SharedSchema.canvasC1 + listOf(
        "ALTER TABLE snapshot_pages ADD COLUMN layout TEXT",
        "ALTER TABLE snapshot_blocks ADD COLUMN canvas TEXT",
    )

    /**
     * Version 21 (iterations, docs/iterations.md §7.4, §15, OPS_VERSION 27): `page_iterations` ([SharedSchema.iterationsI1],
     * the rows the feed delivers) and its snapshot staging copy, and `iteration_cache` (snapshots fetched on demand, as
     * canonical JSON, LRU by `last_used`). Only adds tables.
     */
    private val toVersion21: List<String> = SharedSchema.iterationsI1 + listOf(
        """CREATE TABLE snapshot_page_iterations(
            id TEXT PRIMARY KEY NOT NULL,
            page_id TEXT NOT NULL,
            created_at INTEGER NOT NULL,
            data TEXT NOT NULL,
            deleted INTEGER NOT NULL DEFAULT 0)""",
        """CREATE TABLE iteration_cache(
            iteration_id TEXT PRIMARY KEY NOT NULL,
            page_id TEXT NOT NULL,
            manifest_hash TEXT NOT NULL,
            snapshot TEXT NOT NULL,
            bytes INTEGER NOT NULL,
            fetched_at INTEGER NOT NULL,
            last_used INTEGER NOT NULL)""",
        "CREATE INDEX iteration_cache_by_use ON iteration_cache(last_used)",
    )

    /**
     * Version 22 (files of any type, docs/files.md §8): `local_files.name`, the name a file waiting to upload was added
     * under, and `known_files`, what the server last said of the files whose chips this device shows (a `FileInfo` as
     * JSON), so chips have their current names offline.
     */
    private val toVersion22: List<String> = listOf(
        "ALTER TABLE local_files ADD COLUMN name TEXT NOT NULL DEFAULT ''",
        "CREATE TABLE known_files(id TEXT PRIMARY KEY NOT NULL, info TEXT NOT NULL)",
    )

    val all: List<List<String>> = listOf(
        toVersion1, toVersion2, toVersion3, toVersion4, toVersion5, toVersion6, toVersion7, toVersion8, toVersion9, toVersion10,
        toVersion11, toVersion12, toVersion13, toVersion14, toVersion15, toVersion16, toVersion17, toVersion18, toVersion19, toVersion20,
        toVersion21, toVersion22,
    )

    /** The schema version this build writes. */
    val currentVersion: Int get() = all.size
}

/** The database was written by a newer app version; opening it could corrupt it, so it is refused (§5.1). */
class NewerSchemaException(val databaseVersion: Int, val supportedVersion: Int) :
    IllegalStateException("Database schema version $databaseVersion is newer than this app ($supportedVersion)")

/** `PRAGMA quick_check` found problems at startup (§5.1). [problems] are SQLite's messages. */
class StoreIntegrityException(val problems: List<String>, cause: Throwable? = null) :
    IllegalStateException("The local database is damaged: ${problems.take(5).joinToString("; ")}", cause)

/**
 * The persistent database could not be opened, e.g. on web when OPFS is unavailable or another tab still holds it.
 * Never replaced by a silent in-memory database: the app shows it and may retry.
 */
class StorageUnavailableException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)
