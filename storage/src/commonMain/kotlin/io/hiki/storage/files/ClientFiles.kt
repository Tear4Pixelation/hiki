package io.hiki.storage.files

import io.hiki.core.files.FileId
import io.hiki.core.files.FileIds
import io.hiki.core.files.FileStates
import io.hiki.core.files.ImageCheck
import io.hiki.core.files.ImageInfo
import io.hiki.core.files.ImageRules
import io.hiki.core.files.ImageSniffer
import io.hiki.core.files.PendingFile
import io.hiki.core.markdown.ImageMarkdown
import io.hiki.core.model.PageId
import io.hiki.storage.SyncTransportException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * [PageFiles] over this device's [cache] and the workspace's [transport] (null: no server, e.g. before sign-in;
 * everything stays local and pending). docs/images.md §5, §11:
 *
 * - **insert** keeps the original and the UI's variants as pending and starts [uploadPending] in [scope];
 * - **uploads** run in order: the declaration (so others see "X is uploading"), the original, then its variants; a full
 *   workspace leaves them waiting ([UploadState.WorkspaceFull]), a network problem waiting, a refusal failed. The app
 *   calls [uploadPending] on its sync ticks too;
 * - **load** answers from the cache (a variant wide enough, else the original), else downloads the variant the server
 *   has for that width and caches it; offline it answers [ImageLoad.Offline], a referenced file whose bytes haven't
 *   arrived [ImageLoad.Pending].
 */
