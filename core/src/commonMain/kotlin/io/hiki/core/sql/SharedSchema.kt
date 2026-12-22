package io.hiki.core.sql

/**
 * The `pages` and `blocks` tables in their current shape, shared by the client and the server (docs/operations.md
 * §5.1, §7). Both hold materialized state; the client's tables hold the optimistic state (confirmed + pending).
 *
 * The server creates them from these statements. The client reaches the same shape through its own forward-only
 * migrations (storage `ClientMigrations`), and a storage test checks that both end up identical. When these change,
 * add a client migration as well.
 *
 * Text columns: ids are lowercase UUIDs, `position` a fractional index key (compares correctly with SQLite's
 * default BINARY collation, as keys are ASCII), `deleted_at` an ISO-8601 UTC instant.
 */
object SharedSchema {
    val createPages: String = """
        CREATE TABLE pages(
            id TEXT PRIMARY KEY NOT NULL,
            parent_id TEXT,
            position TEXT NOT NULL,
            title TEXT NOT NULL,
            deleted INTEGER NOT NULL DEFAULT 0,
            deleted_at TEXT)
    """.trimIndent()

    val createBlocks: String = """
        CREATE TABLE blocks(
            id TEXT PRIMARY KEY NOT NULL,
            page_id TEXT NOT NULL,
            position TEXT NOT NULL,
            text TEXT NOT NULL,
            text_version INTEGER NOT NULL DEFAULT 0,
            deleted INTEGER NOT NULL DEFAULT 0,
            text_device_id TEXT,
            text_state TEXT,
            reseeded_at INTEGER)
    """.trimIndent()

    /**
     * `blocks.text_state` (docs/rtc.md §3, OPS_VERSION 21): the block's text CRDT state as base64 (`Block.textState`),
     * NULL for a plain block. Client migration 16, server workspace schema 18. Stored as base64 text, the form rows
     * carry it in JSON, so no conversion on either side.
     */
    const val ADD_BLOCK_TEXT_STATE: String = "ALTER TABLE blocks ADD COLUMN text_state TEXT"

    /**
     * `blocks.reseeded_at` (docs/rtc-r5.md §3.1, OPS_VERSION 23): the text version an epoch reset gave the block
     * (`Block.reseededAt`), NULL when never reset. Client migration 18, server workspace schema 21. Only adds a column.
     */
    const val ADD_BLOCK_RESEEDED_AT: String = "ALTER TABLE blocks ADD COLUMN reseeded_at INTEGER"

    /**
     * Live titles (docs/rtc-r5.md §6, OPS_VERSION 24): `pages.title_version` (`Page.titleVersion`, 0 for every existing
     * page, which seeds as 1) and `pages.title_state` (`Page.titleState`, base64, NULL for a plain title). **Frozen**
     * once released: client migration 19 and server workspace schema 22 run exactly these statements. Only adds columns.
     */
    val liveTitlesR53: List<String> = listOf(
        "ALTER TABLE pages ADD COLUMN title_version INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE pages ADD COLUMN title_state TEXT",
    )

    /**
     * Canvas (docs/canvas.md §2.1, §2.3, OPS_VERSION 26): `pages.layout` (`Page.layout`, NULL = document, `canvas`) and
     * `blocks.canvas` (`Block.canvas`, a placement as canonical JSON, NULL = none). **Frozen** once released: client
     * migration 20 and server workspace schema 26 run exactly these statements. Only adds columns.
     */
    val canvasC1: List<String> = listOf(
        "ALTER TABLE pages ADD COLUMN layout TEXT",
        "ALTER TABLE blocks ADD COLUMN canvas TEXT",
    )

    const val CREATE_PAGES_BY_PARENT: String = "CREATE INDEX pages_by_parent ON pages(parent_id, position, id)"
    const val CREATE_BLOCKS_BY_PAGE: String = "CREATE INDEX blocks_by_page ON blocks(page_id, deleted, position, id)"

    /**
     * The property tables as they are now: the M6 shape ([propertyTablesM6]) plus [previewTablesM6b], [typeEditorM6c]
     * and [subpropertiesM6d].
     */
    val createPropertyTables: List<String> get() =
        propertyTablesM6 + previewTablesM6b + typeEditorM6c + subpropertiesM6d + nestedIntoM6f + computedPropertiesM7

    /**
     * Computed properties (docs/databases.md D5.1). **Frozen** once released: the client's migration 12 and the server's
     * schema 9 run exactly these statements (after D11 + Tag at 11 / 8).
     * `type_properties.formula` is a computed property's formula as `StoredCode` JSON (`{"text":"…","v":1}`), NULL for none.
     */
    val computedPropertiesM7: List<String> = listOf(
        "ALTER TABLE type_properties ADD COLUMN formula TEXT",
    )

