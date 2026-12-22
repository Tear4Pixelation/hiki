package io.hiki.server.files

import io.hiki.core.files.FileId
import io.hiki.core.files.FileIds
import io.hiki.core.files.FileInfo
import io.hiki.core.files.FileReferences
import io.hiki.core.files.FileStates
import io.hiki.core.files.HikiFileUrl
import io.hiki.core.files.ImageFormat
import io.hiki.core.files.ImageInfo
import io.hiki.core.files.PendingFile
import io.hiki.core.files.Sha256
import io.hiki.core.model.PageId
import io.hiki.core.sql.SqlRow
import io.hiki.core.sql.SqlValue
import io.hiki.server.DriverSqlExecutor
import io.hiki.server.SyncService

/** One `files` row. [sha256] is null while [state] is pending. */
internal data class StoredFile(
    val id: FileId,
    val state: String,
    val sha256: String?,
    val nonce: String?,
    val mimeType: String,
    val width: Int,
    val height: Int,
    val animated: Boolean,
    val byteSize: Long,
    val createdBy: String?,
    val createdAt: Long,
    val everReferenced: Boolean,
    val unreferencedSince: Long?,
) {
    val isReady: Boolean get() = state == FileStates.READY

    val info: ImageInfo? get() = ImageFormat.ofMimeType(mimeType)?.let { ImageInfo(it, width, height, animated) }
}

/** A stored variant (thumbnail). */
internal class StoredVariant(val width: Int, val height: Int, val mimeType: String, val bytes: ByteArray)

/** What [FileStore.put] did. */
internal enum class PutOutcome { Created, Existed }

/**
 * The uploaded files of one workspace (docs/images.md §5), in its own SQLite file through its [service]: reads on a
 * reader, writes on the writer. Checks of the bytes (size, format, SVG safety, the id) and of access are the routes'
 * ([FileRoutes]); this class only stores and finds.
 */
internal class FileStore(private val service: SyncService, private val now: () -> Long) {
    suspend fun file(id: FileId): StoredFile? = service.runOnReader { executor -> read(executor, id) }

    /** The original bytes of a ready file, or null. */
    suspend fun bytes(file: StoredFile): ByteArray? {
        val sha = file.sha256 ?: return null
        return service.runOnReader { executor -> executor.queryBlocking(FileSchema.SELECT_BLOB, listOf(SqlValue.Text(sha))) { it.blob(0) }.firstOrNull() }
    }

    suspend fun variantWidths(id: FileId): List<Int> = service.runOnReader { executor ->
        executor.queryBlocking(FileSchema.SELECT_VARIANT_WIDTHS, listOf(SqlValue.Text(id.value))) { it.long(0).toInt() }
    }

    /** The narrowest stored variant at least [width] wide, or null (serve the original). */
    suspend fun variantFor(id: FileId, width: Int): StoredVariant? {
        val chosen = variantWidths(id).firstOrNull { it >= width } ?: return null
        return service.runOnReader { executor ->
            executor.queryBlocking(FileSchema.SELECT_VARIANT, listOf(SqlValue.Text(id.value), SqlValue.Integer(chosen.toLong())), ::readVariant).firstOrNull()
        }
    }

    /** True if a block of [pageId] (live or deleted, not purged) contains `hiki:file/<id>`. */
    suspend fun pageReferences(pageId: PageId, id: FileId): Boolean = service.runOnReader { executor ->
        executor.queryBlocking(FileSchema.PAGE_REFERENCES, listOf(SqlValue.Text(pageId.value), SqlValue.Text(HikiFileUrl.of(id)))) { it.long(0) == 1L }.single()
    }

    /** The principal that last wrote a block of [pageId] referencing [id], if the operation log still knows it. */
    suspend fun referenceAuthor(pageId: PageId, id: FileId): String? = service.runOnReader { executor ->
        executor.queryBlocking(FileSchema.REFERENCE_AUTHOR, listOf(SqlValue.Text(pageId.value), SqlValue.Text(HikiFileUrl.of(id)))) { it.textOrNull(0) }.firstOrNull()
    }

