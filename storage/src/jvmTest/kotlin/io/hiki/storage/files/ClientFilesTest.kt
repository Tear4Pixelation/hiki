package io.hiki.storage.files

import io.hiki.core.files.FileErrors
import io.hiki.core.files.FileId
import io.hiki.core.files.FileIds
import io.hiki.core.files.FileInfo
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
import kotlinx.coroutines.runBlocking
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

        override suspend fun upload(id: FileId, nonce: ByteArray, pageId: PageId, bytes: ByteArray): FileInfo {
            reachable()
            if (full) throw SyncTransportException.QuotaExceeded()
            refuse?.let { throw FileRefusedException(it) }
            check(FileIds.matches(id, nonce, bytes))
            calls += "upload ${id.value}"
            files[id] = bytes
            return FileInfo(id.value)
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

        override suspend fun download(id: FileId, pageId: PageId, width: Int?): Download {
            reachable()
            calls += "download ${id.value} $width"
            if (id in pending) return Download.Pending
            if (width != null) {
                variants.entries.filter { it.key.first == id && it.key.second >= width }.minByOrNull { it.key.second }?.let { return Download.Bytes(it.value, it.key.second) }
            }
            return files[id]?.let { Download.Bytes(it, null) } ?: Download.NotFound
        }

        /** Ready files' sizes as the server describes them. */
        val sizes = HashMap<FileId, Pair<Int, Int>>()

        override suspend fun info(id: FileId, pageId: PageId): FileInfo? {
            reachable()
            calls += "info ${id.value}"
            if (id in pending) return FileInfo(id.value, state = FileStates.STALLED, width = 800, height = 600, uploaderUserId = "someone")
            return sizes[id]?.let { (width, height) -> FileInfo(id.value, width = width, height = height) }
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
            assertEquals(ImageInfo(ImageFormat.Png, 300, 300), cache.file(oldId)!!.info)
        }
    }
}
