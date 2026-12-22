package io.hiki.server

import io.hiki.core.sql.RowSql

/**
 * The row feed's tables (accounts.md A18, §11.2, server schema 10) and the one statement a feed reads.
 *
 * - `row_versions`: one entry per content row, its scope now and the server sequence of its last write
 *   (`changed_at`), updated in place by the writer for every row write, so it never grows with history.
 * - `row_departures`: a row left a scope (a block moved between pages). Kept 90 days (by the operations' receive
 *   time); a cursor older than that gets every row of its scopes again, never a reset.
 * - `replicas` and `replica_scopes`: the client view records (CVR). A replica holds generation `acked_generation`;
 *   a feed that changes its scope set stores the next generation as pending; presenting a cursor of the pending one
 *   acknowledges it (the older one is deleted), presenting the old one again recomputes against it (a lost response
 *   loses nothing).
 */
internal object RowFeedSchema {
    val tables: List<String> = listOf(
        """CREATE TABLE row_versions(
            entity_kind TEXT NOT NULL,
            entity_id TEXT NOT NULL,
            scope_kind TEXT NOT NULL,
            scope_id TEXT NOT NULL,
            changed_at INTEGER NOT NULL,
            PRIMARY KEY(entity_kind, entity_id))""",
        "CREATE INDEX row_versions_scope ON row_versions(scope_kind, scope_id, changed_at)",
        "CREATE INDEX row_versions_changed ON row_versions(changed_at)",
        """CREATE TABLE row_departures(
            entity_kind TEXT NOT NULL,
            entity_id TEXT NOT NULL,
            from_scope_kind TEXT NOT NULL,
            from_scope_id TEXT NOT NULL,
            at INTEGER NOT NULL)""",
        "CREATE INDEX row_departures_at ON row_departures(from_scope_kind, from_scope_id, at)",
        "CREATE INDEX row_departures_since ON row_departures(at)",
        """CREATE TABLE replicas(
            id TEXT PRIMARY KEY NOT NULL,
            principal_key TEXT NOT NULL,
            device_id TEXT,
            mode TEXT NOT NULL,
            acked_generation INTEGER NOT NULL,
            pending_generation INTEGER,
            created_at INTEGER NOT NULL,
            last_feed_at INTEGER NOT NULL,
            last_through_sequence INTEGER NOT NULL DEFAULT 0,
            last_feed_rows INTEGER NOT NULL DEFAULT 0,
            last_feed_removals INTEGER NOT NULL DEFAULT 0,
            feed_count INTEGER NOT NULL DEFAULT 0)""",
        """CREATE TABLE replica_scopes(
            replica_id TEXT NOT NULL,
            generation INTEGER NOT NULL,
            scope_kind TEXT NOT NULL,
            scope_id TEXT NOT NULL,
            PRIMARY KEY(replica_id, generation, scope_kind, scope_id))""",
    )

    /**
     * Existing rows get a version entry with `changed_at = 0` (every replica starts without a cursor, so each receives
     * them with its first, full feed). Scopes as in [io.hiki.core.sync.feedScopeOf]: a description page and what is on
     * it belong to its type.
     */
    val backfill: List<String> = listOf(
        "INSERT INTO row_versions SELECT 'page', id, CASE WHEN description_of IS NULL THEN 'page' ELSE 'type' END, " +
            "COALESCE(description_of, id), 0 FROM pages",
    ) + listOf("blocks" to "block", "type_memberships" to "membership", "property_values" to "value", "page_previews" to "preview").map { (table, kind) ->
        "INSERT INTO row_versions SELECT '$kind', row.id, CASE WHEN page.description_of IS NULL THEN 'page' ELSE 'type' END, " +
            "COALESCE(page.description_of, row.page_id), 0 FROM $table row LEFT JOIN pages page ON page.id = row.page_id"
    } + listOf(
        "INSERT INTO row_versions SELECT 'type', id, 'type', id, 0 FROM types",
        "INSERT INTO row_versions SELECT 'property', id, 'type', type_id, 0 FROM type_properties",
        "INSERT INTO row_versions SELECT 'savedView', id, 'savedView', id, 0 FROM saved_views",
    )