    /**
     * Stores [bytes] (already checked: [info] from the sniffer, the id from [nonce]) as file [id], uploaded by
     * [principalKey]. Idempotent: a ready file of that id is left as it is. The blob is shared with any other id of the
     * same bytes.
     */
    suspend fun put(id: FileId, nonce: ByteArray, bytes: ByteArray, info: ImageInfo, principalKey: String): PutOutcome {
        val sha = Sha256.hex(bytes)
        val createdAt = now()
        return service.runOnWriter { executor ->
            val existing = read(executor, id)
            if (existing != null && existing.isReady) return@runOnWriter PutOutcome.Existed
            executor.executeBlocking(FileSchema.INSERT_BLOB, listOf(SqlValue.Text(sha), SqlValue.Blob(bytes), SqlValue.Integer(bytes.size.toLong())))
            executor.executeBlocking(
                FileSchema.UPSERT_READY,
                listOf(
                    SqlValue.Text(id.value), SqlValue.Text(sha), SqlValue.Text(FileIds.nonceHex(nonce)), SqlValue.Text(info.format.mimeType),
                    SqlValue.Integer(info.width.toLong()), SqlValue.Integer(info.height.toLong()), SqlValue.boolean(info.animated),
                    SqlValue.Integer(bytes.size.toLong()), SqlValue.Text(principalKey), SqlValue.Integer(createdAt),
                ),
            )
            PutOutcome.Created
        }
    }

    /** The uploading device's declaration (first one wins; nothing once the file is ready). */
    suspend fun declarePending(id: FileId, pending: PendingFile, principalKey: String) {
        val createdAt = now()
        service.runOnWriter { executor ->
            executor.executeBlocking(
                FileSchema.INSERT_PENDING,
                listOf(
                    SqlValue.Text(id.value), SqlValue.Text(pending.mimeType.take(64)), SqlValue.Integer(pending.width.coerceIn(0, 100_000).toLong()),
                    SqlValue.Integer(pending.height.coerceIn(0, 100_000).toLong()), SqlValue.Integer(pending.byteSize.coerceAtLeast(0)),
                    SqlValue.Text(principalKey), SqlValue.Integer(createdAt),
                ),
            )
        }
    }

    /** Stores a variant; false if that width was stored before (first write wins). */
    suspend fun putVariant(id: FileId, width: Int, height: Int, mimeType: String, bytes: ByteArray): Boolean = service.runOnWriter { executor ->
        val before = executor.queryBlocking(FileSchema.SELECT_VARIANT_WIDTHS, listOf(SqlValue.Text(id.value))) { it.long(0).toInt() }
        if (width in before) return@runOnWriter false
        executor.executeBlocking(
            FileSchema.INSERT_VARIANT,
            listOf(SqlValue.Text(id.value), SqlValue.Integer(width.toLong()), SqlValue.Integer(height.toLong()), SqlValue.Text(mimeType), SqlValue.Blob(bytes)),
        )
        true
    }

    /** The wire description of [file] ([FileInfo]); a pending one older than a day is `stalled`. */
    suspend fun describe(file: StoredFile, uploaderUserId: String?): FileInfo {
        val state = when {
            file.isReady -> FileStates.READY
            now() - file.createdAt > FileStates.STALLED_AFTER_MILLIS -> FileStates.STALLED
            else -> FileStates.PENDING
        }
        return FileInfo(
            id = file.id.value,
            state = state,
            mimeType = file.mimeType,
            width = file.width,
            height = file.height,
            byteSize = file.byteSize,
            nonce = if (file.isReady) file.nonce.orEmpty() else "",
            variants = if (file.isReady) variantWidths(file.id) else emptyList(),
            uploaderUserId = uploaderUserId,
            since = if (file.isReady) null else file.createdAt,
        )
    }

    // ---- Moves across workspaces ----

    /** Everything needed to recreate [ids] elsewhere (ready files only): rows, blobs and variants. */
    suspend fun export(ids: Collection<FileId>): List<FileExport> = service.runOnReader { executor ->
        ids.mapNotNull { id ->
            val file = read(executor, id)?.takeIf { it.isReady } ?: return@mapNotNull null
            val bytes = executor.queryBlocking(FileSchema.SELECT_BLOB, listOf(SqlValue.Text(file.sha256!!))) { it.blob(0) }.firstOrNull() ?: return@mapNotNull null
            val variants = executor.queryBlocking(FileSchema.SELECT_VARIANTS, listOf(SqlValue.Text(id.value)), ::readVariant)
            FileExport(file, bytes, variants)
        }
    }

    /**
     * Copies [exports] in (same ids, nonces and variants) for [principalKey]; files already here are skipped. Each blob
     * is re-hashed and its id re-derived on arrival, so a damaged export can't store other bytes under an id.
     */
    suspend fun import(exports: List<FileExport>, principalKey: String): Int {
        var imported = 0
        for (export in exports) {
            val nonce = export.file.nonce?.let(FileIds::nonceOf) ?: continue
            val info = export.file.info ?: continue
            if (!FileIds.matches(export.file.id, nonce, export.bytes)) continue
            if (put(export.file.id, nonce, export.bytes, info, principalKey) == PutOutcome.Created) imported++
            for (variant in export.variants) putVariant(export.file.id, variant.width, variant.height, variant.mimeType, variant.bytes)
        }
        return imported
    }

    // ---- Garbage collection (docs/images.md §7) ----

