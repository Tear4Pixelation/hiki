package io.hiki.server.files

import io.hiki.core.files.FileAccess
import io.hiki.core.files.FileId
import io.hiki.core.files.FileIds
import io.hiki.core.files.FileInfo
import io.hiki.core.files.FileNames
import io.hiki.core.files.FileReferences
import io.hiki.core.files.FileRules
import io.hiki.core.files.FileStates
import io.hiki.core.files.FileUse
import io.hiki.core.files.HikiFileUrl
import io.hiki.core.files.ImageFormat
import io.hiki.core.files.ImageInfo
import io.hiki.core.files.PendingFile
import io.hiki.core.files.Sha256
import io.hiki.core.model.PageId
import io.hiki.core.model.isValidUuid
import io.hiki.core.sql.SqlRow
import io.hiki.core.sql.SqlValue
import io.hiki.server.DriverSqlExecutor
import io.hiki.server.SyncService
import kotlin.time.Duration.Companion.days

/** What bytes of no image type are stored and served as. */
internal const val OCTET_STREAM: String = "application/octet-stream"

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
    /** The current name, cleaned; "" while unknown (docs/files.md §2). */
    val name: String = "",
    /** The page it was uploaded on (it may be gone since). */
    val homePageId: PageId? = null,
    /** Uploaded on Files. */
    val onFiles: Boolean = false,
    /** "Keep" silences the unused warning until then. */
    val keptUntil: Long? = null,
) {
    val isReady: Boolean get() = state == FileStates.READY

    /** Deleted by someone: a tombstone with its name. */
    val isDeleted: Boolean get() = state == FileStates.DELETED

    /** The uploader when it is a person's account; null for local mode's owner, link holders and agents. */
    val uploaderUserId: String?
        get() = createdBy?.takeIf { it.startsWith("u:") }?.removePrefix("u:")?.takeIf { isValidUuid(it) }

    /** The type it is served as: an image's, or bytes nobody interprets. */
    val servedType: String get() = ImageFormat.ofMimeType(mimeType)?.mimeType ?: OCTET_STREAM

    /** [name], or a stand-in for a picture that never had one, so every row of the list can be read and searched. */
    val listedName: String get() = name.ifEmpty { ImageFormat.ofMimeType(mimeType)?.let { "Image.${it.extension}" } ?: FileNames.FALLBACK }

    /** Since when it is on no page, for a file that is on none; the sweep hasn't seen it yet when nothing is stored. */
    fun unusedSince(now: Long): Long = unreferencedSince ?: if (everReferenced) now else createdAt

    val info: ImageInfo? get() = ImageFormat.ofMimeType(mimeType)?.let { ImageInfo(it, width, height, animated) }
}

/** A stored variant (thumbnail). */
internal class StoredVariant(val width: Int, val height: Int, val mimeType: String, val bytes: ByteArray)

/** What [FileStore.put] did. [Deleted]: the id was deleted here and stays so. */
internal enum class PutOutcome { Created, Existed, Deleted }

/** Where a file is uploaded (docs/files.md §4 "home"). */
internal sealed interface FileHome {
    data class Page(val pageId: PageId) : FileHome

    data object Files : FileHome
}

/** The answer to a change of one file by one principal; [Hidden] reads as a file that doesn't exist. */
internal sealed interface FileChange {
    /** Done; [facts] as they were in the same transaction, before the change. */
    class Done(val facts: FileFacts) : FileChange

    data object Hidden : FileChange

    data object Deleted : FileChange

    data object Forbidden : FileChange
}

/** docs/files.md §5: on no page for a week, in no saved version, and nobody kept it. */
internal fun FileFacts.isUnused(now: Long): Boolean =
    file.isReady && pages.isEmpty() && !inSavedVersion && (file.keptUntil ?: 0) <= now &&
        now - file.unusedSince(now) >= FileRules.UNUSED_AFTER_DAYS.days.inWholeMilliseconds

