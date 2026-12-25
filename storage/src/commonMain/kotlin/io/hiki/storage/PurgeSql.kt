package io.hiki.storage

import io.hiki.core.sql.SqlExecutor
import io.hiki.core.sql.SqlValue
import io.hiki.core.sync.FeedScope
import io.hiki.core.sync.FeedScopeKind

/**
 * Every client table with the rule that keeps a removed scope's bytes out of it (A21, G29): what the purge completeness
 * test checks the database's tables against.
 */
val CLIENT_TABLE_PURGE_RULES: Map<String, String> get() = PurgeSql.TABLE_RULES

/**
 * What leaves a device with a removed scope (docs/accounts.md A21 "Purge", G29, M8.3), beyond the rows themselves.
 *
 * [TABLE_RULES] lists **every** client table with the rule that keeps a removed scope's bytes out of it; the purge
 * completeness test fails when a table appears without one, so a new table can't silently keep data the principal may
 * no longer view.
 */
internal object PurgeSql {
    /**
     * Every client table and how a removed scope leaves it. Kinds: `content` (deleted by scope: [ClientSql.DELETE_PAGE_CONTENT]
     * and the type and saved-view statements), `derived` (deleted with its row, or swept by [purgeDerived]), `own work`
     * (the user's own pending or refused operations: kept, A21), `bookkeeping` (holds no content of any scope).
     */
    val TABLE_RULES: Map<String, String> = mapOf(
        "pages" to "content: the page row (and description pages with their type)",
        "blocks" to "content: by page",
        "types" to "content: by type",
        "type_properties" to "content: by type",
        "type_memberships" to "content: by page",
        "property_values" to "content: by page",
        "page_previews" to "content: by page",
        "saved_views" to "content: by saved view",
        "comment_threads" to "content: by page",
        "comments" to "content: by page",
        "page_iterations" to "content: by page",
        "iteration_cache" to "content: by page (cached snapshots of the page's iterations)",
        "local_page_state" to "derived: by page, and for every removed page id",
        "local_block_state" to "derived: by block, and for every removed block id",
        "access_levels" to "derived: the scope's level is deleted with it",
        "operation_log" to "derived: this device's confirmed operations naming a removed row are deleted",
        "pending_before_images" to "derived: empty during a rebase's purge (unwound first); re-applied operations can't touch a removed scope",
        "rejected_operations" to "own work: kept (the user's text, Export my changes); details naming a removed row are cleared",
        "outbox" to "own work: kept until the server judges it (A21)",
        "snapshot_pages" to "staging: cleared after every staged feed",
        "snapshot_blocks" to "staging: cleared after every staged feed",
        "snapshot_types" to "staging: cleared after every staged feed",
        "snapshot_type_properties" to "staging: cleared after every staged feed",
        "snapshot_type_memberships" to "staging: cleared after every staged feed",
        "snapshot_property_values" to "staging: cleared after every staged feed",
        "snapshot_page_previews" to "staging: cleared after every staged feed",
        "snapshot_saved_views" to "staging: cleared after every staged feed",
        "snapshot_comment_threads" to "staging: cleared after every staged feed",
        "snapshot_comments" to "staging: cleared after every staged feed",
        "snapshot_page_iterations" to "staging: cleared after every staged feed",
        "local_files" to "derived: a downloaded or uploaded file no remaining block references is deleted with the removal " +
            "(purgeUnreferencedFiles); own uploads not yet confirmed (pending, failed) are own work: kept",
        "known_files" to "derived: a file's name and size, deleted with the removal once no remaining block references the file " +
            "(purgeUnreferencedFiles); kept for own uploads not yet confirmed",
        "local_file_variants" to "derived: deleted with their file, and any whose file no remaining block references",
        "sync_state" to "bookkeeping: cursor, workspace id, own role and rights",
        "device" to "bookkeeping: this device's id and sequence",
    )

    const val DELETE_LEVEL = "DELETE FROM access_levels WHERE scope_kind = ? AND scope_id = ?"
    const val DELETE_ALL_LEVELS = "DELETE FROM access_levels"
    const val UPSERT_LEVEL = "INSERT OR REPLACE INTO access_levels(scope_kind, scope_id, level, changed_at) VALUES (?, ?, ?, ?)"
    const val SELECT_LEVELS = "SELECT scope_kind, scope_id, level, changed_at FROM access_levels"

    /** A UUID as ids are written (pages, blocks, types, properties, saved views); value and membership keys start with one. */
    private val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