    /**
     * One sweep: files referenced by any block (live or deleted) are marked referenced; unreferenced ones get
     * `unreferenced_since`; those unreferenced for longer than their grace ([referencedGraceMillis] once a page named
     * them, [neverReferencedGraceMillis] otherwise) are deleted with their variants and, when no other id shares it,
     * their blob. Returns how many files were deleted.
     */
    suspend fun collect(referencedGraceMillis: Long, neverReferencedGraceMillis: Long): Int {
        val referenced = service.runOnReader { executor ->
            val ids = HashSet<String>()
            executor.queryBlocking(FileSchema.REFERENCING_TEXTS) { row -> FileReferences.idsIn(row.text(0)).forEach { ids += it.value } }
            // docs/iterations.md §14: files a live iteration names stay until that iteration goes.
            executor.queryBlocking(io.hiki.server.iterations.IterationSchema.SELECT_REFERENCED_FILES) { row -> ids += row.text(0) }
            ids
        }
        val sweepAt = now()
        var deleted = 0
        val rows = service.runOnReader { executor ->
            executor.queryBlocking(FileSchema.SELECT_ALL_FILES) { row ->
                CollectRow(row.text(0), row.boolean(2), if (row.isNull(3)) null else row.long(3), row.long(4))
            }
        }
        for (chunk in rows.chunked(COLLECT_CHUNK)) {
            deleted += service.runOnWriter { executor ->
                var deletedHere = 0
                for (row in chunk) {
                    if (row.id in referenced) {
                        if (!row.everReferenced || row.unreferencedSince != null) executor.executeBlocking(FileSchema.MARK_REFERENCED, listOf(SqlValue.Text(row.id)))
                        continue
                    }
                    val since = row.unreferencedSince ?: if (row.everReferenced) sweepAt else row.createdAt
                    if (row.unreferencedSince == null) executor.executeBlocking(FileSchema.MARK_UNREFERENCED, listOf(SqlValue.Integer(since), SqlValue.Text(row.id)))
                    val grace = if (row.everReferenced) referencedGraceMillis else neverReferencedGraceMillis
                    if (sweepAt - since >= grace) {
                        // A push may have named it since the read above: check again inside this transaction.
                        val namedNow = executor.queryBlocking(FileSchema.ANY_REFERENCE, listOf(SqlValue.Text(HikiFileUrl.PREFIX + row.id))) { it.long(0) == 1L }.single()
                        if (namedNow) continue
                        val sha = executor.queryBlocking(FileSchema.SELECT_FILE, listOf(SqlValue.Text(row.id))) { it.textOrNull(2) }.firstOrNull()
                        executor.executeBlocking(FileSchema.DELETE_VARIANTS, listOf(SqlValue.Text(row.id)))
                        executor.executeBlocking(FileSchema.DELETE_FILE, listOf(SqlValue.Text(row.id)))
                        if (sha != null) executor.executeBlocking(FileSchema.DELETE_ORPHAN_BLOB, listOf(SqlValue.Text(sha), SqlValue.Text(sha)))
                        deletedHere++
                    }
                }
                deletedHere
            }
        }
        return deleted
    }

    private class CollectRow(val id: String, val everReferenced: Boolean, val unreferencedSince: Long?, val createdAt: Long)

    companion object {
        const val COLLECT_CHUNK = 100

        /** 30 days after the last reference went away (text edits and the apps' own undo). */
        const val REFERENCED_GRACE_MILLIS: Long = 30L * 24 * 60 * 60 * 1000

        /** 7 days for an upload no page ever named. */
        const val NEVER_REFERENCED_GRACE_MILLIS: Long = 7L * 24 * 60 * 60 * 1000

        private fun read(executor: DriverSqlExecutor, id: FileId): StoredFile? =
            executor.queryBlocking(FileSchema.SELECT_FILE, listOf(SqlValue.Text(id.value)), ::readFile).firstOrNull()

        private fun readFile(row: SqlRow) = StoredFile(
            id = FileId(row.text(0)),
            state = row.text(1),
            sha256 = row.textOrNull(2),
            nonce = row.textOrNull(3),
            mimeType = row.text(4),
            width = row.long(5).toInt(),
            height = row.long(6).toInt(),
            animated = row.boolean(7),
            byteSize = row.long(8),
            createdBy = row.textOrNull(9),
            createdAt = row.long(10),
            everReferenced = row.boolean(11),
            unreferencedSince = if (row.isNull(12)) null else row.long(12),
        )

        private fun readVariant(row: SqlRow) = StoredVariant(row.long(0).toInt(), row.long(1).toInt(), row.text(2), row.blob(3))
    }
}

/** A file on its way to another workspace (moves and copies). */
internal class FileExport(val file: StoredFile, val bytes: ByteArray, val variants: List<StoredVariant>)
