package io.hiki.server.files

/**
 * A workspace file's uploaded files (docs/images.md §5, docs/files.md, workspace schemas 17 and 28): content-addressed blobs, one row per file
 * id, and the variants (thumbnails) the uploader sent. Inside the workspace's own SQLite file, so the storage quota
 * (`SyncService.storedBytes`), backups, restores and moves see them like any other row. Never in the feed.
 */
internal object FileSchema {
    val migration: List<String> = listOf(
        """CREATE TABLE IF NOT EXISTS file_blobs(
            sha256 TEXT PRIMARY KEY NOT NULL,
            bytes BLOB NOT NULL,
            byte_size INTEGER NOT NULL)""",
        // state: 'ready' (sha256 set, its blob present), 'pending' (declared by the uploading device, no bytes yet) or, since
        // schema 28, 'deleted' (by someone: a tombstone without bytes).
        """CREATE TABLE IF NOT EXISTS files(
            id TEXT PRIMARY KEY NOT NULL,
            state TEXT NOT NULL,
            sha256 TEXT,
            nonce TEXT,
            mime TEXT NOT NULL DEFAULT '',
            width INTEGER NOT NULL DEFAULT 0,
            height INTEGER NOT NULL DEFAULT 0,
            animated INTEGER NOT NULL DEFAULT 0,
            byte_size INTEGER NOT NULL DEFAULT 0,
            created_by TEXT,
            created_at INTEGER NOT NULL,
            ever_referenced INTEGER NOT NULL DEFAULT 0,
            unreferenced_since INTEGER)""",
        "CREATE INDEX IF NOT EXISTS files_by_sha256 ON files(sha256)",
        """CREATE TABLE IF NOT EXISTS file_variants(
            file_id TEXT NOT NULL,
            width INTEGER NOT NULL,
            height INTEGER NOT NULL,
            mime TEXT NOT NULL,
            bytes BLOB NOT NULL,
            PRIMARY KEY(file_id, width))""",
    )

    /**
     * Schema 28 (docs/files.md §4, §5). `name`: '' while unknown (pictures from before names, or pasted). `home_page_id`:
     * the page it was uploaded on, also after that page was purged (then it gives nobody anything); `on_files` = 1:
     * uploaded on Files. `kept_until`: "Keep" silences the unused warning until then. A deleted file stays as a row with
     * state 'deleted', its name and `deleted_at`, without bytes.
     */
    private val anyFilesColumns: List<String> = listOf(
        "ALTER TABLE files ADD COLUMN name TEXT NOT NULL DEFAULT ''",
        "ALTER TABLE files ADD COLUMN home_page_id TEXT",
        "ALTER TABLE files ADD COLUMN on_files INTEGER NOT NULL DEFAULT 0",
        "ALTER TABLE files ADD COLUMN kept_until INTEGER",
        "ALTER TABLE files ADD COLUMN deleted_at INTEGER",
    )

    /** The file tables as a new database gets them. */
    val tables: List<String> = migration + anyFilesColumns

