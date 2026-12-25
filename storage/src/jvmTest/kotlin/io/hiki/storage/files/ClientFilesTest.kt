package io.hiki.storage.files

import io.hiki.core.files.FileEntry
import io.hiki.core.files.FileErrors
import io.hiki.core.files.FileId
import io.hiki.core.files.FileIds
import io.hiki.core.files.FileInfo
import io.hiki.core.files.FileList
import io.hiki.core.files.FileStates
import io.hiki.core.files.ImageFormat
import io.hiki.core.files.ImageInfo
import io.hiki.core.files.ImageSniffer
import io.hiki.core.files.PendingFile
import io.hiki.core.markdown.ImageMarkdown
import io.hiki.core.markdown.ImageTarget
import io.hiki.core.model.PageId
import io.hiki.storage.SyncTransportException
import io.hiki.storage.newTestDirectory
import io.hiki.storage.openTestStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The client's side of images (docs/images.md §5, §11): offline inserts, ordered uploads, the cache, eviction. */
class ClientFilesTest {
    private val pageId = PageId.generate()

    private fun png(width: Int, height: Int, seed: Int = 1): ByteArray {
        val picture = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        for (x in 0 until width) for (y in 0 until height) picture.setRGB(x, y, (x * 31 + y * 17 + seed * 7919) and 0xFFFFFF)
        return ByteArrayOutputStream().also { ImageIO.write(picture, "png", it) }.toByteArray()
    }

    /** A server in memory: what was uploaded, in which order, and its answers. */
    private class FakeTransport : FileTransport {
        val calls = ArrayList<String>()
        val files = HashMap<FileId, ByteArray>()
        val variants = HashMap<Pair<FileId, Int>, ByteArray>()
        var online = true
        var full = false
        var refuse: String? = null
        var pending = HashSet<FileId>()

        private fun reachable() {
            if (!online) throw SyncTransportException.Network("offline")
        }

        override suspend fun upload(id: FileId, nonce: ByteArray, pageId: PageId?, bytes: ByteArray, name: String?): FileInfo {
            reachable()
            if (full) throw SyncTransportException.QuotaExceeded()
            refuse?.let { throw FileRefusedException(it) }
            if (id in deleted) throw FileRefusedException(FileErrors.FILE_DELETED)
            duringUpload(id)
            check(FileIds.matches(id, nonce, bytes))
            calls += "upload ${id.value}"
            files[id] = bytes
            uploadedTo[id] = pageId
            names[id] = name.orEmpty()
            return describe(id)
        }

        override suspend fun declarePending(id: FileId, pageId: PageId, pending: PendingFile) {
            reachable()
            if (full) throw SyncTransportException.QuotaExceeded()
            calls += "pending ${id.value} ${pending.width}x${pending.height}"
        }

        override suspend fun uploadVariant(id: FileId, width: Int, bytes: ByteArray): Boolean {
            reachable()
            calls += "variant ${id.value} $width"
            variants[id to width] = bytes
            return true
        }

        override suspend fun download(id: FileId, pageId: PageId?, width: Int?): Download {
            reachable()
            calls += "download ${id.value} $width"
            if (id in deleted) return Download.Deleted
            if (id in filesOnly && pageId != null) return Download.NotFound
            if (id in pending) return Download.Pending
            if (width != null) {
                variants.entries.filter { it.key.first == id && it.key.second >= width }.minByOrNull { it.key.second }?.let { return Download.Bytes(it.value, it.key.second) }
            }
            return files[id]?.let { Download.Bytes(it, null) } ?: Download.NotFound
        }

        /** Ready files' sizes as the server describes them. */
        val sizes = HashMap<FileId, Pair<Int, Int>>()

        override suspend fun info(id: FileId, pageId: PageId?): FileInfo? {
            reachable()
            calls += "info ${id.value}"
            if (id in pending) return FileInfo(id.value, state = FileStates.STALLED, width = 800, height = 600, uploaderUserId = "someone")
            sizes[id]?.let { (width, height) -> return FileInfo(id.value, width = width, height = height) }
            return if (id in names) describe(id) else null
        }

        val names = HashMap<FileId, String>()
        val uploadedTo = HashMap<FileId, PageId?>()
        val deleted = HashSet<FileId>()

        /** Readable without a page only. */
        val filesOnly = HashSet<FileId>()
        var isLinkSession = false
        var forbidden = false
        var duringUpload: suspend (FileId) -> Unit = {}

        private fun describe(id: FileId) = FileInfo(
            id.value, if (id in deleted) FileStates.DELETED else FileStates.READY, "application/octet-stream",
            byteSize = files[id]?.size?.toLong() ?: 0, name = names[id].orEmpty(),
        )

