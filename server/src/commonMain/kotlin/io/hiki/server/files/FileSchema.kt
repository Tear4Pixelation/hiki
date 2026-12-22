package io.hiki.server.files

/**
 * A workspace file's uploaded files (docs/images.md §5, workspace schema 17): content-addressed blobs, one row per file
 * id, and the variants (thumbnails) the uploader sent. Inside the workspace's own SQLite file, so the storage quota
 * (`SyncService.storedBytes`), backups, restores and moves see them like any other row. Never in the feed.
 */
internal object FileSchema {
    val migration: List<String> = listOf(
        """CREATE TABLE IF NOT EXISTS file_blobs(
            sha256 TEXT PRIMARY KEY NOT NULL,
            bytes BLOB NOT NULL,
            byte_size INTEGER NOT NULL)""",
        // state: 'ready' (sha256 set, its blob present) or 'pending' (declared by the uploading device, no bytes yet).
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

    const val COLUMNS = "id, state, sha256, nonce, mime, width, height, animated, byte_size, created_by, created_at, ever_referenced, unreferenced_since"
    const val SELECT_FILE = "SELECT $COLUMNS FROM files WHERE id = ?"
    const val SELECT_FILES_OF = "SELECT $COLUMNS FROM files WHERE id IN (SELECT value FROM json_each(?))"
    const val SELECT_ALL_FILES = "SELECT id, state, ever_referenced, unreferenced_since, created_at FROM files"
    const val SELECT_BLOB = "SELECT bytes FROM file_blobs WHERE sha256 = ?"
    const val BLOB_EXISTS = "SELECT EXISTS(SELECT 1 FROM file_blobs WHERE sha256 = ?)"
    const val INSERT_BLOB = "INSERT OR IGNORE INTO file_blobs(sha256, bytes, byte_size) VALUES (?, ?, ?)"
    const val UPSERT_READY = """INSERT INTO files(id, state, sha256, nonce, mime, width, height, animated, byte_size, created_by, created_at)
        VALUES (?, 'ready', ?, ?, ?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT(id) DO UPDATE SET state = 'ready', sha256 = excluded.sha256, nonce = excluded.nonce, mime = excluded.mime,
            width = excluded.width, height = excluded.height, animated = excluded.animated, byte_size = excluded.byte_size,
            created_by = excluded.created_by, created_at = excluded.created_at"""
    const val INSERT_PENDING = """INSERT INTO files(id, state, mime, width, height, byte_size, created_by, created_at)
        VALUES (?, 'pending', ?, ?, ?, ?, ?, ?)
        ON CONFLICT(id) DO NOTHING"""
    const val SELECT_VARIANT_WIDTHS = "SELECT width FROM file_variants WHERE file_id = ? ORDER BY width"
    const val SELECT_VARIANT = "SELECT width, height, mime, bytes FROM file_variants WHERE file_id = ? AND width = ?"
    const val SELECT_VARIANTS = "SELECT width, height, mime, bytes FROM file_variants WHERE file_id = ? ORDER BY width"
    const val INSERT_VARIANT = "INSERT OR IGNORE INTO file_variants(file_id, width, height, mime, bytes) VALUES (?, ?, ?, ?, ?)"
    const val DELETE_FILE = "DELETE FROM files WHERE id = ?"
    const val DELETE_VARIANTS = "DELETE FROM file_variants WHERE file_id = ?"
    const val DELETE_ORPHAN_BLOB = "DELETE FROM file_blobs WHERE sha256 = ? AND NOT EXISTS(SELECT 1 FROM files WHERE sha256 = ?)"
    const val MARK_REFERENCED = "UPDATE files SET ever_referenced = 1, unreferenced_since = NULL WHERE id = ?"
    const val MARK_UNREFERENCED = "UPDATE files SET unreferenced_since = ? WHERE id = ? AND unreferenced_since IS NULL"

    /** Does a block of page ?1 (live or deleted, not purged) contain the text ?2 (`hiki:file/<id>`)? */
    const val PAGE_REFERENCES = "SELECT EXISTS(SELECT 1 FROM blocks WHERE page_id = ? AND instr(text, ?) > 0)"

    /** Does any block (live or deleted) contain ?1? The collector's last check before it deletes. */
    const val ANY_REFERENCE = "SELECT EXISTS(SELECT 1 FROM blocks WHERE instr(text, ?) > 0)"

    /** Every block text that references any file (the collector extracts the ids). */
    const val REFERENCING_TEXTS = "SELECT text FROM blocks WHERE instr(text, 'hiki:file/') > 0"

    /**
     * The principal of the device that last wrote the text of a block of page ?1 referencing ?2 (a pending upload's
     * likely uploader), the most recently written block first. R5.1: through `devices.author_id`, not the log, which
     * loses typing after 7 days.
     */
    const val REFERENCE_AUTHOR = """SELECT d.author_id FROM blocks b JOIN devices d ON d.device_id = b.text_device_id
        LEFT JOIN row_versions rv ON rv.entity_kind = 'block' AND rv.entity_id = b.id
        WHERE b.page_id = ? AND instr(b.text, ?) > 0 AND d.author_id IS NOT NULL ORDER BY rv.changed_at DESC LIMIT 1"""
}
