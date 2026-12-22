package io.hiki.server.iterations

import io.hiki.core.files.FileReferences
import io.hiki.core.iterations.IterationDiff
import io.hiki.core.iterations.IterationId
import io.hiki.core.iterations.Snapshot
import io.hiki.core.iterations.SnapshotCapture
import io.hiki.core.iterations.SnapshotObjects
import io.hiki.core.model.PageIterationRow
import io.hiki.core.sql.SqlExecutor
import io.hiki.core.sql.SqlStateView
import io.hiki.core.sql.SqlValue

/**
 * The server's iteration object store and capture (docs/iterations.md §7.2, §14), over the workspace database. Every
 * call runs inside the caller's transaction (the writer's commit for capture and release, a read for snapshots).
 */
internal class IterationStore(private val executor: SqlExecutor) {
    /** What storing one snapshot cost: every object it names ([byteSize]) and the ones that were new ([uniqueBytes]). */
    class Stored(val manifestHash: String, val byteSize: Long, val uniqueBytes: Long)

    /** Stores [snapshot]'s objects (new ones inserted, known ones referenced once more) and its file references. */
    suspend fun put(iterationId: IterationId, snapshot: Snapshot): Stored {
        val split = SnapshotObjects.split(snapshot)
        var unique = 0L
        // Every reference counts (a hash named twice is referenced twice), so release drops exactly as many.
        val references = SnapshotObjects.referencedHashes(split.manifest) + split.manifestHash
        val known = HashSet<String>()
        for (hash in references) {
            val bytes = if (hash == split.manifestHash) split.manifest else split.objects.getValue(hash)
            if (hash in known || exists(hash)) {
                executor.execute(IterationSchema.ADD_REF, listOf(SqlValue.Text(hash)))
            } else {
                val stored = SnapshotObjects.pack(bytes)
                executor.execute(IterationSchema.INSERT_OBJECT, listOf(SqlValue.Text(hash), SqlValue.Blob(stored), SqlValue.Integer(stored.size.toLong())))
                unique += stored.size
            }
            known += hash
        }
        val files = snapshot.blocks.flatMapTo(LinkedHashSet()) { FileReferences.idsIn(it.text) } +
            snapshot.databases.flatMap { table -> table.rows.flatMap { row -> row.cells.values.flatMap { cell -> FileReferences.idsIn(cell.raw.orEmpty()) } } }
        for (file in files) executor.execute(IterationSchema.INSERT_FILE, listOf(SqlValue.Text(iterationId.value), SqlValue.Text(file.value)))
        return Stored(split.manifestHash, split.byteSize, unique)
    }

    private suspend fun exists(hash: String): Boolean =
        executor.query(IterationSchema.SELECT_OBJECT_EXISTS, listOf(SqlValue.Text(hash))) { it.long(0) }.isNotEmpty()

    /** Drops the references of a deleted (or purged) iteration; objects no other iteration names are deleted. */
    suspend fun release(iteration: PageIterationRow) {
        val manifestHash = iteration.manifestHash ?: return
        val manifest = objectBytes(manifestHash)
        val references = (manifest?.let { SnapshotObjects.referencedHashes(it) } ?: emptyList()) + manifestHash
        for (hash in references) executor.execute(IterationSchema.DROP_REF, listOf(SqlValue.Text(hash)))
        executor.execute(IterationSchema.DELETE_UNREFERENCED)
        executor.execute(IterationSchema.DELETE_FILES_OF, listOf(SqlValue.Text(iteration.id.value)))
    }

    private suspend fun objectBytes(hash: String): ByteArray? =
        executor.query(IterationSchema.SELECT_OBJECT, listOf(SqlValue.Text(hash))) { it.blob(0) }.firstOrNull()?.let(SnapshotObjects::unpack)

    /** The stored snapshot of [iteration] (not redacted), or null if it isn't captured or an object is missing. */
    suspend fun snapshot(iteration: PageIterationRow): Snapshot? {
        val manifestHash = iteration.manifestHash ?: return null
        val manifest = objectBytes(manifestHash) ?: return null
        val decoded = SnapshotObjects.decodeManifest(manifest) ?: return null
        val objects = HashMap<String, ByteArray>()
        for (hash in decoded.blocks + decoded.databases.flatMap { it.chunks }) {
            if (hash in objects) continue
            objects[hash] = objectBytes(hash) ?: return null
        }
        return SnapshotObjects.join(manifest) { objects[it] }
    }

    /** Every byte iterations of this workspace hold (objects counted once): what the quota counts (§14). */
    suspend fun totalBytes(): Long = executor.query(IterationSchema.SUM_UNIQUE_BYTES) { it.long(0) }.single()

    /** File ids any iteration names (the file collector keeps them, images.md §7). */
    suspend fun referencedFiles(): Set<String> = executor.query(IterationSchema.SELECT_REFERENCED_FILES) { it.text(0) }.toSet()

    /**
     * Completes a pending row written by `page.saveIteration` (§7.2): captures the page from [view] (the confirmed state
     * in the commit, which holds every operation ordered before this one), stores the objects, and counts the changes
     * against the page's previous captured iteration. [rows] gives the frozen row tables (as the author).
     */
    suspend fun capture(
        view: SqlStateView,
        pending: PageIterationRow,
        atSequence: Long,
        capturedAt: Long,
        rows: SnapshotCapture.FrozenRowSource?,
        /** A moved iteration's snapshot (already in the target's ids): stored as it is instead of capturing. */
        imported: Snapshot? = null,
    ): PageIterationRow {
        val snapshot = imported?.copy(atSequence = atSequence)
            ?: SnapshotCapture.capture(view, pending.pageId, atSequence, capturedAt, rows)
            ?: Snapshot(pageId = pending.pageId, title = "", atSequence = atSequence, capturedAt = capturedAt)
        val previous = view.pageIterationsOfPage(pending.pageId)
            .filter { it.id != pending.id && !it.deleted && it.captured }
            .maxWithOrNull(compareBy<PageIterationRow> { it.atSequence }.thenBy { it.createdAt })
        val counts = previous?.let { snapshot(it) }?.let { IterationDiff.diff(it, snapshot).summary.counts }
            ?: io.hiki.core.iterations.ChangeCounts(added = snapshot.blocks.size)
        val stored = put(pending.id, snapshot)
        return pending.copy(
            atSequence = atSequence,
            capturedAt = imported?.capturedAt?.takeIf { it > 0 } ?: capturedAt,
            manifestHash = stored.manifestHash,
            byteSize = stored.byteSize,
            uniqueBytes = stored.uniqueBytes,
            changed = counts.changed,
            added = counts.added,
            removed = counts.removed,
        )
    }
}
