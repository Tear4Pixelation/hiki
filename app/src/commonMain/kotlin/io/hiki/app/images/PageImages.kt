package io.hiki.app.images

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.unit.Density
import io.hiki.core.files.FileId
import io.hiki.core.files.ImageFormat
import io.hiki.core.files.ImageInfo
import io.hiki.core.files.ImageRules
import io.hiki.core.files.ImageSniffer
import io.hiki.core.model.PageId
import androidx.compose.runtime.mutableStateMapOf
import io.hiki.storage.createSyncHttpClient
import io.hiki.storage.files.ImageDimensions
import io.hiki.storage.files.ImageLoad
import io.hiki.storage.files.PageFiles
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.readRawBytes
import io.ktor.http.isSuccess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The `/image` placeholder's text while it is shown and not written (never stored: an image fills it first). */
internal object ImagePlaceholder {
    const val TEXT = "![](hiki:new-image)"
}

/** A decoded image ready to draw: a bitmap, or an SVG drawing; [width] × [height] its own size in pixels. */
internal sealed interface DecodedImage {
    val width: Int
    val height: Int

    class Bitmap(val bitmap: ImageBitmap) : DecodedImage {
        override val width: Int get() = bitmap.width
        override val height: Int get() = bitmap.height
    }

    class Drawing(val painter: Painter, override val width: Int, override val height: Int) : DecodedImage
}

/**
 * The images of the open workspace for its editors (docs/images-api.md): [files] (the workspace's [PageFiles],
 * `SessionSync.files`) and the device's codec, with a small cache of decoded images and the external images the user
 * loaded in this session ("Load" on an `http(s)` image, images.md §8: never loaded on their own).
 */
class PageImages(val files: PageFiles) {
    internal val codec = AppImageCodec()

    private val decoded = LinkedHashMap<String, DecodedImage>()
    private val externalBytes = HashMap<String, ByteArray>()
    private val httpClient: HttpClient by lazy { createSyncHttpClient() }

    /** A decoded image from the cache (most recently used kept, [CACHE_SIZE] at most). */
    internal fun cached(key: String): DecodedImage? = decoded.remove(key)?.also { decoded[key] = it }

    internal fun remember(key: String, image: DecodedImage) {
        decoded.remove(key)
        decoded[key] = image
        while (decoded.size > CACHE_SIZE) decoded.remove(decoded.keys.first())
    }

    /**
     * The originals' own sizes known so far ([prefetchDimensions], or a loaded original): image blocks lay out at their
     * final size from these before the picture arrives. Snapshot state: a loading box takes the size when it comes.
     */
    private val dimensions = mutableStateMapOf<FileId, ImageDimensions>()

    /** The own size of [fileId]'s original, when known. */
    internal fun dimensionsOf(fileId: FileId): ImageDimensions? = dimensions[fileId]

    internal fun noteDimensions(fileId: FileId, width: Int, height: Int) {
        if (width > 0 && height > 0 && fileId !in dimensions) dimensions[fileId] = ImageDimensions(width, height)
    }

    /** Asks for the sizes of the images of [pageId] ([fileIds]) not known yet, so none of them grows when it loads. */
    suspend fun prefetchDimensions(pageId: PageId, fileIds: Collection<FileId>) {
        val missing = fileIds.filter { it !in dimensions }
        if (missing.isEmpty()) return
        val found = runCatching { files.dimensions(pageId, missing) }.getOrElse { failure ->
            if (failure is kotlinx.coroutines.CancellationException) throw failure
            emptyMap()
        }
        dimensions.putAll(found)
    }

    /** What a file last showed at a column width ("fileId@columnPx"): its decoded image's cache key, and whether a thumbnail. */
    private val lastShown = LinkedHashMap<String, Pair<String, Boolean>>()

    /** Notes that [fileId] showed the decoded image kept under [key] in a column [columnPx] wide. */
    internal fun noteShown(fileId: FileId, columnPx: Int, key: String, approximate: Boolean) {
        val slot = "${fileId.value}@$columnPx"
        lastShown.remove(slot)
        lastShown[slot] = key to approximate
        while (lastShown.size > LAST_SHOWN_SIZE) lastShown.remove(lastShown.keys.first())
    }

    /**
     * The picture [fileId] last showed in a column [columnPx] wide, while it is still decoded (and whether it was a
     * thumbnail): an image block coming back into the editor's list (scrolling up) starts at its final size, instead of
     * a loading box that grows a frame later and pushes the page down.
     */
    internal fun lastShown(fileId: FileId, columnPx: Int): Pair<DecodedImage, Boolean>? {
        val (key, approximate) = lastShown["${fileId.value}@$columnPx"] ?: return null
        return decoded[key]?.let { image -> image to approximate }
    }

    /** Decodes [bytes] ([info]) for drawing; null when it doesn't decode (or an SVG where the platform can't draw one). */
    internal suspend fun decode(bytes: ByteArray, info: ImageInfo, density: Density): DecodedImage? = withContext(Dispatchers.Default) {
        if (info.format == ImageFormat.Svg) {
            val painter = decodeSvg(bytes, density) ?: return@withContext null
            val (width, height) = svgSize(painter, info)
            // The painter's size is in pixels at [density]; the block treats an image's pixels as dp.
            DecodedImage.Drawing(painter, (width / density.density).toInt().coerceAtLeast(1), (height / density.density).toInt().coerceAtLeast(1))
        } else {
            decodeRaster(bytes)?.let { DecodedImage.Bitmap(it) }
        }
    }

    /**
     * After showing an original wider than needed (no variant for it yet, a file inserted before variants existed):
     * makes the variant for [displayWidthPx] and keeps it on this device, so the next view decodes less.
     */
    internal suspend fun keepVariantIfUseful(fileId: FileId, original: ImageLoad.Ready, displayWidthPx: Int) {
        if (original.variantWidth != null || original.info.format == ImageFormat.Svg || original.info.animated) return
        val wanted = ImageRules.variantWidthFor(displayWidthPx, original.info.width) ?: return
        val variant = codec.makeVariants(original.bytes, original.info, listOf(wanted)).firstOrNull() ?: return
        files.keepLocalVariant(fileId, variant)
    }

    /** "Load" on an external image: its bytes from [url] (kept for this session); null when it couldn't be loaded. */
    internal suspend fun loadExternal(url: String): Pair<ByteArray, ImageInfo>? {
        externalBytes[url]?.let { bytes -> ImageSniffer.sniff(bytes)?.let { return bytes to it } }
        val bytes = try {
            val response = httpClient.get(url)
            if (!response.status.isSuccess()) return null
            response.readRawBytes()
        } catch (failure: Exception) {
            println("Hiki: could not load $url: $failure")
            return null
        }
        if (bytes.size > MAX_EXTERNAL_BYTES) return null
        val info = ImageSniffer.sniff(bytes) ?: return null
        if (info.format == ImageFormat.Svg && ImageRules.check(bytes) !is io.hiki.core.files.ImageCheck.Ok) return null
        externalBytes[url] = bytes
        return bytes to info
    }

    /** An external image already loaded in this session. */
    internal fun loadedExternal(url: String): ByteArray? = externalBytes[url]

    /** The original of [fileId] on [pageId] (Download, Copy, export). */
    internal suspend fun original(pageId: PageId, fileId: FileId): ImageLoad = files.original(pageId, fileId)

    private companion object {
        const val CACHE_SIZE = 24
        const val LAST_SHOWN_SIZE = 256

        /** An external image larger than this isn't shown (it would be refused as an upload too, with room to spare). */
        const val MAX_EXTERNAL_BYTES = 40_000_000
    }
}
