package io.hiki.storage.files

import io.hiki.core.files.FileId
import io.hiki.core.files.FileInfo
import io.hiki.core.files.ImageFormat
import io.hiki.core.files.ImageInfo
import io.hiki.core.model.PageId
import io.hiki.core.operations.HikiJson
import io.hiki.core.sql.SqlRow
import io.hiki.core.sql.SqlValue
import io.hiki.storage.ClientDatabase
import kotlinx.serialization.SerializationException

/** A file in this device's cache (`local_files`). */
class CachedFile internal constructor(
    val id: FileId,
    val nonce: String?,
    /** What it is as a picture; null: a file pages don't draw. */
    val image: ImageInfo?,
    val byteSize: Long,
    val bytes: ByteArray,
    val state: String,
    val pageId: PageId?,
    val failure: String?,
    val createdAt: Long,
    /** The name it was added under here; "" for pictures and downloads. */
    val name: String,
)

/** A variant in this device's cache (`local_file_variants`). */
class CachedVariant internal constructor(val fileId: FileId, val width: Int, val height: Int, val format: ImageFormat, val bytes: ByteArray, val origin: String)

/**
 * This device's file cache in its client database (docs/images.md §5, client schema 15): originals and variants,
 * pending uploads (never evicted) and downloads (evicted least recently used beyond [budgetBytes]).
 */
