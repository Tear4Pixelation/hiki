package io.hiki.storage.files

import io.hiki.core.files.FileId
import io.hiki.core.files.FileIds
import io.hiki.core.files.ImageCheck
import io.hiki.core.files.ImageInfo
import io.hiki.core.files.ImageRules
import io.hiki.core.markdown.ImageMarkdown
import io.hiki.core.model.PageId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * TEMPORARY (docs/images-api.md §7): a [PageFiles] in memory for the image UI until the app session wires
 * [ClientFiles] per workspace. Uploads nothing; [load] answers from what was inserted, [ImageLoad.NotFound] otherwise.
 * [pendingIds] lets the UI preview the "X is uploading this image" placeholder.
 */
class InMemoryPageFiles(private val pendingIds: Map<FileId, ImageLoad.Pending> = emptyMap()) : PageFiles {
    private class Stored(val bytes: ByteArray, val info: ImageInfo, val variants: List<ImageVariant>)

    private val stored = HashMap<FileId, Stored>()
    override val uploads: StateFlow<Map<FileId, UploadState>> = MutableStateFlow(emptyMap())

    override fun check(bytes: ByteArray): ImageCheck = ImageRules.check(bytes)

    override suspend fun insert(pageId: PageId, original: ByteArray, info: ImageInfo, variants: List<ImageVariant>, alt: String): InsertedImage {
        val id = FileIds.derive(FileIds.newNonce(), original)
        stored[id] = Stored(original, info, variants)
        return InsertedImage(id, ImageMarkdown.of(id, alt))
    }

    override suspend fun load(pageId: PageId, fileId: FileId, displayWidthPx: Int): ImageLoad {
        pendingIds[fileId]?.let { return it }
        val file = stored[fileId] ?: return ImageLoad.NotFound
        val width = ImageRules.variantWidthFor(displayWidthPx, file.info.width)
        val variant = width?.let { wanted -> file.variants.filter { it.width >= wanted }.minByOrNull { it.width } }
        return if (variant != null) {
            ImageLoad.Ready(variant.bytes, ImageInfo(variant.format, variant.width, variant.height), variant.width)
        } else {
            ImageLoad.Ready(file.bytes, file.info, null)
        }
    }

    override suspend fun original(pageId: PageId, fileId: FileId): ImageLoad =
        stored[fileId]?.let { ImageLoad.Ready(it.bytes, it.info, null) } ?: ImageLoad.NotFound

    override suspend fun dimensions(pageId: PageId, fileIds: Collection<FileId>): Map<FileId, ImageDimensions> =
        fileIds.mapNotNull { id ->
            stored[id]?.let { file -> id to ImageDimensions(file.info.width, file.info.height) }
                ?: pendingIds[id]?.takeIf { it.width > 0 && it.height > 0 }?.let { pending -> id to ImageDimensions(pending.width, pending.height) }
        }.toMap()

    override suspend fun keepLocalVariant(fileId: FileId, variant: ImageVariant) {
        val file = stored[fileId] ?: return
        stored[fileId] = Stored(file.bytes, file.info, file.variants + variant)
    }

    override suspend fun retryUploads() = Unit

    override suspend fun discard(fileId: FileId) {
        stored.remove(fileId)
    }
}
