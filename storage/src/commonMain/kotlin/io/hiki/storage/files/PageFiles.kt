package io.hiki.storage.files

import io.hiki.core.export.RasterImage
import io.hiki.core.files.FileId
import io.hiki.core.files.ImageCheck
import io.hiki.core.files.ImageFormat
import io.hiki.core.files.ImageInfo
import io.hiki.core.model.PageId
import kotlinx.coroutines.flow.StateFlow

/**
 * **The app-facing seam for images in pages** (docs/images-api.md §3): one per open workspace, next to its store.
 * Implemented by [ClientFiles]; [InMemoryPageFiles] is a TEMPORARY stand-in for the UI until the session wires it.
 */
interface PageFiles {
    /** Checks picked, pasted or dropped bytes (sniff, size, pixels, SVG safety). Cheap; never decodes. */
    fun check(bytes: ByteArray): ImageCheck

    /**
     * Keeps [original] (checked Ok; after the downscale dialog, the downscaled bytes) and the [variants] the UI made
     * with [ImageCodec.makeVariants], queues their upload and returns the Markdown of the new block
     * (`ImageMarkdown.of(id, alt)`). Works offline. [pageId]: the page the block goes into.
     */
    suspend fun insert(pageId: PageId, original: ByteArray, info: ImageInfo, variants: List<ImageVariant>, alt: String = ""): InsertedImage

    /**
     * The bytes to draw for [fileId] on [pageId] at [displayWidthPx] device pixels: the best cached or downloaded
     * variant, else the original ([ImageLoad.Ready.variantWidth] null).
     */
    suspend fun load(pageId: PageId, fileId: FileId, displayWidthPx: Int): ImageLoad

    /** The original (export, "Open", copying the image into another workspace). */
    suspend fun original(pageId: PageId, fileId: FileId): ImageLoad

    /**
     * The originals' own sizes of [fileIds] on [pageId], without their bytes (from this device's cache, else the
     * server's file info), so image blocks are laid out at their final size before the picture loads. Files whose size
     * isn't known (offline, not found) are left out.
     */
    suspend fun dimensions(pageId: PageId, fileIds: Collection<FileId>): Map<FileId, ImageDimensions> = emptyMap()

    /** Keeps a variant this device made to view a file that had none (never uploaded). */
    suspend fun keepLocalVariant(fileId: FileId, variant: ImageVariant)

    /** Upload state of every file this device inserted and hasn't finished uploading. */
    val uploads: StateFlow<Map<FileId, UploadState>>

    /** Retries waiting and failed uploads now ("Try again"). */
    suspend fun retryUploads()

    /** Drops a failed upload (the user removed its block). */
    suspend fun discard(fileId: FileId)
}

/** An original image's own size in pixels. */
data class ImageDimensions(val width: Int, val height: Int)

/** A resized copy made on the device: [width] is one of `ImageRules.THUMBNAIL_WIDTHS`. */
class ImageVariant(val width: Int, val height: Int, val format: ImageFormat, val bytes: ByteArray)

/** What [PageFiles.insert] made: the id, and the Markdown to write as the block's text. */
data class InsertedImage(val fileId: FileId, val markdown: String)

sealed interface ImageLoad {
    /** [info] describes [bytes] (a variant's own size when [variantWidth] is set). */
    class Ready(val bytes: ByteArray, val info: ImageInfo, val variantWidth: Int?) : ImageLoad

    /**
     * Referenced but not on the server yet (another device's upload in flight): "X is uploading this image" with
     * [uploaderUserId] (null: unknown), a placeholder of [width] × [height] when known (0 otherwise); [stalled] after
     * 24 h ("Upload didn't finish", Remove). Retried on the next feed nudge.
     */
    data class Pending(val uploaderUserId: String?, val width: Int, val height: Int, val stalled: Boolean) : ImageLoad

    /** Not in the cache and the server can't be reached: "Not available offline". */
    data object Offline : ImageLoad

    /** No access, or collected and nobody has it any more. */
    data object NotFound : ImageLoad
}

enum class UploadState { Waiting, Uploading, WorkspaceFull, Failed }

/**
 * Decoding and encoding images, per platform (docs/images-api.md §4), **implemented by the UI** (Skia on desktop and
 * web, `ImageDecoder`/`Bitmap` on Android). The backend never decodes. Downscaling writes JPEG at quality 90; PNG and
 * WebP keep their format (mockup decision, 2026-11-26).
 */
interface ImageCodec {
    /** Variants for `ImageRules.variantWidthsFor(info)` (WebP where the platform encodes it, else JPEG/PNG). */
    suspend fun makeVariants(bytes: ByteArray, info: ImageInfo, widths: List<Int>): List<ImageVariant>

    /** The downscale dialog: the largest re-encoding of [bytes] that fits [maxBytes], or null if impossible. */
    suspend fun downscaleToFit(bytes: ByteArray, info: ImageInfo, maxBytes: Long): ByteArray?

    /** Export to PDF: decoded pixels at most [maxWidth] wide. */
    suspend fun decode(bytes: ByteArray, info: ImageInfo, maxWidth: Int): RasterImage?
}