    /**
     * Late writes after a conversion to Group (docs/properties.md §1.9). **Frozen** once released: the client's
     * migration 9 and the server's schema 7 run exactly these statements. `type_properties.nested_into` is the
     * subproperty that received a Group property's values when it was converted with "Move them into a subproperty"
     * (NULL otherwise).
     */
    val nestedIntoM6f: List<String> = listOf(
        "ALTER TABLE type_properties ADD COLUMN nested_into TEXT",
    )

    /**
     * Groups are containers (docs/properties.md §1.9): a data step, no new column. **Frozen** once released: the
     * client's migration 8 and the server's schema 6 run exactly these statements. An explicit empty stored at a group
     * (the slot of a Group property, a shared `s:group:` key, or an own property declared as a group) becomes the group
     * itself (`{"kind":"group"}`), contents untouched, as apply now stores such a write; a bulk change's remembered live
     * empty there likewise, so an undo restores a group. Deleted rows too (a restore must not bring an empty back).
     * The last path segment is the text after the last `\u001F` separator (`rtrim` with every other character of the
     * path strips back to it).
     */
    val groupsAreContainersM6e: List<String> = listOf(
        """
        UPDATE property_values SET value = '{"kind":"group"}'
        WHERE value = '{"kind":"empty"}' AND ($GROUP_PATH_CONDITION)
        """.trimIndent(),
        """
        UPDATE property_values SET bulk_previous = '{"value":{"kind":"group"},"deleted":false}'
        WHERE bulk_previous = '{"value":{"kind":"empty"},"deleted":false}' AND ($GROUP_PATH_CONDITION)
        """.trimIndent(),
    )

    /** A `property_values` row's path is a group's: see [groupsAreContainersM6e]. */
    private const val LAST_SEGMENT = "substr(path, length(rtrim(path, replace(path, char(31), ''))) + 1)"
    private const val GROUP_PATH_CONDITION =
        "property_id IN (SELECT id FROM type_properties WHERE value_type = '{\"kind\":\"group\"}')" +
            " OR substr($LAST_SEGMENT, 1, 8) = 's:group:'" +
            " OR (declared_type = '{\"kind\":\"group\"}' AND substr($LAST_SEGMENT, 1, 2) = 'n:')"

    /**
     * Subproperties and preview names (docs/properties.md §1.8). **Frozen** once released: the client's migration 7 and
     * the server's schema 5 run exactly these statements. `type_properties.parent_id` is the Group property a
     * subproperty belongs to (NULL for a top-level property); `preview_name` the name the collapsed preview shows.
     */
    val subpropertiesM6d: List<String> = listOf(
        "ALTER TABLE type_properties ADD COLUMN parent_id TEXT",
        "ALTER TABLE type_properties ADD COLUMN preview_name TEXT",
    )

    /**
     * The type editor's additions (ui-types.md T1). **Frozen** once released: the client's migration 6 and the
     * server's schema 4 run exactly these statements. `pages.description_of` marks a type's hidden description page
     * (the type's id); NULL for every ordinary page.
     */
    val typeEditorM6c: List<String> = listOf(
        "ALTER TABLE pages ADD COLUMN description_of TEXT",
    )

    /**
     * The page-properties UI's additions (ui-properties.md B1, B2 and the UI agent's gaps). **Frozen** once released:
     * the client's migration 5 and the server's schema 3 run exactly these statements. `type_properties.preview` is the
     * type's preview flag; `page_previews` holds one page's preview overrides (`show` 1/0, NULL = removed), entity id
     * `pageId:` + the path's storage key; `types.icon` a Material Symbols name; `type_memberships.position` the order of
     * a page's types; `property_values.declared_type` an own property's declared value type (JSON).
     */
    val previewTablesM6b: List<String> = listOf(
        "ALTER TABLE type_properties ADD COLUMN preview INTEGER NOT NULL DEFAULT 0",
        """
        CREATE TABLE page_previews(
            id TEXT PRIMARY KEY NOT NULL,
            page_id TEXT NOT NULL,
            path TEXT NOT NULL,
            show INTEGER)
        """.trimIndent(),
        "CREATE INDEX page_previews_by_page ON page_previews(page_id)",
        "ALTER TABLE types ADD COLUMN icon TEXT",
        "ALTER TABLE type_memberships ADD COLUMN position TEXT",
        "ALTER TABLE property_values ADD COLUMN declared_type TEXT",
    )