class ClientFileCache internal constructor(
    private val database: ClientDatabase,
    private val now: () -> Long,
    /** The most cached (evictable) bytes kept; pending uploads don't count against it and are never evicted. */
    var budgetBytes: Long = DEFAULT_BUDGET_BYTES,
) {
    suspend fun file(id: FileId): CachedFile? = database.read { executor ->
        executor.query("SELECT $FILE_COLUMNS FROM local_files WHERE id = ?", listOf(SqlValue.Text(id.value)), ::readFile).firstOrNull()
    }

    /** The own sizes of those of [ids] whose originals this device keeps (no bytes read). */
    suspend fun dimensions(ids: Collection<FileId>): Map<FileId, ImageDimensions> {
        if (ids.isEmpty()) return emptyMap()
        val placeholders = ids.joinToString(",") { "?" }
        return database.read { executor ->
            executor.query(
                "SELECT id, width, height FROM local_files WHERE id IN ($placeholders) AND width > 0 AND height > 0",
                ids.map { SqlValue.Text(it.value) },
            ) { row -> FileId(row.text(0)) to ImageDimensions(row.long(1).toInt(), row.long(2).toInt()) }
        }.toMap()
    }

    /** The files in [state], oldest first (no bytes read: each can be 20 MB). */
    suspend fun idsIn(state: String): List<FileId> = database.read { executor ->
        executor.query("SELECT id FROM local_files WHERE state = ? ORDER BY created_at", listOf(SqlValue.Text(state))) { FileId(it.text(0)) }
    }

    /** The state of [id] here, or null when this device doesn't keep it (no bytes read). */
    suspend fun stateOf(id: FileId): String? = database.read { executor ->
        executor.query("SELECT state FROM local_files WHERE id = ?", listOf(SqlValue.Text(id.value))) { it.text(0) }.firstOrNull()
    }

    /** Keeps a file; [image] null: not a picture pages draw. A file kept already only counts as used again. */
    suspend fun putFile(id: FileId, nonce: String?, image: ImageInfo?, bytes: ByteArray, state: String, pageId: PageId?, name: String = "") {
        val at = now()
        database.transaction { executor ->
            executor.execute(
                """INSERT INTO local_files(id, nonce, mime, width, height, animated, byte_size, bytes, state, page_id, failure, created_at, last_used_at, name)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, ?, ?, ?)
                   ON CONFLICT(id) DO UPDATE SET last_used_at = excluded.last_used_at""",
                listOf(
                    SqlValue.Text(id.value), SqlValue.textOrNull(nonce), SqlValue.Text(image?.format?.mimeType ?: OTHER_MIME_TYPE), SqlValue.Integer((image?.width ?: 0).toLong()),
                    SqlValue.Integer((image?.height ?: 0).toLong()), SqlValue.boolean(image?.animated ?: false), SqlValue.Integer(bytes.size.toLong()), SqlValue.Blob(bytes),
                    SqlValue.Text(state), SqlValue.textOrNull(pageId?.value), SqlValue.Integer(at), SqlValue.Integer(at),
                    SqlValue.Text(name),
                ),
            )
        }
    }

    suspend fun setState(id: FileId, state: String, failure: String? = null) = database.transaction { executor ->
        executor.execute("UPDATE local_files SET state = ?, failure = ? WHERE id = ?", listOf(SqlValue.Text(state), SqlValue.textOrNull(failure), SqlValue.Text(id.value)))
    }

    /** Renames a file that waits to upload. */
    suspend fun setName(id: FileId, name: String) = database.transaction { executor ->
        executor.execute("UPDATE local_files SET name = ? WHERE id = ?", listOf(SqlValue.Text(name), SqlValue.Text(id.value)))
    }

    /** What the server last said of the files whose chips this device shows (`known_files`). */
    suspend fun knownFiles(): List<FileInfo> = database.read { executor -> executor.query("SELECT info FROM known_files") { it.text(0) } }.mapNotNull { json ->
        try {
            HikiJson.client.decodeFromString(FileInfo.serializer(), json)
        } catch (malformed: SerializationException) {
            null
        }
    }

    suspend fun putKnown(infos: Collection<FileInfo>) {
        if (infos.isEmpty()) return
        database.transaction { executor ->
            for (info in infos) {
                executor.execute(
                    "INSERT OR REPLACE INTO known_files(id, info) VALUES (?, ?)",
                    listOf(SqlValue.Text(info.id), SqlValue.Text(HikiJson.client.encodeToString(FileInfo.serializer(), info))),
                )
            }
        }
    }

    suspend fun delete(id: FileId) = database.transaction { executor ->
        executor.execute("DELETE FROM local_file_variants WHERE file_id = ?", listOf(SqlValue.Text(id.value)))
        executor.execute("DELETE FROM local_files WHERE id = ?", listOf(SqlValue.Text(id.value)))
    }

    suspend fun putVariant(fileId: FileId, width: Int, height: Int, format: ImageFormat, bytes: ByteArray, origin: String) = database.transaction { executor ->
        executor.execute(
            "INSERT OR REPLACE INTO local_file_variants(file_id, width, height, mime, bytes, origin, last_used_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
            listOf(SqlValue.Text(fileId.value), SqlValue.Integer(width.toLong()), SqlValue.Integer(height.toLong()), SqlValue.Text(format.mimeType), SqlValue.Blob(bytes), SqlValue.Text(origin), SqlValue.Integer(now())),
        )
    }

    suspend fun variants(fileId: FileId): List<CachedVariant> = database.read { executor ->
        executor.query("SELECT $VARIANT_COLUMNS FROM local_file_variants WHERE file_id = ? ORDER BY width", listOf(SqlValue.Text(fileId.value)), ::readVariant)
    }

    /** The narrowest cached variant at least [width] wide, or null. */
    suspend fun variantAtLeast(fileId: FileId, width: Int): CachedVariant? = database.read { executor ->
        executor.query(
            "SELECT $VARIANT_COLUMNS FROM local_file_variants WHERE file_id = ? AND width >= ? ORDER BY width LIMIT 1",
            listOf(SqlValue.Text(fileId.value), SqlValue.Integer(width.toLong())),
            ::readVariant,
        ).firstOrNull()
    }

    suspend fun setVariantOrigin(fileId: FileId, width: Int, origin: String) = database.transaction { executor ->
        executor.execute("UPDATE local_file_variants SET origin = ? WHERE file_id = ? AND width = ?", listOf(SqlValue.Text(origin), SqlValue.Text(fileId.value), SqlValue.Integer(width.toLong())))
    }

    /** Marks [fileId] (and its variant [variantWidth], if any) as just used, for eviction. */
    suspend fun touch(fileId: FileId, variantWidth: Int?) = database.transaction { executor ->
        val at = SqlValue.Integer(now())
        if (variantWidth == null) executor.execute("UPDATE local_files SET last_used_at = ? WHERE id = ?", listOf(at, SqlValue.Text(fileId.value)))
        else executor.execute("UPDATE local_file_variants SET last_used_at = ? WHERE file_id = ? AND width = ?", listOf(at, SqlValue.Text(fileId.value), SqlValue.Integer(variantWidth.toLong())))
    }

    /** Bytes the evictable entries take (everything but pending originals and variants waiting to upload). */
    suspend fun evictableBytes(): Long = database.read { executor ->
        val originals = executor.query("SELECT COALESCE(SUM(byte_size), 0) FROM local_files WHERE state NOT IN (?, ?)", listOf(SqlValue.Text(PENDING), SqlValue.Text(FAILED))) { it.long(0) }.single()
        val variants = executor.query("SELECT COALESCE(SUM(length(bytes)), 0) FROM local_file_variants WHERE origin <> ?", listOf(SqlValue.Text(ORIGIN_UPLOAD))) { it.long(0) }.single()
        originals + variants
    }

    /**
     * Evicts the least recently used cached originals and variants until the evictable bytes fit [budgetBytes]; never
     * a pending or failed upload, a variant waiting to be uploaded, or anything used in the last [RECENT_MILLIS].
     * Returns how many entries went.
     */
    suspend fun evict(): Int {
        var over = evictableBytes() - budgetBytes
        if (over <= 0) return 0
        val cutoff = now() - RECENT_MILLIS
        return database.transaction { executor ->
            class Entry(val fileId: String, val width: Long?, val bytes: Long, val lastUsed: Long)
            val entries = executor.query(
                "SELECT id, NULL, byte_size, last_used_at FROM local_files WHERE state NOT IN (?, ?) AND last_used_at < ? " +
                    "UNION ALL SELECT file_id, width, length(bytes), last_used_at FROM local_file_variants WHERE origin <> ? AND last_used_at < ? ORDER BY 4",
                listOf(SqlValue.Text(PENDING), SqlValue.Text(FAILED), SqlValue.Integer(cutoff), SqlValue.Text(ORIGIN_UPLOAD), SqlValue.Integer(cutoff)),
            ) { row -> Entry(row.text(0), if (row.isNull(1)) null else row.long(1), row.long(2), row.long(3)) }
            var evicted = 0
            for (entry in entries) {
                if (over <= 0) break
                if (entry.width == null) executor.execute("DELETE FROM local_files WHERE id = ?", listOf(SqlValue.Text(entry.fileId)))
                else executor.execute("DELETE FROM local_file_variants WHERE file_id = ? AND width = ?", listOf(SqlValue.Text(entry.fileId), SqlValue.Integer(entry.width)))
                over -= entry.bytes
                evicted++
            }
            evicted
        }
    }

    companion object {
        /** `local_files.state`: inserted here, not uploaded yet (never evicted). */
        const val PENDING = "pending"

        /** This device's own upload, done. */
        const val UPLOADED = "uploaded"

        /** Downloaded. */
        const val CACHED = "cached"

        /** Refused for good ([failure] holds the code); kept until the user removes it. */
        const val FAILED = "failed"

        /** `local_file_variants.origin`: made here at insert, waiting to be uploaded. */
        const val ORIGIN_UPLOAD = "upload"
        const val ORIGIN_UPLOADED = "uploaded"
        const val ORIGIN_SERVER = "server"

        /** Made here to view a file that had no variant; never uploaded. */
        const val ORIGIN_LOCAL = "local"

        const val DEFAULT_BUDGET_BYTES: Long = 256L * 1024 * 1024
        const val RECENT_MILLIS: Long = 60_000

        /** `local_files.mime` of a file pages don't draw. */
        private const val OTHER_MIME_TYPE = "application/octet-stream"

        private const val FILE_COLUMNS = "id, nonce, mime, width, height, animated, byte_size, bytes, state, page_id, failure, created_at, name"
        private const val VARIANT_COLUMNS = "file_id, width, height, mime, bytes, origin"

        private fun readFile(row: SqlRow) = CachedFile(
            id = FileId(row.text(0)),
            nonce = row.textOrNull(1),
            image = ImageFormat.ofMimeType(row.text(2))?.let { format -> ImageInfo(format, row.long(3).toInt(), row.long(4).toInt(), row.boolean(5)) },
            byteSize = row.long(6),
            bytes = row.blob(7),
            state = row.text(8),
            pageId = row.textOrNull(9)?.let(::PageId),
            failure = row.textOrNull(10),
            createdAt = row.long(11),
            name = row.text(12),
        )

        private fun readVariant(row: SqlRow) = CachedVariant(
            FileId(row.text(0)), row.long(1).toInt(), row.long(2).toInt(), ImageFormat.ofMimeType(row.text(3)) ?: ImageFormat.Png, row.blob(4), row.text(5),
        )
    }
}