class ClientFiles(
    private val cache: ClientFileCache,
    private val transport: FileTransport?,
    private val scope: CoroutineScope,
) : PageFiles {
    private val mutableUploads = MutableStateFlow<Map<FileId, UploadState>>(emptyMap())
    override val uploads: StateFlow<Map<FileId, UploadState>> = mutableUploads.asStateFlow()
    private val uploading = Mutex()

    override fun check(bytes: ByteArray): ImageCheck = ImageRules.check(bytes)

    override suspend fun insert(pageId: PageId, original: ByteArray, info: ImageInfo, variants: List<ImageVariant>, alt: String): InsertedImage {
        val checked = ImageRules.check(original)
        require(checked is ImageCheck.Ok) { "insert only checked images ($checked)" }
        val nonce = FileIds.newNonce()
        val id = FileIds.derive(nonce, original)
        cache.putFile(id, FileIds.nonceHex(nonce), checked.info, original, ClientFileCache.PENDING, pageId)
        for (variant in variants) {
            if (variant.width in ImageRules.variantWidthsFor(checked.info)) {
                cache.putVariant(id, variant.width, variant.height, variant.format, variant.bytes, ClientFileCache.ORIGIN_UPLOAD)
            }
        }
        mutableUploads.update { it + (id to UploadState.Waiting) }
        scope.launch { uploadPending() }
        return InsertedImage(id, ImageMarkdown.of(id, alt))
    }

    /**
     * Uploads every pending file (and its variants) now; one run at a time. Returns true when nothing is left waiting.
     */
    suspend fun uploadPending(): Boolean = uploading.withLock {
        val transport = transport ?: return@withLock false
        var allDone = true
        for (file in cache.filesIn(ClientFileCache.PENDING)) {
            val pageId = file.pageId ?: continue
            val nonce = file.nonce?.let(FileIds::nonceOf) ?: continue
            setUpload(file.id, UploadState.Uploading)
            try {
                transport.declarePending(file.id, pageId, PendingFile(file.info.format.mimeType, file.info.width, file.info.height, file.byteSize))
                transport.upload(file.id, nonce, pageId, file.bytes)
                cache.setState(file.id, ClientFileCache.UPLOADED)
                for (variant in cache.variants(file.id).filter { it.origin == ClientFileCache.ORIGIN_UPLOAD }) {
                    try {
                        transport.uploadVariant(file.id, variant.width, variant.bytes)
                    } catch (refused: FileRefusedException) {
                        // A variant the server won't take is only a missing thumbnail: readers make their own.
                    }
                    cache.setVariantOrigin(file.id, variant.width, ClientFileCache.ORIGIN_UPLOADED)
                }
                mutableUploads.update { it - file.id }
            } catch (cancellation: CancellationException) {
                setUpload(file.id, UploadState.Waiting)
                throw cancellation
            } catch (full: SyncTransportException.QuotaExceeded) {
                setUpload(file.id, UploadState.WorkspaceFull)
                allDone = false
            } catch (refused: FileRefusedException) {
                cache.setState(file.id, ClientFileCache.FAILED, refused.code)
                setUpload(file.id, UploadState.Failed)
                allDone = false
            } catch (failure: SyncTransportException) {
                setUpload(file.id, UploadState.Waiting)
                allDone = false
            }
        }
        allDone
    }

    override suspend fun retryUploads() {
        for (file in cache.filesIn(ClientFileCache.FAILED)) cache.setState(file.id, ClientFileCache.PENDING)
        uploadPending()
    }

    override suspend fun discard(fileId: FileId) {
        val file = cache.file(fileId) ?: return
        if (file.state == ClientFileCache.PENDING || file.state == ClientFileCache.FAILED) cache.delete(fileId)
        mutableUploads.update { it - fileId }
    }

    override suspend fun load(pageId: PageId, fileId: FileId, displayWidthPx: Int): ImageLoad {
        val local = cache.file(fileId)
        val wanted = if (local != null) ImageRules.variantWidthFor(displayWidthPx, local.info.width) else displayWidthPx
        if (wanted != null) {
            cache.variantAtLeast(fileId, wanted)?.takeIf { local == null || it.width < local.info.width }?.let { variant ->
                cache.touch(fileId, variant.width)
                return ImageLoad.Ready(variant.bytes, ImageInfo(variant.format, variant.width, variant.height), variant.width)
            }
        }
        if (local != null) {
            cache.touch(fileId, null)
            return ImageLoad.Ready(local.bytes, local.info, null)
        }
        return download(pageId, fileId, displayWidthPx.takeIf { it > 0 })
    }

    override suspend fun original(pageId: PageId, fileId: FileId): ImageLoad {
        cache.file(fileId)?.let { local ->
            cache.touch(fileId, null)
            return ImageLoad.Ready(local.bytes, local.info, null)
        }
        return download(pageId, fileId, null)
    }

    /** Sizes the server told this session (a file's size never changes: its id is derived from its bytes). */
    private val knownDimensions = HashMap<FileId, ImageDimensions>()
    private val knownDimensionsLock = Mutex()

    override suspend fun dimensions(pageId: PageId, fileIds: Collection<FileId>): Map<FileId, ImageDimensions> {
        val wanted = fileIds.toSet()
        val found = knownDimensionsLock.withLock { wanted.mapNotNull { id -> knownDimensions[id]?.let { id to it } }.toMap() }.toMutableMap()
        found += cache.dimensions(wanted - found.keys)
        val transport = transport ?: return found
        val missing = wanted - found.keys
        if (missing.isEmpty()) return found
        val asked = coroutineScope {
            val gate = Semaphore(DIMENSION_REQUESTS)
            missing.map { id ->
                async {
                    gate.withPermit {
                        val info = try {
                            transport.info(id, pageId)
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (failure: SyncTransportException) {
                            null
                        }
                        info?.takeIf { it.width > 0 && it.height > 0 }?.let { id to ImageDimensions(it.width, it.height) }
                    }
                }
            }.awaitAll().filterNotNull().toMap()
        }
        knownDimensionsLock.withLock { knownDimensions += asked }
        return found + asked
    }

    override suspend fun keepLocalVariant(fileId: FileId, variant: ImageVariant) {
        cache.putVariant(fileId, variant.width, variant.height, variant.format, variant.bytes, ClientFileCache.ORIGIN_LOCAL)
        cache.evict()
    }

    private suspend fun download(pageId: PageId, fileId: FileId, width: Int?): ImageLoad {
        val transport = transport ?: return ImageLoad.Offline
        val answer = try {
            transport.download(fileId, pageId, width)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: SyncTransportException) {
            return ImageLoad.Offline
        }
        return when (answer) {
            Download.NotFound -> ImageLoad.NotFound
            Download.Pending -> pendingOf(transport, pageId, fileId)
            is Download.Bytes -> {
                val info = ImageSniffer.sniff(answer.bytes) ?: return ImageLoad.NotFound
                val variantWidth = answer.variantWidth
                if (variantWidth != null) {
                    cache.putVariant(fileId, variantWidth, info.height, info.format, answer.bytes, ClientFileCache.ORIGIN_SERVER)
                } else {
                    cache.putFile(fileId, null, info, answer.bytes, ClientFileCache.CACHED, pageId)
                }
                cache.evict()
                ImageLoad.Ready(answer.bytes, info, variantWidth)
            }
        }
    }

    private suspend fun pendingOf(transport: FileTransport, pageId: PageId, fileId: FileId): ImageLoad {
        val info = try {
            transport.info(fileId, pageId)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: SyncTransportException) {
            null
        }
        return ImageLoad.Pending(info?.uploaderUserId, info?.width ?: 0, info?.height ?: 0, stalled = info?.state == FileStates.STALLED)
    }

    private fun setUpload(id: FileId, state: UploadState) = mutableUploads.update { it + (id to state) }

    /** Loads the upload states of files left pending or failed by an earlier run (call once after opening). */
    suspend fun restoreUploadStates() {
        val waiting = cache.filesIn(ClientFileCache.PENDING).associate { it.id to UploadState.Waiting }
        val failed = cache.filesIn(ClientFileCache.FAILED).associate { it.id to UploadState.Failed }
        mutableUploads.value = waiting + failed
    }

    private companion object {
        /** File-info requests in flight at once when a page's image sizes are asked for. */
        const val DIMENSION_REQUESTS = 4
    }
}
