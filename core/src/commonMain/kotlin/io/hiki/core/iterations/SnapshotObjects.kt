package io.hiki.core.iterations

import io.hiki.core.canvas.PageLayout
import io.hiki.core.files.Sha256
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Content-addressed storage of snapshots (docs/iterations.md §14, git's trees and blobs): one object per **block**,
 * one per **row-table chunk** of [ROWS_PER_CHUNK] rows, and one **manifest** per iteration naming them by SHA-256
 * (lowercase hex). An unchanged block costs one hash in the manifest. Objects are canonical JSON (UTF-8): the same
 * content always gives the same bytes and hash.
 */
object SnapshotObjects {
    const val ROWS_PER_CHUNK: Int = 256

    /** Canonical: no pretty printing, defaults left out, unknown fields ignored on read (later formats add fields). */
    val json: Json = Json {
        encodeDefaults = false
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    @Serializable
    data class Manifest(
        val format: Int = Snapshot.FORMAT,
        val pageId: PageId,
        val title: String,
        val layout: PageLayout = PageLayout.Document,
        val types: List<SnapshotType> = emptyList(),
        val properties: List<SnapshotProperty> = emptyList(),
        /** Block object hashes, in page order. */
        val blocks: List<String> = emptyList(),
        val subpages: List<SnapshotSubpage> = emptyList(),
        val databases: List<DatabaseManifest> = emptyList(),
        val atSequence: Long = 0,
        val capturedAt: Long = 0,
    )

    @Serializable
    data class DatabaseManifest(
        val blockId: BlockId,
        val columns: List<SnapshotColumn>,
        /** Row chunk object hashes, in row order. */
        val chunks: List<String> = emptyList(),
        val rowsNotCaptured: Int = 0,
    )

    @Serializable
    private data class RowChunk(val rows: List<SnapshotRow>)

    /** A snapshot split into objects: [manifest] (hash [manifestHash]) and every object it names, by hash. */
    class Split(val manifest: ByteArray, val manifestHash: String, val objects: Map<String, ByteArray>) {
        /** Manifest + objects, counting shared objects once. */
        val byteSize: Long get() = manifest.size.toLong() + objects.values.sumOf { it.size.toLong() }
    }

    fun split(snapshot: Snapshot): Split {
        val objects = LinkedHashMap<String, ByteArray>()
        fun put(bytes: ByteArray): String = hash(bytes).also { objects[it] = bytes }
        val blockHashes = snapshot.blocks.map { put(encode(SnapshotBlock.serializer(), it)) }
        val databases = snapshot.databases.map { table ->
            DatabaseManifest(
                blockId = table.blockId,
                columns = table.columns,
                chunks = table.rows.chunked(ROWS_PER_CHUNK).map { put(encode(RowChunk.serializer(), RowChunk(it))) },
                rowsNotCaptured = table.rowsNotCaptured,
            )
        }
        val manifest = Manifest(
            format = snapshot.format,
            pageId = snapshot.pageId,
            title = snapshot.title,
            layout = snapshot.layout,
            types = snapshot.types,
            properties = snapshot.properties,
            blocks = blockHashes,
            subpages = snapshot.subpages,
            databases = databases,
            atSequence = snapshot.atSequence,
            capturedAt = snapshot.capturedAt,
        )
        val manifestBytes = encode(Manifest.serializer(), manifest)
        return Split(manifestBytes, hash(manifestBytes), objects)
    }

    /** The hashes a manifest names (for ref counts). */
    fun referencedHashes(manifest: ByteArray): List<String> {
        val decoded = decodeManifest(manifest) ?: return emptyList()
        return decoded.blocks + decoded.databases.flatMap { it.chunks }
    }

    fun decodeManifest(bytes: ByteArray): Manifest? =
        runCatching { json.decodeFromString(Manifest.serializer(), bytes.decodeToString()) }.getOrNull()

    /** Rebuilds the snapshot; null when the manifest or an object it names is missing or unreadable. */
    fun join(manifest: ByteArray, lookup: (String) -> ByteArray?): Snapshot? {
        val decoded = decodeManifest(manifest) ?: return null
        val blocks = decoded.blocks.map { hash ->
            val bytes = lookup(hash) ?: return null
            runCatching { json.decodeFromString(SnapshotBlock.serializer(), bytes.decodeToString()) }.getOrNull() ?: return null
        }
        val databases = decoded.databases.map { table ->
            val rows = table.chunks.flatMap { hash ->
                val bytes = lookup(hash) ?: return null
                runCatching { json.decodeFromString(RowChunk.serializer(), bytes.decodeToString()) }.getOrNull()?.rows ?: return null
            }
            SnapshotDatabase(table.blockId, table.columns, rows, table.rowsNotCaptured)
        }
        return Snapshot(
            format = decoded.format,
            pageId = decoded.pageId,
            title = decoded.title,
            layout = decoded.layout,
            types = decoded.types,
            properties = decoded.properties,
            blocks = blocks,
            subpages = decoded.subpages,
            databases = databases,
            atSequence = decoded.atSequence,
            capturedAt = decoded.capturedAt,
        )
    }

    /** A whole snapshot as one canonical JSON document (the wire form of `GET …/iterations/{id}` and the device cache). */
    fun encodeSnapshot(snapshot: Snapshot): String = json.encodeToString(Snapshot.serializer(), snapshot)

    fun decodeSnapshot(text: String): Snapshot? = runCatching { json.decodeFromString(Snapshot.serializer(), text) }.getOrNull()

    private fun <T> encode(serializer: kotlinx.serialization.KSerializer<T>, value: T): ByteArray =
        json.encodeToString(serializer, value).encodeToByteArray()

    /**
     * An object as stored: DEFLATE-compressed behind a 0x00 marker when that is smaller, else the JSON as it is (which
     * starts with `{` or `[`, never 0x00). The hash is always of the JSON, so stored objects of either form mix.
     */
    fun pack(bytes: ByteArray): ByteArray {
        if (bytes.size < PACK_THRESHOLD) return bytes
        val deflated = io.hiki.core.export.codec.Deflate.deflate(bytes)
        if (deflated.size + 1 >= bytes.size) return bytes
        return ByteArray(deflated.size + 1).also { packed -> deflated.copyInto(packed, 1) }
    }

    /** [pack]'s inverse; null when a compressed object is damaged. */
    fun unpack(stored: ByteArray): ByteArray? {
        if (stored.isEmpty() || stored[0] != PACKED_MARKER) return stored
        return io.hiki.core.export.codec.Inflate.inflate(stored.copyOfRange(1, stored.size), MAX_UNPACKED)
    }

    private const val PACKED_MARKER: Byte = 0
    private const val PACK_THRESHOLD = 128
    private const val MAX_UNPACKED = 64 * 1024 * 1024

    fun hash(bytes: ByteArray): String = Sha256.digest(bytes).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
}