    /** The ids of every row in [scope] on this device (before it is deleted). */
    suspend fun rowIdsOf(executor: SqlExecutor, scope: FeedScope): Set<String> {
        val id = listOf(SqlValue.Text(scope.id))
        // A page's values scope leaves the page itself on the device: nothing derived from the page id may go.
        if (scope.kind == FeedScopeKind.PageValues) return emptySet()
        val ids = LinkedHashSet<String>()
        ids += scope.id
        when (scope.kind) {
            FeedScopeKind.Page -> ids += executor.query("SELECT id FROM blocks WHERE page_id = ?", id) { it.text(0) }
            FeedScopeKind.Type -> {
                ids += executor.query("SELECT id FROM type_properties WHERE type_id = ?", id) { it.text(0) }
                for (pageId in executor.query(ClientSql.SELECT_DESCRIPTION_PAGES, id) { it.text(0) }) {
                    ids += pageId
                    ids += executor.query("SELECT id FROM blocks WHERE page_id = ?", listOf(SqlValue.Text(pageId))) { it.text(0) }
                }
            }
            FeedScopeKind.SavedView, FeedScopeKind.PageValues -> Unit
        }
        return ids
    }

    /** The ids of every confirmed row with an id of its own (pages, blocks, types, properties, saved views). */
    suspend fun allRowIds(executor: SqlExecutor): Set<String> {
        val ids = HashSet<String>()
        for (table in listOf("pages", "blocks", "types", "type_properties", "saved_views")) {
            ids += executor.query("SELECT id FROM $table") { it.text(0) }
        }
        return ids
    }

    /**
     * Removes what is derived from the rows [ids] (G29): this device's confirmed operations that name any of them, the
     * details of refused operations that name any of them (the operations themselves stay: the user's own work), and
     * page and block state left without its row.
     */
    suspend fun purgeDerived(executor: SqlExecutor, ids: Set<String>) {
        if (ids.isEmpty()) return
        val ownOperations = executor.query("SELECT device_sequence, operation_json FROM operation_log") { it.long(0) to it.text(1) }
        for ((deviceSequence, json) in ownOperations) {
            if (uuid.findAll(json).any { it.value in ids }) {
                executor.execute("DELETE FROM operation_log WHERE device_sequence = ?", listOf(SqlValue.Integer(deviceSequence)))
            }
        }
        val details = executor.query("SELECT operation_id, detail FROM rejected_operations WHERE detail <> ''") { it.text(0) to it.text(1) }
        for ((operationId, detail) in details) {
            if (uuid.findAll(detail).any { it.value in ids }) {
                executor.execute("UPDATE rejected_operations SET detail = '' WHERE operation_id = ?", listOf(SqlValue.Text(operationId)))
            }
        }
        // Only the removed ids: during a rebase the device's own unconfirmed pages are unwound, not gone.
        val idList = listOf(SqlValue.Text(ids.joinToString(",", "[", "]") { "\"$it\"" }))
        executor.execute("DELETE FROM local_page_state WHERE page_id IN (SELECT value FROM json_each(?))", idList)
        executor.execute("DELETE FROM local_block_state WHERE block_id IN (SELECT value FROM json_each(?))", idList)
        purgeUnreferencedFiles(executor)
    }

    /**
     * Files (docs/images.md §5, docs/files.md §8, A21): after rows left the device, every cached file (downloaded, or
     * this device's confirmed upload), variant and known name that no remaining block names (`hiki:file/<id>`) goes too,
     * so a revoked page's files don't stay. Own uploads the server hasn't confirmed (`pending`, `failed`), also those to
     * Files that no page names, are the user's own work and stay, like the outbox.
     */
    suspend fun purgeUnreferencedFiles(executor: SqlExecutor) {
        val referenced = HashSet<String>()
        executor.query("SELECT text FROM blocks WHERE instr(text, 'hiki:file/') > 0") { row ->
            io.hiki.core.files.FileReferences.idsIn(row.text(0)).forEach { referenced += it.value }
        }
        val kept = listOf(SqlValue.Text(io.hiki.storage.files.ClientFileCache.PENDING), SqlValue.Text(io.hiki.storage.files.ClientFileCache.FAILED))
        val files = executor.query("SELECT id FROM local_files WHERE state NOT IN (?, ?)", kept) { it.text(0) }
        val variantsOnly = executor.query("SELECT DISTINCT file_id FROM local_file_variants WHERE file_id NOT IN (SELECT id FROM local_files)") { it.text(0) }
        val namesOnly = executor.query("SELECT id FROM known_files WHERE id NOT IN (SELECT id FROM local_files)") { it.text(0) }
        val gone = (files + variantsOnly + namesOnly).filter { it !in referenced }
        if (gone.isEmpty()) return
        val goneList = listOf(SqlValue.Text(gone.joinToString(",", "[", "]") { "\"$it\"" }))
        executor.execute("DELETE FROM local_file_variants WHERE file_id IN (SELECT value FROM json_each(?))", goneList)
        executor.execute("DELETE FROM local_files WHERE id IN (SELECT value FROM json_each(?))", goneList)
        executor.execute("DELETE FROM known_files WHERE id IN (SELECT value FROM json_each(?))", goneList)
    }
}