    /**
     * Schema 27 → 28. The ids in the block texts are cut out once, by a recursive query over the referencing texts only,
     * into a table with the file id as its key; the updates then look each file up in it. A file's home is the page of
     * the oldest live block showing it (ids are made in time order), else of a deleted one. Files on no live block start
     * their 7 days now, so nobody hears of old ones on the day of the upgrade.
     */
    val anyFilesMigration: List<String> = anyFilesColumns + listOf(
        "CREATE TABLE file_home_backfill(file_id TEXT PRIMARY KEY NOT NULL, page_id TEXT NOT NULL, live INTEGER NOT NULL) WITHOUT ROWID",
        """INSERT OR IGNORE INTO file_home_backfill(file_id, page_id, live)
            WITH RECURSIVE found(block_id, page_id, live, rest) AS (
                SELECT id, page_id, deleted = 0, substr(text, instr(text, 'hiki:file/') + 10) FROM blocks WHERE instr(text, 'hiki:file/') > 0
                UNION ALL
                SELECT block_id, page_id, live, substr(rest, instr(rest, 'hiki:file/') + 10) FROM found WHERE instr(rest, 'hiki:file/') > 0)
            SELECT substr(rest, 1, 32), page_id, live FROM found ORDER BY live DESC, block_id""",
        "UPDATE files SET home_page_id = (SELECT page_id FROM file_home_backfill WHERE file_id = files.id)",
        """UPDATE files SET ever_referenced = MAX(ever_referenced, EXISTS(SELECT 1 FROM file_home_backfill WHERE file_id = files.id)),
            unreferenced_since = CASE WHEN EXISTS(SELECT 1 FROM file_home_backfill WHERE file_id = files.id AND live = 1) THEN NULL
                ELSE CAST(strftime('%s', 'now') AS INTEGER) * 1000 END""",
        "DROP TABLE file_home_backfill",
    )

    const val COLUMNS = "id, state, sha256, nonce, mime, width, height, animated, byte_size, created_by, created_at, ever_referenced, unreferenced_since, " +
        "name, home_page_id, on_files, kept_until"
    const val SELECT_FILE = "SELECT $COLUMNS FROM files WHERE id = ?"
    const val SELECT_FILES_HOMED_ON = "SELECT id FROM files WHERE home_page_id IN (SELECT value FROM json_each(?))"
    const val SELECT_FILES_OF = "SELECT $COLUMNS FROM files WHERE id IN (SELECT value FROM json_each(?))"
    const val SELECT_READY_FILES = "SELECT $COLUMNS FROM files WHERE state = 'ready' ORDER BY created_at DESC, id"
    const val SELECT_TRACKED_FILES = "SELECT id, state, ever_referenced, unreferenced_since, created_at FROM files WHERE state <> 'deleted'"
    const val SELECT_BLOB = "SELECT bytes FROM file_blobs WHERE sha256 = ?"
    const val BLOB_EXISTS = "SELECT EXISTS(SELECT 1 FROM file_blobs WHERE sha256 = ?)"
    const val INSERT_BLOB = "INSERT OR IGNORE INTO file_blobs(sha256, bytes, byte_size) VALUES (?, ?, ?)"
    const val UPSERT_READY = """INSERT INTO files(id, state, sha256, nonce, mime, width, height, animated, byte_size, created_by, created_at, name, home_page_id, on_files)
        VALUES (?, 'ready', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT(id) DO UPDATE SET state = 'ready', sha256 = excluded.sha256, nonce = excluded.nonce, mime = excluded.mime,
            width = excluded.width, height = excluded.height, animated = excluded.animated, byte_size = excluded.byte_size,
            created_by = excluded.created_by, created_at = excluded.created_at, name = excluded.name,
            home_page_id = excluded.home_page_id, on_files = excluded.on_files"""
    const val INSERT_PENDING = """INSERT INTO files(id, state, mime, width, height, byte_size, created_by, created_at)
        VALUES (?, 'pending', ?, ?, ?, ?, ?, ?)
        ON CONFLICT(id) DO NOTHING"""

    /** A tombstone brought along by a move: never over a file that is here. */
    const val INSERT_DELETED = """INSERT INTO files(id, state, created_by, created_at, ever_referenced, name, deleted_at)
        VALUES (?, 'deleted', ?, ?, 1, ?, ?)
        ON CONFLICT(id) DO NOTHING"""
    const val RENAME = "UPDATE files SET name = ? WHERE id = ?"
    const val KEEP = "UPDATE files SET kept_until = ? WHERE id = ?"

