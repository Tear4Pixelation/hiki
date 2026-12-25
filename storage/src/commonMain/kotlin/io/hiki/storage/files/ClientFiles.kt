package io.hiki.storage.files

import io.hiki.core.files.FileCheck
import io.hiki.core.files.FileEntry
import io.hiki.core.files.FileErrors
import io.hiki.core.files.FileId
import io.hiki.core.files.FileIds
import io.hiki.core.files.FileInfo
import io.hiki.core.files.FileNames
import io.hiki.core.files.FileNamesRequest
import io.hiki.core.files.FileRules
import io.hiki.core.files.FileStates
import io.hiki.core.files.ImageCheck
import io.hiki.core.files.ImageInfo
import io.hiki.core.files.ImageRules
import io.hiki.core.files.ImageSniffer
import io.hiki.core.files.PendingFile
import io.hiki.core.markdown.ImageMarkdown
import io.hiki.core.model.PageId
import io.hiki.core.sync.SyncErrors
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
 *
 * It is the workspace's [WorkspaceFiles] too (docs/files.md §8): files of any type go through the same queue with their
 * names, those uploaded on Files without a page. What the server says of the files shown is [known] and kept in the
 * [cache]; a file it reports deleted loses its bytes here.
 */
class ClientFiles(
    private val cache: ClientFileCache,
    private val transport: FileTransport?,
    private val scope: CoroutineScope,
) : PageFiles, WorkspaceFiles {
    private val mutableUploads = MutableStateFlow<Map<FileId, UploadState>>(emptyMap())
    override val uploads: StateFlow<Map<FileId, UploadState>> = mutableUploads.asStateFlow()
    private val uploading = Mutex()

    private val mutableKnown = MutableStateFlow<Map<FileId, FileInfo>>(emptyMap())
    override val known: StateFlow<Map<FileId, FileInfo>> = mutableKnown.asStateFlow()
    private val mutableList = MutableStateFlow<FileListing?>(null)
    override val list: StateFlow<FileListing?> = mutableList.asStateFlow()

    /** Files deleted here while their upload was running: the server's copy goes when it is done. */
    private val deletedWhileUploading = MutableStateFlow<Set<FileId>>(emptySet())

    init {
        scope.launch {
            try {
                val stored = cache.knownFiles().associateBy { FileId(it.id) }
                mutableKnown.update { stored + it }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (closed: Exception) {
                // The store closed first (the session ending).
            }
        }
    }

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
        for (fileId in cache.idsIn(ClientFileCache.PENDING)) {
            // One at a time: each can be 20 MB. Null: dropped meanwhile.
            val file = cache.file(fileId) ?: continue
            val nonce = file.nonce?.let(FileIds::nonceOf) ?: continue
            setUpload(file.id, UploadState.Uploading)
            try {
                // Only a page has others waiting for the file.
                if (file.pageId != null) {
                    val mimeType = file.image?.format?.mimeType ?: OTHER_MIME_TYPE
                    transport.declarePending(file.id, file.pageId, PendingFile(mimeType, file.image?.width ?: 0, file.image?.height ?: 0, file.byteSize))
                }
                val stored = transport.upload(file.id, nonce, file.pageId, file.bytes, file.name.ifEmpty { null })
                finishUpload(transport, file, stored)
                mutableUploads.update { it - file.id }
            } catch (cancellation: CancellationException) {
                setUpload(file.id, UploadState.Waiting)
                throw cancellation
            } catch (full: SyncTransportException.QuotaExceeded) {
                setUnfinished(file.id, UploadState.WorkspaceFull)
                allDone = false
            } catch (refused: FileRefusedException) {
                if (refused.code == FileErrors.FILE_DELETED) {
                    // Uploaded before, and deleted by someone since.
                    forgetDeleted(listOf(file.id))
                } else {
                    cache.setState(file.id, ClientFileCache.FAILED, refused.code)
                    setUnfinished(file.id, UploadState.Failed)
                    allDone = false
                }
            } catch (failure: SyncTransportException) {
                setUnfinished(file.id, UploadState.Waiting)
                allDone = false
            }
            deletedWhileUploading.update { it - file.id }
        }
        allDone
    }

    /** The server has [file]'s bytes, as [stored]: its variants follow, and what was done to it here while it uploaded. */
    private suspend fun finishUpload(transport: FileTransport, file: CachedFile, stored: FileInfo) {
        if (file.id in deletedWhileUploading.value) {
            try {
                transport.delete(file.id)
            } catch (refused: FileRefusedException) {
                // Gone already.
            } catch (failure: SyncTransportException) {
                // It stays on the server, on no page: Files lists it.
            }
            return
        }
        cache.setState(file.id, ClientFileCache.UPLOADED)
        for (variant in cache.variants(file.id).filter { it.origin == ClientFileCache.ORIGIN_UPLOAD }) {
            try {
                transport.uploadVariant(file.id, variant.width, variant.bytes)
            } catch (refused: FileRefusedException) {
                // A variant the server won't take is only a missing thumbnail: readers make their own.
            }
            cache.setVariantOrigin(file.id, variant.width, ClientFileCache.ORIGIN_UPLOADED)
        }
        if (file.name.isEmpty()) return
        val nameNow = mutableKnown.value[file.id]?.name ?: file.name
        remember(listOf(stored.copy(name = stored.name.ifEmpty { file.name })))
        if (nameNow != file.name) rename(file.id, nameNow)
    }

    override suspend fun retryUploads() {
        for (fileId in cache.idsIn(ClientFileCache.FAILED)) cache.setState(fileId, ClientFileCache.PENDING)
        uploadPending()
    }

    override suspend fun discard(fileId: FileId) {
        if (isUnfinished(fileId)) cache.delete(fileId)
        mutableUploads.update { it - fileId }
    }

    /** True for a file of this device the server doesn't have yet. */
    private suspend fun isUnfinished(fileId: FileId): Boolean = cache.stateOf(fileId).let { it == ClientFileCache.PENDING || it == ClientFileCache.FAILED }

    // ---- Files of any type (WorkspaceFiles) ----

    override suspend fun add(pageId: PageId?, name: String, bytes: ByteArray): AddedFile {
        val checked = FileRules.check(bytes)
        require(checked is FileCheck.Ok) { "add only checked files ($checked)" }
        val cleanName = FileNames.clean(name) ?: FileNames.FALLBACK
        val nonce = FileIds.newNonce()
        val id = FileIds.derive(nonce, bytes)
        cache.putFile(id, FileIds.nonceHex(nonce), checked.image, bytes, ClientFileCache.PENDING, pageId, cleanName)
        setUpload(id, UploadState.Waiting)
        remember(
            listOf(
                FileInfo(
                    id.value, FileStates.PENDING, checked.image?.format?.mimeType ?: OTHER_MIME_TYPE,
                    checked.image?.width ?: 0, checked.image?.height ?: 0, bytes.size.toLong(), name = cleanName,
                ),
            ),
        )
        scope.launch { uploadPending() }
        return AddedFile(id, cleanName)
    }

    override suspend fun refresh(pageId: PageId, fileIds: Collection<FileId>) {
        val transport = transport ?: return
        for (asked in fileIds.toSet().chunked(FileNamesRequest.MAX_IDS)) {
            val infos = try {
                transport.names(pageId, asked)
            } catch (linkSession: SyncTransportException.Unauthorized) {
                // A link session may only ask file by file; a session that really ended gets nothing there either.
                infosOneByOne(transport, pageId, asked)
            } catch (failure: SyncTransportException) {
                return
            } catch (refused: FileRefusedException) {
                return
            }
            remember(infos.mapNotNull(::withoutLoss))
            forgetDeleted(infos.filter { it.state == FileStates.DELETED }.map { FileId(it.id) })
        }
    }

    /** [info] with the name this device knows when it has none; null when it is from before an upload that finished. */
    private fun withoutLoss(info: FileInfo): FileInfo? {
        val before = mutableKnown.value[FileId(info.id)] ?: return info
        val isPending = info.state == FileStates.PENDING || info.state == FileStates.STALLED
        if (isPending && before.state == FileStates.READY) return null
        return info.copy(name = info.name.ifEmpty { before.name }, byteSize = if (info.byteSize == 0L) before.byteSize else info.byteSize)
    }

    private suspend fun infosOneByOne(transport: FileTransport, pageId: PageId, fileIds: Collection<FileId>): List<FileInfo> = coroutineScope {
        val gate = Semaphore(INFO_REQUESTS)
        fileIds.map { fileId -> async { gate.withPermit { infoOrNull(transport, pageId, fileId) } } }.awaitAll().filterNotNull()
    }

    /** What the server says of [fileId] on [pageId]; null when it says nothing or can't be reached. */
    private suspend fun infoOrNull(transport: FileTransport, pageId: PageId, fileId: FileId): FileInfo? = try {
        transport.info(fileId, pageId)
    } catch (failure: SyncTransportException) {
        null
    }

    override suspend fun reload(): FileResult<FileListing> {
        // Kept here before asking: an upload that finishes meanwhile isn't missing from the answer.
        val keptBefore = cache.idsIn(ClientFileCache.CACHED) + cache.idsIn(ClientFileCache.UPLOADED)
        return answer { transport ->
            val answer = transport.list()
            val listing = FileListing(answer.files, answer.mayUpload)
            mutableList.value = listing
            // Names of chips seen before are news for them too.
            remember(answer.files.mapNotNull { entry -> mutableKnown.value[FileId(entry.id)]?.updatedFrom(entry) })
            // The list has every file this person may see: what isn't in it was deleted, or is hidden now.
            val listed = answer.files.mapTo(HashSet()) { it.id }
            keptBefore.filterNot { it.value in listed }.forEach { cache.delete(it) }
            listing
        }
    }

    override suspend fun bytes(pageId: PageId?, fileId: FileId): FileResult<ByteArray> {
        if (mutableKnown.value[fileId]?.state == FileStates.DELETED) return FileResult.Deleted
        cache.file(fileId)?.let { local ->
            cache.touch(fileId, null)
            return FileResult.Ok(local.bytes)
        }
        val answer = answer { transport ->
            val onPage = transport.download(fileId, pageId, null)
            // The chip may be in a block the server doesn't have yet: the person's own right to the file decides then.
            if (onPage == Download.NotFound && pageId != null) transport.download(fileId, null, null) else onPage
        }
        return when (answer) {
            is FileResult.Ok -> when (val download = answer.value) {
                is Download.Bytes -> {
                    cache.putFile(fileId, null, imageOf(download.bytes), download.bytes, ClientFileCache.CACHED, pageId)
                    cache.evict()
                    FileResult.Ok(download.bytes)
                }
                Download.Deleted -> {
                    forgetDeleted(listOf(fileId))
                    FileResult.Deleted
                }
                Download.Pending, Download.NotFound -> FileResult.NotFound
            }
            is FileResult.Failed -> answer
            FileResult.Deleted -> FileResult.Deleted
            FileResult.NotAllowed -> FileResult.NotAllowed
            FileResult.NotFound -> FileResult.NotFound
            FileResult.Offline -> FileResult.Offline
        }
    }

    override suspend fun rename(fileId: FileId, name: String): FileResult<FileEntry> {
        val cleanName = FileNames.clean(name) ?: return FileResult.Failed(FileErrors.FILE_NAME_INVALID)
        val known = mutableKnown.value[fileId]
        if (known != null && isUnfinished(fileId)) {
            cache.setName(fileId, cleanName)
            remember(listOf(known.copy(name = cleanName)))
            return FileResult.Ok(FileEntry(fileId.value, cleanName, known.byteSize, known.mimeType, uploadedAt = 0, mayRename = true, mayDelete = true))
        }
        return changed(fileId, answer { transport -> transport.rename(fileId, cleanName) })
    }

    override suspend fun keep(fileId: FileId): FileResult<FileEntry> = changed(fileId, answer { transport -> transport.keep(fileId) })

    override suspend fun delete(fileId: FileId): FileResult<Unit> {
        if (isUnfinished(fileId)) {
            if (mutableUploads.value[fileId] == UploadState.Uploading) deletedWhileUploading.update { it + fileId }
            forgetDeleted(listOf(fileId))
            return FileResult.Ok(Unit)
        }
        val result = answer { transport -> transport.delete(fileId) }
        if (result != FileResult.Deleted && result !is FileResult.Ok) return result
        forgetDeleted(listOf(fileId))
        return FileResult.Ok(Unit)
    }

    /** Puts a changed entry into the list and the names, and gives [result] back; a deleted file is forgotten. */
    private suspend fun changed(fileId: FileId, result: FileResult<FileEntry>): FileResult<FileEntry> {
        if (result == FileResult.Deleted) forgetDeleted(listOf(fileId))
        if (result !is FileResult.Ok) return result
        val entry = result.value
        mutableList.update { current -> current?.copy(files = current.files.map { if (it.id == entry.id) entry else it }) }
        remember(listOf((mutableKnown.value[fileId] ?: FileInfo(entry.id)).updatedFrom(entry)))
        return result
    }

    private fun FileInfo.updatedFrom(entry: FileEntry): FileInfo =
        copy(state = FileStates.READY, mimeType = entry.mimeType, byteSize = entry.byteSize, uploaderUserId = entry.uploaderUserId, name = entry.name)

    /** Keeps what is known of files, here and on the device; writes only what is new. */
    private suspend fun remember(infos: List<FileInfo>) {
        val news = infos.filter { mutableKnown.value[FileId(it.id)] != it }
        if (news.isEmpty()) return
        mutableKnown.update { current -> current + news.associateBy { FileId(it.id) } }
        cache.putKnown(news)
    }

    /** Files someone deleted: their bytes leave this device, the list and the uploads; their chips read "Deleted". */
    private suspend fun forgetDeleted(fileIds: List<FileId>) {
        if (fileIds.isEmpty()) return
        fileIds.forEach { cache.delete(it) }
        remember(fileIds.map { fileId -> (mutableKnown.value[fileId] ?: FileInfo(fileId.value)).copy(state = FileStates.DELETED) })
        val gone = fileIds.mapTo(HashSet()) { it.value }
        mutableList.update { current -> current?.copy(files = current.files.filterNot { it.id in gone }) }
        mutableUploads.update { it - fileIds.toSet() }
    }

    /** [request]'s answer, or why there is none. */
    private suspend fun <Value> answer(request: suspend (FileTransport) -> Value): FileResult<Value> {
        val transport = transport ?: return FileResult.Offline
        return try {
            FileResult.Ok(request(transport))
        } catch (refused: FileRefusedException) {
            when (refused.code) {
                FileErrors.FILE_FORBIDDEN -> FileResult.NotAllowed
                FileErrors.FILE_DELETED -> FileResult.Deleted
                SyncErrors.NOT_FOUND -> FileResult.NotFound
                else -> FileResult.Failed(refused.code)
            }
        } catch (unexpected: SyncTransportException.Protocol) {
            FileResult.Failed(unexpected.message ?: "protocol")
        } catch (failure: SyncTransportException) {
            FileResult.Offline
        }
    }

    // ---- Pictures (PageFiles) ----

    /** What [bytes] are as a picture pages draw, or null (another type, an unsafe SVG, too large). */
    private fun imageOf(bytes: ByteArray): ImageInfo? = (ImageRules.check(bytes) as? ImageCheck.Ok)?.info

    override suspend fun load(pageId: PageId, fileId: FileId, displayWidthPx: Int): ImageLoad {
        val local = cache.file(fileId)
        val localImage = local?.image
        if (local != null && localImage == null) return ImageLoad.NotFound
        val wanted = if (localImage != null) ImageRules.variantWidthFor(displayWidthPx, localImage.width) else displayWidthPx
        if (wanted != null) {
            cache.variantAtLeast(fileId, wanted)?.takeIf { localImage == null || it.width < localImage.width }?.let { variant ->
                cache.touch(fileId, variant.width)
                return ImageLoad.Ready(variant.bytes, ImageInfo(variant.format, variant.width, variant.height), variant.width)
            }
        }
        if (local != null && localImage != null) {
            cache.touch(fileId, null)
            return ImageLoad.Ready(local.bytes, localImage, null)
        }
        return download(pageId, fileId, displayWidthPx.takeIf { it > 0 })
    }

    override suspend fun original(pageId: PageId, fileId: FileId): ImageLoad {
        cache.file(fileId)?.let { local ->
            val image = local.image ?: return ImageLoad.NotFound
            cache.touch(fileId, null)
            return ImageLoad.Ready(local.bytes, image, null)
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
            val gate = Semaphore(INFO_REQUESTS)
            missing.map { id ->
                async {
                    val info = gate.withPermit { infoOrNull(transport, pageId, id) }
                    info?.takeIf { it.width > 0 && it.height > 0 }?.let { id to ImageDimensions(it.width, it.height) }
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
            Download.Deleted -> {
                forgetDeleted(listOf(fileId))
                ImageLoad.NotFound
            }
            Download.Pending -> pendingOf(transport, pageId, fileId)
            is Download.Bytes -> {
                val variantWidth = answer.variantWidth
                val info = if (variantWidth != null) ImageSniffer.sniff(answer.bytes) else imageOf(answer.bytes)
                if (variantWidth != null && info != null) {
                    cache.putVariant(fileId, variantWidth, info.height, info.format, answer.bytes, ClientFileCache.ORIGIN_SERVER)
                } else if (variantWidth == null) {
                    cache.putFile(fileId, null, info, answer.bytes, ClientFileCache.CACHED, pageId)
                }
                cache.evict()
                if (info == null) ImageLoad.NotFound else ImageLoad.Ready(answer.bytes, info, variantWidth)
            }
        }
    }

    private suspend fun pendingOf(transport: FileTransport, pageId: PageId, fileId: FileId): ImageLoad {
        val info = infoOrNull(transport, pageId, fileId)
        return ImageLoad.Pending(info?.uploaderUserId, info?.width ?: 0, info?.height ?: 0, stalled = info?.state == FileStates.STALLED)
    }

    /** [state] of an upload that didn't go through, unless the file was dropped meanwhile. */
    private suspend fun setUnfinished(id: FileId, state: UploadState) {
        if (cache.stateOf(id) != null) setUpload(id, state) else mutableUploads.update { it - id }
    }

    private fun setUpload(id: FileId, state: UploadState) = mutableUploads.update { it + (id to state) }

    /** Loads the upload states of files left pending or failed by an earlier run (call once after opening). */
    suspend fun restoreUploadStates() {
        val waiting = cache.idsIn(ClientFileCache.PENDING).associate { it to UploadState.Waiting }
        val failed = cache.idsIn(ClientFileCache.FAILED).associate { it to UploadState.Failed }
        mutableUploads.value = waiting + failed
    }

    private companion object {
        /** File-info requests in flight at once when a page's image sizes (or a link session's names) are asked for. */
        const val INFO_REQUESTS = 4

        /** The type of a file pages don't draw. */
        const val OTHER_MIME_TYPE = "application/octet-stream"
    }
}