    /**
     * The property tables as M6 introduced them (docs/properties.md §5.1). **Frozen**: the client's migration 4 and the
     * server's schema 2 run exactly these statements; a later change goes into new migrations.
     *
     * `value_type`, `default_value`, `value` and `bulk_previous` hold the JSON wire forms;
     * `property_values.property_id` and `instance_type_id` are derived from the row for the indexes. Entity ids:
     * memberships `pageId:typeId`, values `pageId:` + the path's storage key.
     */
    val propertyTablesM6: List<String> = listOf(
        """
        CREATE TABLE types(
            id TEXT PRIMARY KEY NOT NULL,
            name TEXT NOT NULL,
            deleted INTEGER NOT NULL DEFAULT 0)
        """.trimIndent(),
        """
        CREATE TABLE type_properties(
            id TEXT PRIMARY KEY NOT NULL,
            type_id TEXT NOT NULL,
            name TEXT NOT NULL,
            value_type TEXT NOT NULL,
            may_be_empty INTEGER NOT NULL,
            shareable INTEGER NOT NULL,
            default_value TEXT,
            position TEXT NOT NULL,
            deleted INTEGER NOT NULL DEFAULT 0)
        """.trimIndent(),
        """
        CREATE TABLE type_memberships(
            id TEXT PRIMARY KEY NOT NULL,
            page_id TEXT NOT NULL,
            type_id TEXT NOT NULL,
            deleted INTEGER NOT NULL DEFAULT 0)
        """.trimIndent(),
        """
        CREATE TABLE property_values(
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
            bulk_previous TEXT)
        """.trimIndent(),
        "CREATE INDEX type_properties_by_type ON type_properties(type_id)",
        "CREATE INDEX type_memberships_by_type ON type_memberships(type_id, deleted)",
        "CREATE INDEX type_memberships_by_page ON type_memberships(page_id)",
        "CREATE INDEX property_values_by_page ON property_values(page_id, path)",
        "CREATE INDEX property_values_by_instance_type ON property_values(instance_type_id, deleted)",
        "CREATE INDEX property_values_by_bulk_mark ON property_values(bulk_mark)",
    )

    /**
     * Saved views (docs/databases.md D11.1). **Frozen** once released: the client's migration 11 and the server's
     * schema 8 run exactly these statements. `config` is the view's canonical JSON, kept as text like a block's text.
     */
    val savedViewsM7: List<String> = listOf(
        """
        CREATE TABLE saved_views(
            id TEXT PRIMARY KEY NOT NULL,
            config TEXT NOT NULL,
            deleted INTEGER NOT NULL DEFAULT 0)
        """.trimIndent(),
    )

    /**
     * Comments (docs/comments.md §7, OPS_VERSION 22). **Frozen** once released: the client's migration 17 and the
     * server's workspace schema 19 run exactly these statements. `data` is the row's JSON (the columns beside it are what
     * queries filter on), kept as text like a saved view's config.
     */
    val commentsM9: List<String> = listOf(
        """
        CREATE TABLE IF NOT EXISTS comment_threads(
            id TEXT PRIMARY KEY NOT NULL,
            page_id TEXT NOT NULL,
            block_id TEXT,
            data TEXT NOT NULL,
            deleted INTEGER NOT NULL DEFAULT 0)
        """.trimIndent(),
        "CREATE INDEX IF NOT EXISTS comment_threads_by_page ON comment_threads(page_id)",
        "CREATE INDEX IF NOT EXISTS comment_threads_by_block ON comment_threads(block_id)",
        """
        CREATE TABLE IF NOT EXISTS comments(
            id TEXT PRIMARY KEY NOT NULL,
            thread_id TEXT NOT NULL,
            page_id TEXT NOT NULL,
            data TEXT NOT NULL,
            deleted INTEGER NOT NULL DEFAULT 0)
        """.trimIndent(),
        "CREATE INDEX IF NOT EXISTS comments_by_thread ON comments(thread_id)",
        "CREATE INDEX IF NOT EXISTS comments_by_page ON comments(page_id)",
    )

    /**
     * Iterations (docs/iterations.md §15, OPS_VERSION 27): the metadata rows the feed delivers ([io.hiki.core.model.PageIterationRow]
     * as JSON in `data`). The snapshot objects are server-only (`iteration_objects`).
     */
    val iterationsI1: List<String> = listOf(
        """
        CREATE TABLE IF NOT EXISTS page_iterations(
            id TEXT PRIMARY KEY NOT NULL,
            page_id TEXT NOT NULL,
            created_at INTEGER NOT NULL,
            data TEXT NOT NULL,
            deleted INTEGER NOT NULL DEFAULT 0)
        """.trimIndent(),
        "CREATE INDEX IF NOT EXISTS page_iterations_by_page ON page_iterations(page_id, created_at)",
    )

    /** Everything needed on an empty database, in order. */
    val createAll: List<String> =
        listOf(createPages, createBlocks, CREATE_PAGES_BY_PARENT, CREATE_BLOCKS_BY_PAGE) + createPropertyTables + savedViewsM7 + commentsM9 + liveTitlesR53 + canvasC1 +
            iterationsI1

    /** The tables holding replicated rows, in snapshot order. */
    val rowTables: List<String> =
        listOf(
            "pages", "blocks", "types", "type_properties", "type_memberships", "property_values", "page_previews", "saved_views", "comment_threads", "comments",
            "page_iterations",
        )
}