    /** The incarnation a device last pushed in (filled at startup for older rows); see [ServerSchema.INCARNATION_KEY]. */
    val devicesIncarnation: List<String> = listOf("ALTER TABLE devices ADD COLUMN incarnation TEXT")

    const val SELECT_ROW_SCOPE = "SELECT scope_kind, scope_id FROM row_versions WHERE entity_kind = ? AND entity_id = ?"
    const val UPSERT_ROW_VERSION =
        "INSERT OR REPLACE INTO row_versions(entity_kind, entity_id, scope_kind, scope_id, changed_at) VALUES (?, ?, ?, ?, ?)"
    const val DELETE_ROW_VERSION = "DELETE FROM row_versions WHERE entity_kind = ? AND entity_id = ?"
    const val INSERT_DEPARTURE =
        "INSERT INTO row_departures(entity_kind, entity_id, from_scope_kind, from_scope_id, at) VALUES (?, ?, ?, ?, ?)"

    /** Row parts of [FEED_QUERY]: part number, table and its [RowSql] columns, in the order rows are streamed. */
    class RowPart(val part: Long, val entityKind: String, val table: String, val columns: String)

    val rowParts: List<RowPart> = listOf(
        RowPart(10, "page", "pages", RowSql.PAGE_COLUMNS),
        RowPart(11, "block", "blocks", RowSql.BLOCK_COLUMNS),
        RowPart(12, "type", "types", RowSql.TYPE_COLUMNS),
        RowPart(13, "property", "type_properties", RowSql.PROPERTY_COLUMNS),
        RowPart(14, "membership", "type_memberships", RowSql.MEMBERSHIP_COLUMNS),
        RowPart(15, "value", "property_values", RowSql.VALUE_COLUMNS),
        RowPart(16, "preview", "page_previews", RowSql.PREVIEW_COLUMNS),
        RowPart(17, "savedView", "saved_views", RowSql.SAVED_VIEW_COLUMNS),
        // docs/comments.md §8: comments are rows of their page's scope (OPS_VERSION 22).
        RowPart(18, "commentThread", "comment_threads", RowSql.COMMENT_THREAD_COLUMNS),
        RowPart(19, "comment", "comments", RowSql.COMMENT_COLUMNS),
        // docs/iterations.md §7.4: iteration metadata rows of their page's scope (OPS_VERSION 27).
        RowPart(20, "pageIteration", "page_iterations", RowSql.PAGE_ITERATION_COLUMNS),
    )

    const val HEADER_PART = 0L
    const val ADDED_SCOPE_PART = 1L
    const val REMOVED_SCOPE_PART = 2L
    const val DEPARTURE_PART = 3L
    const val REJECTION_PART = 4L

    /** Columns of a row part before the row's own: part, scope kind, scope id, changed at. */
    const val ROW_PREFIX_COLUMNS = 4

    /** Columns after the part column: the widest part (a property row: 3 + 14). */
    private const val WIDTH = 17