/**
 * The uploaded files of one workspace (docs/images.md §5, docs/files.md), in its own SQLite file through its [service]: reads on a
 * reader, writes on the writer. Checks of the bytes (size, format, SVG safety, the id) and of who may read and upload are the
 * routes' ([fileRoutes]); renaming, keeping and deleting check the rights here, in their own transaction ([change]).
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

    /** [file] with where it is (docs/files.md §4), from the workspace's latest references. */
    suspend fun facts(file: StoredFile): FileFacts = service.fileReferences().factsOf(file)

    /** Every stored file with where it is, newest first; reads no bytes, and the references once for all. */
    suspend fun listFacts(): List<FileFacts> {
        val files = service.runOnReader { executor -> executor.queryBlocking(FileSchema.SELECT_READY_FILES, readRow = ::readFile) }
        val references = service.fileReferences()
        return files.map(references::factsOf)
    }

    /** The files the blocks of [pageId] (live or deleted) reference. */
    suspend fun idsOnPage(pageId: PageId): Set<FileId> = service.runOnReader { executor ->
        val ids = LinkedHashSet<FileId>()
        executor.queryBlocking(FileSchema.PAGE_REFERENCING_TEXTS, listOf(SqlValue.Text(pageId.value))) { row -> ids += FileReferences.idsIn(row.text(0)) }
        ids
    }

    /** The rows of [ids] and their stored variant widths. */
    suspend fun filesOf(ids: Collection<FileId>): List<Pair<StoredFile, List<Int>>> = service.runOnReader { executor ->
        val idList = listOf(jsonList(ids.map { it.value }))
        val widths = HashMap<String, MutableList<Int>>()
        executor.queryBlocking(FileSchema.SELECT_VARIANT_WIDTHS_OF, idList) { row -> widths.getOrPut(row.text(0)) { ArrayList() } += row.long(1).toInt() }
        executor.queryBlocking(FileSchema.SELECT_FILES_OF, idList, ::readFile).map { it to widths[it.id.value].orEmpty() }
    }

    /**
     * Stores [bytes] (already checked: [image] from the sniffer or null for any other type, the id from [nonce]) as file
     * [id], named [name], uploaded by [principalKey] on [home]. Idempotent: a ready file of that id keeps its name, home
     * and uploader; a deleted one stays deleted. The blob is shared with any other id of the same bytes.
     */
    suspend fun put(
        id: FileId,
        nonce: ByteArray,
        bytes: ByteArray,
        image: ImageInfo?,
        principalKey: String?,
        home: FileHome,
        name: String = "",
        uploadedAt: Long = now(),
    ): PutOutcome {
        val sha = Sha256.hex(bytes)
        return service.runOnWriter { executor ->
            val existing = read(executor, id)
            if (existing != null && existing.isReady) return@runOnWriter PutOutcome.Existed
            if (existing != null && existing.isDeleted) return@runOnWriter PutOutcome.Deleted
            executor.executeBlocking(FileSchema.INSERT_BLOB, listOf(SqlValue.Text(sha), SqlValue.Blob(bytes), SqlValue.Integer(bytes.size.toLong())))
            executor.executeBlocking(
                FileSchema.UPSERT_READY,
                listOf(
                    SqlValue.Text(id.value), SqlValue.Text(sha), SqlValue.Text(FileIds.nonceHex(nonce)), SqlValue.Text(image?.format?.mimeType ?: OCTET_STREAM),
                    SqlValue.Integer(image?.width?.toLong() ?: 0), SqlValue.Integer(image?.height?.toLong() ?: 0), SqlValue.boolean(image?.animated == true),
                    SqlValue.Integer(bytes.size.toLong()), SqlValue.textOrNull(principalKey), SqlValue.Integer(uploadedAt), SqlValue.Text(name),
                    SqlValue.textOrNull((home as? FileHome.Page)?.pageId?.value), SqlValue.boolean(home == FileHome.Files),
                ),
            )
            PutOutcome.Created
        }
    }

    // ---- Rename, keep, delete (docs/files.md §4) ----

    suspend fun rename(id: FileId, principalKey: String, name: String): FileChange = change(id, principalKey, FileAccess::mayRename) { executor, _ ->
        executor.executeBlocking(FileSchema.RENAME, listOf(SqlValue.Text(name), SqlValue.Text(id.value)))
    }

    /** Silences the unused warning and Inbox item for everyone; whoever may delete the file may keep it. */
    suspend fun keep(id: FileId, principalKey: String): FileChange = change(id, principalKey, FileAccess::mayDelete) { executor, _ ->
        executor.executeBlocking(FileSchema.KEEP, listOf(SqlValue.Integer(now() + FileRules.KEEP_DAYS.days.inWholeMilliseconds), SqlValue.Text(id.value)))
    }

    /** Deletes the bytes and variants of [id] for good and leaves a tombstone. [onlyUnused]: refused once it is on a page again. */
    suspend fun delete(id: FileId, principalKey: String, onlyUnused: Boolean = false): FileChange =
        change(id, principalKey, { use -> FileAccess.mayDelete(use) && !(onlyUnused && use.onPages) }) { executor, file ->
            executor.executeBlocking(FileSchema.DELETE_VARIANTS, listOf(SqlValue.Text(id.value)))
            executor.executeBlocking(FileSchema.MARK_DELETED, listOf(SqlValue.Integer(now()), SqlValue.Text(id.value)))
            if (file.sha256 != null) executor.executeBlocking(FileSchema.DELETE_ORPHAN_BLOB, listOf(SqlValue.Text(file.sha256), SqlValue.Text(file.sha256)))
        }

    /**
     * Applies [write] if [principalKey] sees the file and [allowed] says yes. Where the file is and what the principal
     * may see are read inside the writer's transaction, so no push or access change can come between check and write.
     */
    private suspend fun change(id: FileId, principalKey: String, allowed: (FileUse) -> Boolean, write: (DriverSqlExecutor, StoredFile) -> Unit): FileChange =
        service.runOnWriter { executor ->
            val file = read(executor, id)?.takeIf { it.isReady || it.isDeleted } ?: return@runOnWriter FileChange.Hidden
            val facts = FileReferenceIndex.factsNow(executor, file)
            val use = service.gateFor(principalKey).fileUse(facts)
            when {
                !FileAccess.maySee(use) -> FileChange.Hidden
                file.isDeleted -> FileChange.Deleted
                !allowed(use) -> FileChange.Forbidden
                else -> {
                    write(executor, file)
                    FileChange.Done(facts)
                }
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
    suspend fun describe(file: StoredFile): FileInfo = describe(file, if (file.isReady) variantWidths(file.id) else emptyList())

    fun describe(file: StoredFile, variants: List<Int>): FileInfo {
        val state = when {
            file.isReady -> FileStates.READY
            file.isDeleted -> FileStates.DELETED
            now() - file.createdAt > FileStates.STALLED_AFTER_MILLIS -> FileStates.STALLED
            else -> FileStates.PENDING
        }
        return FileInfo(
            id = file.id.value,
            state = state,
            mimeType = if (file.isReady) file.servedType else file.mimeType,
            width = file.width,
            height = file.height,
            byteSize = file.byteSize,
            nonce = if (file.isReady) file.nonce.orEmpty() else "",
            variants = variants,
            uploaderUserId = file.uploaderUserId,
            since = if (file.isReady || file.isDeleted) null else file.createdAt,
            name = file.name,
        )
    }

    // ---- Moves across workspaces ----

    /** Everything needed to recreate [ids] elsewhere: rows, blobs and variants; a deleted file's tombstone; no pending ones. */
    suspend fun export(ids: Collection<FileId>): List<FileExport> = service.runOnReader { executor ->
        ids.mapNotNull { id ->
            val file = read(executor, id) ?: return@mapNotNull null
            if (file.isDeleted) return@mapNotNull FileExport(file, ByteArray(0), emptyList())
            if (!file.isReady) return@mapNotNull null
            val bytes = executor.queryBlocking(FileSchema.SELECT_BLOB, listOf(SqlValue.Text(file.sha256!!))) { it.blob(0) }.firstOrNull() ?: return@mapNotNull null
            val variants = executor.queryBlocking(FileSchema.SELECT_VARIANTS, listOf(SqlValue.Text(id.value)), ::readVariant)
            FileExport(file, bytes, variants)
        }
    }

    /**
     * Copies [exports] in (same ids, nonces, names and variants), each on the page [homeOf] names; files already here
     * are skipped. Each blob is re-hashed and its id re-derived on arrival, so a damaged export can't store other bytes
     * under an id. [copiedBy]: who made a copy and so is its uploader; null (a move): the uploader and time stay.
     * Returns the ids stored here that weren't before.
     */
    suspend fun import(exports: List<FileExport>, copiedBy: String?, homeOf: (StoredFile) -> PageId): List<FileId> {
        val imported = ArrayList<FileId>()
        for (export in exports) {
            val file = export.file
            if (file.isDeleted) {
                service.runOnWriter { executor ->
                    executor.executeBlocking(
                        FileSchema.INSERT_DELETED,
                        listOf(SqlValue.Text(file.id.value), SqlValue.textOrNull(copiedBy ?: file.createdBy), SqlValue.Integer(file.createdAt), SqlValue.Text(file.name), SqlValue.Integer(now())),
                    )
                }
                continue
            }
            val nonce = file.nonce?.let(FileIds::nonceOf) ?: continue
            if (!FileIds.matches(file.id, nonce, export.bytes)) continue
            val outcome = put(
                file.id, nonce, export.bytes, file.info, copiedBy ?: file.createdBy, FileHome.Page(homeOf(file)), file.name,
                uploadedAt = if (copiedBy == null) file.createdAt else now(),
            )
            if (outcome == PutOutcome.Deleted) continue
            if (outcome == PutOutcome.Created) imported += file.id
            for (variant in export.variants) putVariant(file.id, variant.width, variant.height, variant.mimeType, variant.bytes)
        }
        return imported
    }

    /** The files uploaded on one of [pageIds]. */
    suspend fun homedOn(pageIds: Collection<PageId>): List<FileId> = service.runOnReader { executor ->
        executor.queryBlocking(FileSchema.SELECT_FILES_HOMED_ON, listOf(jsonList(pageIds.map { it.value }))) { FileId(it.text(0)) }
    }

    /**
     * Removes those of [ids] that left this workspace with a move (docs/files.md §4): named by nothing here any more, and
     * uploaded neither on Files nor on a page that is still here. No tombstone, so a move back finds the id free. The
     * caller knows that the other workspace holds them. Returns how many went.
     */
    suspend fun removeMoved(ids: Collection<FileId>): Int {
        if (ids.isEmpty()) return 0
        return service.runOnWriter { executor ->
            val references = FileReferenceIndex.load(executor)
            var removed = 0
            for (id in ids) {
                val file = read(executor, id) ?: continue
                if (references.isNamed(id.value) || file.onFiles || references.factsOf(file).home != null) continue
                remove(executor, file)
                removed++
            }
            removed
        }
    }

    private fun remove(executor: DriverSqlExecutor, file: StoredFile) {
        executor.executeBlocking(FileSchema.DELETE_VARIANTS, listOf(SqlValue.Text(file.id.value)))
        executor.executeBlocking(FileSchema.DELETE_FILE, listOf(SqlValue.Text(file.id.value)))
        if (file.sha256 != null) executor.executeBlocking(FileSchema.DELETE_ORPHAN_BLOB, listOf(SqlValue.Text(file.sha256), SqlValue.Text(file.sha256)))
    }

    // ---- Unused files (docs/files.md §5) ----

    /**
     * One sweep: files on a live block are marked referenced, the others get `unreferenced_since`. Stored files are never
     * deleted here; only **pending** rows (no bytes yet) that nothing names any more go, after their grace
     * ([referencedGraceMillis] once a page named them, [neverReferencedGraceMillis] otherwise). Returns how many went.
     */
    suspend fun track(referencedGraceMillis: Long = REFERENCED_GRACE_MILLIS, neverReferencedGraceMillis: Long = NEVER_REFERENCED_GRACE_MILLIS): Int {
        val references = service.fileReferences()
        val sweepAt = now()
        val rows = service.runOnReader { executor ->
            executor.queryBlocking(FileSchema.SELECT_TRACKED_FILES) { row ->
                TrackedRow(row.text(0), row.text(1) == FileStates.PENDING, row.boolean(2), if (row.isNull(3)) null else row.long(3), row.long(4))
            }
        }
        var removed = 0
        for (chunk in rows.chunked(TRACK_CHUNK)) {
            removed += service.runOnWriter { executor ->
                var removedHere = 0
                for (row in chunk) {
                    if (references.pagesOf(row.id).isNotEmpty()) {
                        if (!row.everReferenced || row.unreferencedSince != null) executor.executeBlocking(FileSchema.MARK_REFERENCED, listOf(SqlValue.Text(row.id)))
                        continue
                    }
                    val since = row.unreferencedSince ?: if (row.everReferenced) sweepAt else row.createdAt
                    if (row.unreferencedSince == null) executor.executeBlocking(FileSchema.MARK_UNREFERENCED, listOf(SqlValue.Integer(since), SqlValue.Text(row.id)))
                    val grace = if (row.everReferenced) referencedGraceMillis else neverReferencedGraceMillis
                    if (!row.pending || references.isNamed(row.id) || sweepAt - since < grace) continue
                    // A push may have named it, or its bytes may have come, since the reads above: check again here.
                    val namedNow = executor.queryBlocking(FileSchema.ANY_REFERENCE, listOf(SqlValue.Text(HikiFileUrl.PREFIX + row.id))) { it.long(0) == 1L }.single()
                    val file = read(executor, FileId(row.id))
                    if (namedNow || file == null || file.state != FileStates.PENDING) continue
                    remove(executor, file)
                    removedHere++
                }
                removedHere
            }
        }
        return removed
    }

    private class TrackedRow(val id: String, val pending: Boolean, val everReferenced: Boolean, val unreferencedSince: Long?, val createdAt: Long)

    companion object {
        const val TRACK_CHUNK = 100

        /** A pending row goes 30 days after the last reference went away (text edits and the apps' own undo). */
        const val REFERENCED_GRACE_MILLIS: Long = 30L * 24 * 60 * 60 * 1000

        /** 7 days for a declared upload no page ever named. */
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
            name = row.text(13),
            homePageId = row.textOrNull(14)?.let(::PageId),
            onFiles = row.boolean(15),
            keptUntil = if (row.isNull(16)) null else row.long(16),
        )

        private fun jsonList(values: List<String>) = SqlValue.Text(values.joinToString(",", "[", "]") { "\"$it\"" })

        private fun readVariant(row: SqlRow) = StoredVariant(row.long(0).toInt(), row.long(1).toInt(), row.text(2), row.blob(3))
    }
}

/** A file on its way to another workspace (moves and copies). */
internal class FileExport(val file: StoredFile, val bytes: ByteArray, val variants: List<StoredVariant>)