        private fun entry(id: FileId) = FileEntry(id.value, names[id].orEmpty(), files.getValue(id).size.toLong(), "application/octet-stream", uploadedAt = 1)

        override suspend fun list(): FileList {
            reachable()
            return FileList(files.keys.filter { it !in deleted }.map(::entry), mayUpload = true)
        }

        override suspend fun names(pageId: PageId, ids: Collection<FileId>): List<FileInfo> {
            reachable()
            if (isLinkSession) throw SyncTransportException.Unauthorized()
            calls += "names ${ids.size}"
            return ids.filter { it in names }.map(::describe)
        }

        private fun changeable(id: FileId) {
            reachable()
            if (id !in names) throw FileRefusedException("notFound")
            if (id in deleted) throw FileRefusedException(FileErrors.FILE_DELETED)
            if (forbidden) throw FileRefusedException(FileErrors.FILE_FORBIDDEN)
        }

        override suspend fun rename(id: FileId, name: String): FileEntry {
            changeable(id)
            names[id] = name
            return entry(id)
        }

        override suspend fun keep(id: FileId): FileEntry {
            changeable(id)
            return entry(id)
        }

        override suspend fun delete(id: FileId) {
            changeable(id)
            deleted += id
        }
    }

    private fun withFiles(transport: FakeTransport?, body: suspend (ClientFiles, ClientFileCache) -> Unit) = runBlocking {
        val store = openTestStore(newTestDirectory())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            body(ClientFiles(store.files, transport, scope), store.files)
        } finally {
            scope.cancel()
            store.close()
        }
    }

    @Test
    fun anOfflineInsertWaitsThenUploadsTheDeclarationTheOriginalAndItsVariantsInOrder() {
        val transport = FakeTransport().apply { online = false }
        withFiles(transport) { files, cache ->
            val original = png(800, 400)
            val info = ImageSniffer.sniff(original)!!
            val variant = ImageVariant(320, 160, ImageFormat.Png, png(320, 160, seed = 2))
            val inserted = files.insert(pageId, original, info, listOf(variant), alt = "A chart")
            assertEquals(ImageTarget.File(inserted.fileId), ImageMarkdown.parse(inserted.markdown)!!.target)
            assertEquals("A chart", ImageMarkdown.parse(inserted.markdown)!!.alt)
            assertEquals(false, files.uploadPending(), "offline: still waiting")
            assertEquals(UploadState.Waiting, files.uploads.value[inserted.fileId])
            assertEquals(ClientFileCache.PENDING, cache.file(inserted.fileId)!!.state)
            // Shown from the cache while offline: the variant for a small width, the original for a large one.
            val small = assertIs<ImageLoad.Ready>(files.load(pageId, inserted.fileId, 300))
            assertEquals(320, small.variantWidth)
            assertNull(assertIs<ImageLoad.Ready>(files.load(pageId, inserted.fileId, 700)).variantWidth)

            transport.online = true
            assertTrue(files.uploadPending())
            val id = inserted.fileId.value
            assertEquals(listOf("pending $id 800x400", "upload $id", "variant $id 320"), transport.calls)
            assertNull(files.uploads.value[inserted.fileId])
            assertEquals(ClientFileCache.UPLOADED, cache.file(inserted.fileId)!!.state)
            assertTrue(files.uploadPending(), "nothing left")
            assertEquals(3, transport.calls.size)
        }
    }

    @Test
    fun aFullWorkspaceKeepsUploadsWaitingAndARefusalFailsThem() {
        val transport = FakeTransport().apply { full = true }
        withFiles(transport) { files, cache ->
            val original = png(64, 64)
            val inserted = files.insert(pageId, original, ImageSniffer.sniff(original)!!, emptyList())
            files.uploadPending()
            assertEquals(UploadState.WorkspaceFull, files.uploads.value[inserted.fileId])
            transport.full = false
            transport.refuse = FileErrors.FILE_UNSAFE_SVG
            files.uploadPending()
            assertEquals(UploadState.Failed, files.uploads.value[inserted.fileId])
            assertEquals(ClientFileCache.FAILED, cache.file(inserted.fileId)!!.state)
            transport.refuse = null
            files.retryUploads()
            assertNull(files.uploads.value[inserted.fileId])
            assertContentEquals(original, transport.files[inserted.fileId])
        }
    }

    @Test
    fun dimensionsComeFromTheCacheElseTheServerOnceAndUnknownOnesAreLeftOut() {
        val transport = FakeTransport().apply { online = false }
        withFiles(transport) { files, _ ->
            val original = png(640, 480)
            val local = files.insert(pageId, original, ImageSniffer.sniff(original)!!, emptyList()).fileId
            val remote = FileIds.derive(FileIds.newNonce(), png(32, 32, seed = 5))
            val unknown = FileIds.derive(FileIds.newNonce(), png(32, 32, seed = 6))
            transport.sizes[remote] = 1600 to 900
            assertEquals(mapOf(local to ImageDimensions(640, 480)), files.dimensions(pageId, listOf(local, remote)), "offline: only the cached original")

            transport.online = true
            transport.calls.clear()
            val answer = files.dimensions(pageId, listOf(local, remote, unknown))
            assertEquals(mapOf(local to ImageDimensions(640, 480), remote to ImageDimensions(1600, 900)), answer)
            assertEquals(setOf("info ${remote.value}", "info ${unknown.value}"), transport.calls.toSet(), "the cached original asks nothing")

            transport.calls.clear()
            assertEquals(ImageDimensions(1600, 900), files.dimensions(pageId, listOf(remote))[remote])
            assertEquals(emptyList(), transport.calls, "a size the server told is remembered")
        }
    }

    @Test
    fun downloadsAreCachedAndPendingFilesTellWhoIsUploading() {
        val transport = FakeTransport()
        withFiles(transport) { files, cache ->
            val original = png(1000, 500)
            val nonce = FileIds.newNonce()
            val id = FileIds.derive(nonce, original)
            transport.files[id] = original
            transport.variants[id to 640] = png(640, 320, seed = 3)
            val variant = assertIs<ImageLoad.Ready>(files.load(pageId, id, 500))
            assertEquals(640, variant.variantWidth)
            assertEquals(640, variant.info.width)
            transport.online = false
            assertEquals(640, assertIs<ImageLoad.Ready>(files.load(pageId, id, 500)).variantWidth, "cached")
            assertEquals(ImageLoad.Offline, files.load(pageId, id, 900), "nothing wide enough cached")
            transport.online = true
            assertContentEquals(original, assertIs<ImageLoad.Ready>(files.original(pageId, id)).bytes)
            assertEquals(ClientFileCache.CACHED, cache.file(id)!!.state)

            val missing = FileIds.derive(FileIds.newNonce(), original)
            assertEquals(ImageLoad.NotFound, files.load(pageId, missing, 100))
            transport.pending += missing
            assertEquals(ImageLoad.Pending("someone", 800, 600, stalled = true), files.load(pageId, missing, 100))
        }
    }

    /** A21: after a removal, cached files no remaining block names leave the device; own unconfirmed uploads stay. */
    @Test
    fun aPurgeRemovesCachedFilesNoBlockNamesAndKeepsOwnUploads() = runBlocking {
        val store = openTestStore(newTestDirectory())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val files = ClientFiles(store.files, null, scope)
            val own = png(40, 40, seed = 6)
            val inserted = files.insert(pageId, own, ImageSniffer.sniff(own)!!, emptyList())
            val downloaded = png(50, 50, seed = 7)
            val downloadedId = FileIds.derive(FileIds.newNonce(), downloaded)
            store.files.putFile(downloadedId, null, ImageSniffer.sniff(downloaded)!!, downloaded, ClientFileCache.CACHED, pageId)
            store.files.putVariant(downloadedId, 320, 320, ImageFormat.Png, png(32, 32), ClientFileCache.ORIGIN_SERVER)
            store.read { executor -> io.hiki.storage.PurgeSql.purgeUnreferencedFiles(executor) }
            assertNull(store.files.file(downloadedId))
            assertTrue(store.files.variants(downloadedId).isEmpty())
            assertEquals(ClientFileCache.PENDING, store.files.file(inserted.fileId)!!.state)
        } finally {
            scope.cancel()
            store.close()
        }
    }

    @Test
    fun evictionKeepsPendingUploadsAndDropsTheLeastRecentlyUsed() {
        withFiles(null) { files, cache ->
            val pendingBytes = png(200, 200, seed = 4)
            val inserted = files.insert(pageId, pendingBytes, ImageSniffer.sniff(pendingBytes)!!, emptyList())
            val old = png(300, 300, seed = 5)
            val oldId = FileIds.derive(FileIds.newNonce(), old)
            cache.putFile(oldId, null, ImageSniffer.sniff(old)!!, old, ClientFileCache.CACHED, pageId)
            cache.budgetBytes = 0
            // Used just now: kept for a minute.
            assertEquals(0, cache.evict())
            assertTrue(cache.evictableBytes() > 0)
            assertEquals(ImageLoad.Offline, files.load(pageId, FileIds.derive(FileIds.newNonce(), old), 10), "no server, nothing cached")
            assertEquals(ClientFileCache.PENDING, cache.file(inserted.fileId)!!.state)
            assertEquals(ImageInfo(ImageFormat.Png, 300, 300), cache.file(oldId)!!.image)
        }
    }

    // ---- Files of any type (docs/files.md §8) ----

    private val report = "%PDF-1.7 a report".encodeToByteArray()

    @Test
    fun aFileAddedOfflineIsKnownAtOnceAndUploadsToItsPageOrToFilesWithItsName() {
        val transport = FakeTransport().apply { online = false }
        withFiles(transport) { files, cache ->
            val onPage = files.add(pageId, " Report.pdf ", report)
            val onFiles = files.add(null, "Notes.txt", "notes".encodeToByteArray())
            assertEquals("Report.pdf", onPage.name)
            val known = files.known.value.getValue(onPage.fileId)
            assertEquals(listOf("Report.pdf", FileStates.PENDING, "${report.size}"), listOf(known.name, known.state, "${known.byteSize}"))
            assertEquals(false, files.uploadPending())
            assertEquals(UploadState.Waiting, files.uploads.value[onFiles.fileId])
            assertContentEquals(report, assertIs<FileResult.Ok<ByteArray>>(files.bytes(pageId, onPage.fileId)).value, "opened from the device")
            assertEquals(FileResult.Offline, files.reload())

            transport.online = true
            assertTrue(files.uploadPending())
            assertEquals(pageId, transport.uploadedTo.getValue(onPage.fileId))
            assertNull(transport.uploadedTo.getValue(onFiles.fileId))
            assertEquals("Notes.txt", transport.names[onFiles.fileId])
            assertEquals(1, transport.calls.count { it.startsWith("pending") }, "only a page has others waiting")
            assertEquals(FileStates.READY, files.known.value.getValue(onFiles.fileId).state)
            assertTrue(files.uploads.value.isEmpty())
            assertEquals(ClientFileCache.UPLOADED, cache.stateOf(onFiles.fileId))
        }
    }

    @Test
    fun aFullWorkspaceKeepsAFileForFilesWaitingAndADeletedIdIsDropped() {
        val transport = FakeTransport().apply { full = true }
        withFiles(transport) { files, cache ->
            val fileId = files.add(null, "Report.pdf", report).fileId
            files.uploadPending()
            assertEquals(UploadState.WorkspaceFull, files.uploads.value[fileId])
            transport.full = false
            transport.deleted += fileId
            assertTrue(files.uploadPending())
            assertNull(files.uploads.value[fileId])
            assertNull(cache.file(fileId))
            assertEquals(FileStates.DELETED, files.known.value.getValue(fileId).state)
        }
    }

    @Test
    fun aFileDeletedOrRenamedWhileItUploadsIsDeletedOrRenamedOnTheServerToo() {
        val transport = FakeTransport().apply { online = false }
        withFiles(transport) { files, cache ->
            val dropped = files.add(null, "Dropped.txt", "dropped".encodeToByteArray()).fileId
            val renamed = files.add(null, "Draft.pdf", report).fileId
            files.uploadPending()
            transport.duringUpload = { id -> if (id == dropped) files.delete(id) else files.rename(id, "Final.pdf") }
            transport.online = true
            files.uploadPending()
            assertTrue(dropped in transport.deleted)
            assertNull(cache.file(dropped))
            assertEquals(FileStates.DELETED, files.known.value.getValue(dropped).state)
            assertEquals("Final.pdf", transport.names[renamed])
            assertEquals("Final.pdf", files.known.value.getValue(renamed).name)
            assertTrue(files.uploads.value.isEmpty())
        }
    }

    @Test
    fun namesComeFromTheServerAndADeletedFileLeavesTheDevice() {
        val transport = FakeTransport()
        withFiles(transport) { files, cache ->
            val fileId = files.add(pageId, "Report.pdf", report).fileId
            files.uploadPending()
            transport.names[fileId] = "Annual report.pdf"
            files.refresh(pageId, listOf(fileId))
            assertEquals("Annual report.pdf", files.known.value.getValue(fileId).name)

            transport.isLinkSession = true
            transport.names[fileId] = "Shared.pdf"
            files.refresh(pageId, listOf(fileId))
            assertEquals("Shared.pdf", files.known.value.getValue(fileId).name, "asked one by one")

            transport.isLinkSession = false
            transport.deleted += fileId
            files.refresh(pageId, listOf(fileId))
            assertEquals(FileStates.DELETED, files.known.value.getValue(fileId).state)
            assertNull(cache.file(fileId))
            assertEquals(FileResult.Deleted, files.bytes(pageId, fileId))
        }
    }

    @Test
    fun theListAndItsActionsKeepNamesAndCachedBytesInStep() {
        val transport = FakeTransport()
        withFiles(transport) { files, cache ->
            val fileId = files.add(null, "Report.pdf", report).fileId
            val otherId = files.add(null, "Other.txt", "other".encodeToByteArray()).fileId
            files.uploadPending()
            assertNull(files.list.value)
            assertEquals(2, assertIs<FileResult.Ok<FileListing>>(files.reload()).value.files.size)
            assertEquals(FileResult.Failed(FileErrors.FILE_NAME_INVALID), files.rename(fileId, "  "))
            assertIs<FileResult.Ok<FileEntry>>(files.rename(fileId, "New.pdf"))
            assertEquals("New.pdf", files.list.value!!.files.single { it.id == fileId.value }.name)
            assertEquals("New.pdf", files.known.value.getValue(fileId).name)
            assertIs<FileResult.Ok<FileEntry>>(files.keep(fileId))

            transport.forbidden = true
            assertEquals(FileResult.NotAllowed, files.delete(fileId))
            transport.forbidden = false
            assertIs<FileResult.Ok<Unit>>(files.delete(fileId))
            assertNull(cache.file(fileId))
            assertEquals(listOf(otherId.value), files.list.value!!.files.map { it.id })
            assertEquals(FileResult.NotFound, files.delete(FileIds.derive(FileIds.newNonce(), report)))

            transport.deleted += otherId
            files.reload()
            assertNull(cache.file(otherId), "not listed any more: its bytes leave the device")
            transport.online = false
            assertEquals(FileResult.Offline, files.delete(otherId))
        }
    }

    @Test
    fun aFileThatIsNoPictureNeverBreaksDrawingAndIsReadWithoutItsPageWhenThePageDoesNotNameItYet() {
        val transport = FakeTransport()
        withFiles(transport) { files, cache ->
            val fileId = FileIds.derive(FileIds.newNonce(), report)
            transport.files[fileId] = report
            assertEquals(ImageLoad.NotFound, files.load(pageId, fileId, 300))
            assertEquals(ImageLoad.NotFound, files.original(pageId, fileId), "cached now, still no picture")
            assertNull(cache.file(fileId)!!.image)
            val unsafe = "<svg xmlns=\"http://www.w3.org/2000/svg\"><script>1</script></svg>".encodeToByteArray()
            assertEquals(ImageLoad.NotFound, files.original(pageId, files.add(pageId, "drawing.svg", unsafe).fileId))

            val onFilesOnly = FileIds.derive(FileIds.newNonce(), report)
            transport.files[onFilesOnly] = report
            transport.filesOnly += onFilesOnly
            assertContentEquals(report, assertIs<FileResult.Ok<ByteArray>>(files.bytes(pageId, onFilesOnly)).value)
            assertEquals(FileResult.NotFound, files.bytes(null, FileIds.derive(FileIds.newNonce(), report)))
        }
    }

    /** Names survive a restart; a purge takes those no block names, and never a file still on its way to Files. */
    @Test
    fun namesAreKeptOnTheDeviceUntilAPurgeAndUploadsToFilesSurviveIt() = runBlocking {
        val store = openTestStore(newTestDirectory())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val transport = FakeTransport()
            val files = ClientFiles(store.files, transport, scope)
            val seen = FileIds.derive(FileIds.newNonce(), report)
            transport.files[seen] = report
            transport.names[seen] = "Seen.pdf"
            files.refresh(pageId, listOf(seen))
            transport.online = false
            val waiting = files.add(null, "Waiting.pdf", report).fileId

            val reopened = ClientFiles(store.files, null, scope)
            withTimeout(10_000) { reopened.known.first { it.size == 2 } }
            assertEquals("Seen.pdf", reopened.known.value.getValue(seen).name)
            reopened.restoreUploadStates()
            assertEquals(UploadState.Waiting, reopened.uploads.value[waiting])

            store.read { executor -> io.hiki.storage.PurgeSql.purgeUnreferencedFiles(executor) }
            assertEquals(listOf(waiting.value), store.files.knownFiles().map { it.id })
            assertEquals("Waiting.pdf", store.files.file(waiting)!!.name)
        } finally {
            scope.cancel()
            store.close()
        }
    }
}