    /**
     * One statement, so everything comes from one consistent read of the WAL (A18: "one read transaction at
     * `S = latestSequence`"). Parameters: ?1 the acknowledged scopes as a JSON array of `[kind, id]`, ?2 the cursor's
     * sequence (0: none), ?3 the requesting device, ?4 the device sequence below which rejections were already reported.
     *
     * Parts, in order: the header (S and the device's confirmed sequence), the scopes added and removed (now vs.
     * acknowledged), the departures after ?2 (only with an acknowledged set), the device's rejections after ?4, then
     * the rows that may be sent: those written after ?2 and every row of an added scope. The scopes that exist are read
     * from their anchor rows (a page that isn't a description page, a type, a saved view); every row's scope has one.
     *
     * **Filtering (M8.3):** ?5 is the principal's visible scopes as a JSON array of `[kind, id]` (from the access snapshot
     * the writer published with the commit at S), or NULL for the **fast path** of a complete principal: then the scopes
     * are read from their anchors, which must give byte-identical feeds (A35 suite 5). ?6 is a JSON array of page ids
     * to send again (their projection changed, A15). The header also reads the **access version** (`access_log`'s
     * largest id): the feed is filtered with the snapshot only if the header's (S, access version) is the snapshot's
     * (G28); otherwise it is discarded before any byte is sent and read again with the newer snapshot.
     */
    val FEED_QUERY: String = buildString {
        append(
            """WITH acked(scope_kind, scope_id) AS (
                SELECT json_extract(value, '$[0]'), json_extract(value, '$[1]') FROM json_each(?1)),
            current_scopes(scope_kind, scope_id) AS (
                SELECT 'page', id FROM pages WHERE description_of IS NULL AND ?5 IS NULL
                UNION ALL SELECT 'pageValues', id FROM pages WHERE description_of IS NULL AND ?5 IS NULL
                UNION ALL SELECT 'type', id FROM types WHERE ?5 IS NULL
                UNION ALL SELECT 'savedView', id FROM saved_views WHERE ?5 IS NULL
                UNION ALL SELECT json_extract(value, '$[0]'), json_extract(value, '$[1]') FROM json_each(?5)),
            added(scope_kind, scope_id) AS (
                SELECT scope_kind, scope_id FROM current_scopes EXCEPT SELECT scope_kind, scope_id FROM acked),
            selected AS MATERIALIZED (
                SELECT entity_kind, entity_id, scope_kind, scope_id, changed_at FROM row_versions WHERE changed_at > ?2
                UNION ALL
                SELECT rv.entity_kind, rv.entity_id, rv.scope_kind, rv.scope_id, rv.changed_at
                FROM added JOIN row_versions rv ON rv.scope_kind = added.scope_kind AND rv.scope_id = added.scope_id
                WHERE rv.changed_at <= ?2
                UNION ALL
                SELECT rv.entity_kind, rv.entity_id, rv.scope_kind, rv.scope_id, rv.changed_at
                FROM json_each(?6) resend JOIN row_versions rv ON rv.entity_kind = 'page' AND rv.entity_id = resend.value
                WHERE rv.changed_at <= ?2)
            """.trimIndent(),
        )
        append('\n')
        val parts = listOf(
            part(
                HEADER_PART,
                listOf(
                    "(SELECT COALESCE(MAX(server_sequence), 0) FROM operations)",
                    "(SELECT COALESCE(MAX(last_device_sequence), 0) FROM devices WHERE device_id = ?3)",
                    "(SELECT COALESCE(MAX(id), 0) FROM access_log)",
                ),
                from = null,
            ),
            part(ADDED_SCOPE_PART, listOf("scope_kind", "scope_id"), "added"),
            part(
                REMOVED_SCOPE_PART,
                listOf("scope_kind", "scope_id"),
                "(SELECT scope_kind, scope_id FROM acked EXCEPT SELECT scope_kind, scope_id FROM current_scopes)",
            ),
            part(
                DEPARTURE_PART,
                listOf("d.entity_kind", "d.entity_id", "d.from_scope_kind", "d.from_scope_id", "d.at", "rv.scope_kind", "rv.scope_id"),
                "row_departures d LEFT JOIN row_versions rv ON rv.entity_kind = d.entity_kind AND rv.entity_id = d.entity_id " +
                    "WHERE d.at > ?2 AND EXISTS (SELECT 1 FROM acked)",
            ),
            part(
                REJECTION_PART,
                listOf("operation_id", "device_sequence", "reason", "detail"),
                "rejected_operations WHERE device_id = ?3 AND device_sequence > ?4",
            ),
        ) + rowParts.map { rowPart ->
            part(
                rowPart.part,
                listOf("s.scope_kind", "s.scope_id", "s.changed_at") + rowPart.columns.split(", ").map { "t.$it" },
                "selected s JOIN ${rowPart.table} t ON t.id = s.entity_id WHERE s.entity_kind = '${rowPart.entityKind}'",
            )
        }
        append(parts.joinToString("\nUNION ALL\n"))
    }

    private fun part(number: Long, columns: List<String>, from: String?): String {
        check(columns.size <= WIDTH) { "feed part $number is wider than $WIDTH" }
        val padded = columns + List(WIDTH - columns.size) { "NULL" }
        return "SELECT $number, " + padded.joinToString(", ") + (from?.let { " FROM $it" } ?: "")
    }
}
