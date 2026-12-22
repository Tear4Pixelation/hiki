package io.hiki.server.iterations

import io.hiki.core.sql.SharedSchema

/**
 * The workspace database's iteration storage (docs/iterations.md §14, §15; workspace schema 27): the rows themselves are
 * `page_iterations` ([SharedSchema.iterationsI1], replicated through the feed); the snapshots are content-addressed
 * objects, server-only:
 *
 * - `iteration_objects`: one row per object (a manifest, a block, a row-table chunk), keyed by SHA-256, with the number
 *   of live iterations naming it ([ref_count]; a manifest counts its own iteration). An object at 0 is deleted.
 * - `iteration_files`: the file ids an iteration names, so the file collector (images.md §7) keeps them.
 */
internal object IterationSchema {
    val tables: List<String> = listOf(
        """CREATE TABLE IF NOT EXISTS iteration_objects(
            hash TEXT PRIMARY KEY NOT NULL,
            bytes BLOB NOT NULL,
            size INTEGER NOT NULL,
            ref_count INTEGER NOT NULL)""",
        """CREATE TABLE IF NOT EXISTS iteration_files(
            iteration_id TEXT NOT NULL,
            file_id TEXT NOT NULL,
            PRIMARY KEY(iteration_id, file_id))""",
        "CREATE INDEX IF NOT EXISTS iteration_files_by_file ON iteration_files(file_id)",
    )

    /** Schema 26 → 27: the replicated rows and the object store. Only adds tables. */
    val migration: List<String> = SharedSchema.iterationsI1 + tables

    const val SELECT_OBJECT = "SELECT bytes FROM iteration_objects WHERE hash = ?"
    const val SELECT_OBJECT_EXISTS = "SELECT size FROM iteration_objects WHERE hash = ?"
    const val INSERT_OBJECT = "INSERT INTO iteration_objects(hash, bytes, size, ref_count) VALUES (?, ?, ?, 1)"
    const val ADD_REF = "UPDATE iteration_objects SET ref_count = ref_count + 1 WHERE hash = ?"
    const val DROP_REF = "UPDATE iteration_objects SET ref_count = ref_count - 1 WHERE hash = ?"
    const val DELETE_UNREFERENCED = "DELETE FROM iteration_objects WHERE ref_count <= 0"
    const val INSERT_FILE = "INSERT OR IGNORE INTO iteration_files(iteration_id, file_id) VALUES (?, ?)"
    const val DELETE_FILES_OF = "DELETE FROM iteration_files WHERE iteration_id = ?"
    const val SELECT_REFERENCED_FILES = "SELECT DISTINCT file_id FROM iteration_files"
    const val SUM_UNIQUE_BYTES = "SELECT COALESCE(SUM(size), 0) FROM iteration_objects"
}