    /** Deleted by someone: the bytes go, the row stays with its name. */
    const val MARK_DELETED = """UPDATE files SET state = 'deleted', sha256 = NULL, nonce = NULL, byte_size = 0, width = 0, height = 0,
        kept_until = NULL, unreferenced_since = NULL, deleted_at = ? WHERE id = ?"""
    const val SELECT_VARIANT_WIDTHS = "SELECT width FROM file_variants WHERE file_id = ? ORDER BY width"
    const val SELECT_VARIANT = "SELECT width, height, mime, bytes FROM file_variants WHERE file_id = ? AND width = ?"
    const val SELECT_VARIANTS = "SELECT width, height, mime, bytes FROM file_variants WHERE file_id = ? ORDER BY width"
    const val INSERT_VARIANT = "INSERT OR IGNORE INTO file_variants(file_id, width, height, mime, bytes) VALUES (?, ?, ?, ?, ?)"
    const val SELECT_VARIANT_WIDTHS_OF = "SELECT file_id, width FROM file_variants WHERE file_id IN (SELECT value FROM json_each(?)) ORDER BY file_id, width"
    const val DELETE_FILE = "DELETE FROM files WHERE id = ?"
    const val DELETE_VARIANTS = "DELETE FROM file_variants WHERE file_id = ?"
    const val DELETE_ORPHAN_BLOB = "DELETE FROM file_blobs WHERE sha256 = ? AND NOT EXISTS(SELECT 1 FROM files WHERE sha256 = ?)"
    const val MARK_REFERENCED = "UPDATE files SET ever_referenced = 1, unreferenced_since = NULL WHERE id = ? AND (ever_referenced = 0 OR unreferenced_since IS NOT NULL)"
    const val MARK_UNREFERENCED = "UPDATE files SET unreferenced_since = ? WHERE id = ? AND unreferenced_since IS NULL"

    /** Does a block of page ?1 (live or deleted, not purged) contain the text ?2 (`hiki:file/<id>`)? */
    const val PAGE_REFERENCES = "SELECT EXISTS(SELECT 1 FROM blocks WHERE page_id = ? AND instr(text, ?) > 0)"

    /** Does any block (live or deleted) contain ?1? The collector's last check before it removes a pending row. */
    const val ANY_REFERENCE = "SELECT EXISTS(SELECT 1 FROM blocks WHERE instr(text, ?) > 0)"

    /** Does an iteration of any page name file ?1 (docs/iterations.md §14)? */
    const val IN_ITERATION = "SELECT EXISTS(SELECT 1 FROM iteration_files WHERE file_id = ?)"

    /** Every live block containing ?1, with its page (docs/files.md §4 "on a page"). */
    const val SHOWING_BLOCKS = "SELECT page_id, text FROM blocks WHERE deleted = 0 AND instr(text, ?) > 0"

    /** The texts of page ?1's blocks (live or deleted) that reference any file. */
    const val PAGE_REFERENCING_TEXTS = "SELECT text FROM blocks WHERE page_id = ? AND instr(text, 'hiki:file/') > 0"

    /** Every block text that references any file, with its page (the ids are extracted from it). */
    const val REFERENCING_BLOCKS = "SELECT page_id, deleted, text FROM blocks WHERE instr(text, 'hiki:file/') > 0"

    /** Every page as [FileReferenceIndex] needs it: no titles. */
    const val PAGE_NODES = "SELECT id, parent_id, position, deleted, description_of FROM pages"

    /** One page as [PAGE_NODES] reads it. */
    const val PAGE_NODE = "$PAGE_NODES WHERE id = ?"

    /**
     * The principal of the device that last wrote the text of a block of page ?1 referencing ?2 (a pending upload's
     * likely uploader), the most recently written block first. R5.1: through `devices.author_id`, not the log, which
     * loses typing after 7 days.
     */
    const val REFERENCE_AUTHOR = """SELECT d.author_id FROM blocks b JOIN devices d ON d.device_id = b.text_device_id
        LEFT JOIN row_versions rv ON rv.entity_kind = 'block' AND rv.entity_id = b.id
        WHERE b.page_id = ? AND instr(b.text, ?) > 0 AND d.author_id IS NOT NULL ORDER BY rv.changed_at DESC LIMIT 1"""
}
