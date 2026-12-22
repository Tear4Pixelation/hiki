package io.hiki.server.access

import io.hiki.core.files.FileApi
import io.hiki.core.files.FileErrors
import io.hiki.core.files.FileId
import io.hiki.core.files.FileIds
import io.hiki.core.files.FileInfo
import io.hiki.core.files.FileStates
import io.hiki.core.markdown.ImageMarkdown
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.operations.HikiJson
import io.hiki.server.createBlock
import io.hiki.server.createPage
import io.hiki.server.files.FileStore
import io.hiki.server.TestDevice
import io.hiki.server.accounts.Browser
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.header
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.readRawBytes
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Images in pages on a hosted server (docs/images.md §6, §7, §9, §11): who may upload and read a file, inert
 * responses, pending uploads seen by others, variants from the uploader only, and the collector.
 */
class PageFilesTest {
    private fun png(width: Int, height: Int, color: Int = 0x336699): ByteArray {
        val picture = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        for (x in 0 until width) picture.setRGB(x, 0, color + x)
        return ByteArrayOutputStream().also { ImageIO.write(picture, "png", it) }.toByteArray()
    }

    private class Upload(val id: FileId, val nonce: ByteArray, val bytes: ByteArray)

    private fun upload(bytes: ByteArray): Upload {
        val nonce = FileIds.newNonce()
        return Upload(FileIds.derive(nonce, bytes), nonce, bytes)
    }

    private fun filePath(workspaceId: String, id: FileId, page: PageId?, suffix: String = "", width: Int? = null): String =
        FileApi.filePath(workspaceId, id) + suffix + listOfNotNull(
            page?.let { "${FileApi.PAGE_PARAMETER}=${it.value}" },
            width?.let { "${FileApi.WIDTH_PARAMETER}=$it" },
        ).joinToString("&").let { if (it.isEmpty()) "" else "?$it" }

    private suspend fun Browser.put(workspaceId: String, file: Upload, page: PageId?, nonce: ByteArray = file.nonce): HttpResponse =
        request(HttpMethod.Put, filePath(workspaceId, file.id, page)) {
            header(FileApi.NONCE_HEADER, FileIds.nonceHex(nonce))
            setBody(file.bytes)
        }

    private fun info(body: String): FileInfo = HikiJson.client.decodeFromString(FileInfo.serializer(), body)

    @Test
    fun uploadReadAndAccess() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspace = fixture.workspaceA
        val pages = fixture.canaryWorkspace
        val picture = upload(png(1000, 500))

        // No page, a hidden page (maria can't see `hidden`), or a page gina only views: no upload.
        assertEquals(HttpStatusCode.NotFound, fixture.maria.put(workspace, picture, null).status)
        assertEquals(HttpStatusCode.NotFound, fixture.maria.put(workspace, picture, pages.hidden).status)
        assertEquals(HttpStatusCode.Forbidden, fixture.gina.put(workspace, picture, pages.shared).status)
        // A nonce that doesn't give the id: refused (nobody stores other bytes under an id).
        assertEquals(HttpStatusCode.BadRequest, fixture.maria.put(workspace, picture, pages.open, nonce = FileIds.newNonce()).status)

        val uploaded = fixture.maria.put(workspace, picture, pages.open)
        assertEquals(HttpStatusCode.Created, uploaded.status, fixture.maria.lastBody)
        assertEquals(FileStates.READY, info(fixture.maria.lastBody).state)
        assertEquals(1000, info(fixture.maria.lastBody).width)
        assertEquals(HttpStatusCode.OK, fixture.maria.put(workspace, picture, pages.open).status, "idempotent")

        // Before any page names it: only the uploader reads it (its grace), others get 404.
        assertEquals(HttpStatusCode.OK, fixture.maria.request(HttpMethod.Get, filePath(workspace, picture.id, pages.open)).status)
        assertEquals(HttpStatusCode.NotFound, fixture.admin.request(HttpMethod.Get, filePath(workspace, picture.id, pages.open)).status)

        // Named on `open`: everyone who reads `open` reads it, through that page only.
        val block = BlockId.generate()
        assertEquals(HttpStatusCode.OK, fixture.maria.push(workspace, TestDevice(), createBlock(block, pages.open, ImageMarkdown.of(picture.id, "A test"), key = "a5")).status)
        val read = fixture.admin.request(HttpMethod.Get, filePath(workspace, picture.id, pages.open))
        assertEquals(HttpStatusCode.OK, read.status)
        assertContentEquals(picture.bytes, read.readRawBytes())
        assertEquals("image/png", read.headers[HttpHeaders.ContentType])
        assertEquals("nosniff", read.headers["X-Content-Type-Options"])
        assertTrue(read.headers["Content-Security-Policy"]!!.contains("sandbox"))
        assertTrue(read.headers[HttpHeaders.ContentDisposition]!!.startsWith("attachment"))
        assertEquals(HttpStatusCode.NotFound, fixture.admin.request(HttpMethod.Get, filePath(workspace, picture.id, null)).status, "no page")
        assertEquals(HttpStatusCode.NotFound, fixture.admin.request(HttpMethod.Get, filePath(workspace, picture.id, pages.shared)).status, "a page that doesn't name it")
        // Gina sees `shared` only: the file is on `open`.
        assertEquals(HttpStatusCode.NotFound, fixture.gina.request(HttpMethod.Get, filePath(workspace, picture.id, pages.open)).status)
        assertEquals(HttpStatusCode.NotFound, fixture.gina.request(HttpMethod.Get, filePath(workspace, picture.id, pages.shared)).status)
        // Felix (workspace B) and another workspace's path: nothing.
        assertEquals(HttpStatusCode.NotFound, fixture.felix.request(HttpMethod.Get, filePath(workspace, picture.id, pages.open)).status)
        assertEquals(HttpStatusCode.NotFound, fixture.felix.request(HttpMethod.Get, filePath(fixture.workspaceB, picture.id, fixture.workspaceBPage)).status)

        // Deleting the block keeps it readable through the page (undo, the trash) until a purge and the collector.
        assertEquals(HttpStatusCode.OK, fixture.maria.push(workspace, TestDevice(), Change.BlockDelete(block)).status)
        assertEquals(HttpStatusCode.OK, fixture.admin.request(HttpMethod.Get, filePath(workspace, picture.id, pages.open)).status)
    }

    @Test
    fun refusedUploads() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspace = fixture.workspaceA
        val open = fixture.canaryWorkspace.open
        assertEquals(HttpStatusCode.UnprocessableEntity, fixture.maria.put(workspace, upload("""<svg xmlns="http://www.w3.org/2000/svg" onload="alert(1)"/>""".encodeToByteArray()), open).status)
        assertTrue(FileErrors.FILE_UNSAFE_SVG in fixture.maria.lastBody)
        assertEquals(HttpStatusCode.UnsupportedMediaType, fixture.maria.put(workspace, upload("%PDF-1.7".encodeToByteArray()), open).status)
        assertEquals(HttpStatusCode.PayloadTooLarge, fixture.maria.put(workspace, upload(png(10, 10) + ByteArray(10_000_000)), open).status)
        assertTrue(FileErrors.FILE_TOO_LARGE in fixture.maria.lastBody)
        val safeSvg = upload("""<svg xmlns="http://www.w3.org/2000/svg" width="10" height="20"><rect width="10" height="20"/></svg>""".encodeToByteArray())
        assertEquals(HttpStatusCode.Created, fixture.maria.put(workspace, safeSvg, open).status, fixture.maria.lastBody)
        assertEquals("image/svg+xml", info(fixture.maria.lastBody).mimeType)
        val served = fixture.maria.request(HttpMethod.Get, filePath(workspace, safeSvg.id, open))
        assertEquals("image/svg+xml", served.headers[HttpHeaders.ContentType])
        assertTrue(served.headers["Content-Security-Policy"]!!.startsWith("default-src 'none'"))
    }

    @Test
    fun pendingUploadsAreSeenByOthersAndVariantsComeFromTheUploader() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspace = fixture.workspaceA
        val shared = fixture.canaryWorkspace.shared
        val picture = upload(png(1000, 500))

        // The admin's device wrote the block before the bytes: gina (View on `shared`) sees a pending file.
        assertEquals(HttpStatusCode.OK, fixture.admin.push(workspace, TestDevice(), createBlock(BlockId.generate(), shared, ImageMarkdown.of(picture.id, height = 400), key = "a5")).status)
        assertEquals(HttpStatusCode.OK, fixture.gina.request(HttpMethod.Get, filePath(workspace, picture.id, shared, "/info")).status, fixture.gina.lastBody)
        val pending = info(fixture.gina.lastBody)
        assertEquals(FileStates.PENDING, pending.state)
        assertEquals(fixture.adminId.value, pending.uploaderUserId)
        assertEquals(HttpStatusCode.NotFound, fixture.gina.request(HttpMethod.Get, filePath(workspace, picture.id, shared)).status)
        assertTrue(FileErrors.FILE_PENDING in fixture.gina.lastBody)

        // The declaration adds the size for the placeholder.
        assertEquals(HttpStatusCode.NoContent, fixture.admin.json(HttpMethod.Put, filePath(workspace, picture.id, shared, "/pending"), """{"mimeType":"image/png","width":1000,"height":500,"byteSize":${picture.bytes.size}}""").status)
        fixture.gina.request(HttpMethod.Get, filePath(workspace, picture.id, shared, "/info"))
        assertEquals(500, info(fixture.gina.lastBody).height)
        assertEquals(FileStates.PENDING, info(fixture.gina.lastBody).state)

        // The bytes arrive: ready for gina.
        assertEquals(HttpStatusCode.Created, fixture.admin.put(workspace, picture, shared).status, fixture.admin.lastBody)
        val read = fixture.gina.request(HttpMethod.Get, filePath(workspace, picture.id, shared))
        assertEquals(HttpStatusCode.OK, read.status)
        assertContentEquals(picture.bytes, read.readRawBytes())

        // Variants: the uploader only, first write wins, checked against the original's ladder and aspect ratio.
        val variantPath = FileApi.variantPath(workspace, picture.id, 320)
        assertEquals(HttpStatusCode.NotFound, fixture.maria.request(HttpMethod.Put, variantPath) { setBody(png(320, 160)) }.status, "not the uploader")
        assertEquals(HttpStatusCode.UnprocessableEntity, fixture.admin.request(HttpMethod.Put, variantPath) { setBody(png(320, 320)) }.status, "aspect ratio")
        assertEquals(HttpStatusCode.UnprocessableEntity, fixture.admin.request(HttpMethod.Put, FileApi.variantPath(workspace, picture.id, 300)) { setBody(png(300, 150)) }.status, "not a ladder width")
        val variant = png(320, 160, color = 0x112233)
        assertEquals(HttpStatusCode.Created, fixture.admin.request(HttpMethod.Put, variantPath) { setBody(variant) }.status, fixture.admin.lastBody)
        assertEquals(HttpStatusCode.Conflict, fixture.admin.request(HttpMethod.Put, variantPath) { setBody(png(320, 160)) }.status)
        val small = fixture.gina.request(HttpMethod.Get, filePath(workspace, picture.id, shared, width = 200))
        assertEquals("320", small.headers[FileApi.VARIANT_WIDTH_HEADER])
        assertContentEquals(variant, small.readRawBytes())
        val large = fixture.gina.request(HttpMethod.Get, filePath(workspace, picture.id, shared, width = 900))
        assertNull(large.headers[FileApi.VARIANT_WIDTH_HEADER], "no variant wide enough: the original")
        assertContentEquals(picture.bytes, large.readRawBytes())
        fixture.gina.request(HttpMethod.Get, filePath(workspace, picture.id, shared, "/info"))
        assertEquals(listOf(320), info(fixture.gina.lastBody).variants)
    }

    /** docs/iterations.md §14: a file only an iteration still shows stays until that iteration is deleted. */
    @Test
    fun theCollectorKeepsFilesOnlyAnIterationShows() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspace = fixture.workspaceA
        val open = fixture.canaryWorkspace.open
        val image = upload(png(40, 20, color = 3))
        assertEquals(HttpStatusCode.Created, fixture.maria.put(workspace, image, open).status)
        val page = PageId.generate()
        val block = BlockId.generate()
        val device = TestDevice()
        assertEquals(HttpStatusCode.OK, fixture.maria.push(workspace, device, createPage(page, "Pictures", parentId = open, key = "a5"), createBlock(block, page, ImageMarkdown.of(image.id))).status)
        val iteration = io.hiki.core.iterations.IterationId(io.hiki.core.model.newUuidV7())
        val author = io.hiki.core.comments.CommentAuthorRef.Person(fixture.mariaId.value)
        assertEquals(HttpStatusCode.OK, fixture.maria.push(workspace, device, Change.PageSaveIteration(page, iteration, "With the picture", author)).status)
        val service = fixture.open(workspace).service
        val version = service.readState { view, _ -> view.block(block)!!.textVersion }
        assertEquals(HttpStatusCode.OK, fixture.maria.push(workspace, device, Change.BlockEditText(block, "No picture now", version)).status)
        val store = FileStore(service) { System.currentTimeMillis() }
        assertEquals(0, store.collect(0, 0), "the iteration still shows it")
        assertTrue(store.file(image.id)!!.isReady)
        assertEquals(HttpStatusCode.OK, fixture.maria.push(workspace, device, Change.IterationDelete(iteration, author)).status)
        assertEquals(1, store.collect(0, 0))
        assertNull(store.file(image.id))
    }

    @Test
    fun theCollectorKeepsReferencedFilesAndRemovesTheRest() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspace = fixture.workspaceA
        val open = fixture.canaryWorkspace.open
        val kept = upload(png(40, 20, color = 1))
        val dropped = upload(png(40, 20, color = 2))
        val sameBytes = upload(kept.bytes)
        for (file in listOf(kept, dropped, sameBytes)) assertEquals(HttpStatusCode.Created, fixture.maria.put(workspace, file, open).status)
        val page = PageId.generate()
        val block = BlockId.generate()
        assertEquals(
            HttpStatusCode.OK,
            fixture.maria.push(workspace, TestDevice(), createPage(page, "Pictures", parentId = open, key = "a5"), createBlock(block, page, ImageMarkdown.of(kept.id))).status,
        )
        val store = FileStore(fixture.open(workspace).service) { System.currentTimeMillis() }
        assertEquals(2, store.collect(referencedGraceMillis = 0, neverReferencedGraceMillis = 0), "the two unnamed ids go")
        assertTrue(store.file(kept.id)!!.isReady)
        assertNull(store.file(dropped.id))
        assertNull(store.file(sameBytes.id))
        assertContentEquals(kept.bytes, store.bytes(store.file(kept.id)!!), "the shared blob stays for the id still named")

        // A deleted block still names it (undo, the trash); only after the page is purged does it go.
        assertEquals(HttpStatusCode.OK, fixture.maria.push(workspace, TestDevice(), Change.BlockDelete(block)).status)
        assertEquals(0, store.collect(0, 0))
        assertEquals(HttpStatusCode.OK, fixture.maria.push(workspace, TestDevice(), Change.PageDelete(page)).status)
        assertEquals(HttpStatusCode.OK, fixture.admin.push(workspace, TestDevice(), Change.PagePurge(page)).status, fixture.admin.lastBody)
        // The grace still applies on a normal sweep…
        assertEquals(0, store.collect(FileStore.REFERENCED_GRACE_MILLIS, FileStore.NEVER_REFERENCED_GRACE_MILLIS))
        assertTrue(store.file(kept.id)!!.unreferencedSince != null)
        // …and a full workspace's sweep after the purge frees it at once.
        assertEquals(1, store.collect(0, 0))
        assertNull(store.file(kept.id))
    }

    @Test
    fun uploadsCountAgainstTheQuotaAndAFullWorkspaceRefusesThem() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspace = fixture.workspaceA
        val open = fixture.canaryWorkspace.open
        val quotas = application.attributes[io.hiki.server.workspaces.StorageQuotasKey]
        val service = fixture.open(workspace).service
        val before = quotas.usageOf(service)
        // Noise does not compress: the blob takes about its size in database pages.
        val noisy = ByteArray(400_000) { index -> (index * 7919 + index / 13).toByte() }
        val picture = upload(png(10, 10) + noisy)
        assertEquals(HttpStatusCode.Created, fixture.maria.put(workspace, picture, open).status, fixture.maria.lastBody)
        assertTrue(quotas.usageOf(service) - before >= 350_000, "the upload counts: ${quotas.usageOf(service) - before}")
        quotas.setQuota(workspace, 1, io.hiki.server.accounts.Actor.System)
        val refused = fixture.maria.put(workspace, upload(png(12, 12)), open)
        assertEquals(HttpStatusCode.PayloadTooLarge, refused.status)
        assertTrue(io.hiki.core.sync.SyncErrors.QUOTA_EXCEEDED in fixture.maria.lastBody)
        // Reading still works when full.
        assertEquals(HttpStatusCode.OK, fixture.maria.request(HttpMethod.Get, filePath(workspace, picture.id, open)).status)
    }

    /** The real client side (storage's [io.hiki.storage.files.HttpFileTransport]) against this server. */
    @Test
    fun theHttpFileTransportUploadsDeclaresAndDownloads() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspace = fixture.workspaceA
        val shared = fixture.canaryWorkspace.shared
        fun clientOf(browser: Browser) = createClient {
            install(io.ktor.client.plugins.HttpTimeout)
            defaultRequest {
                header(HttpHeaders.Host, io.hiki.server.accounts.TEST_HOST)
                header(HttpHeaders.Origin, io.hiki.server.accounts.TEST_ORIGIN)
                header("X-Forwarded-For", browser.address)
                header(HttpHeaders.Cookie, browser.cookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
            }
        }
        val credentials = io.hiki.storage.SyncCredentials.BrowserSession()
        val admin = io.hiki.storage.files.HttpFileTransport("http://localhost", credentials, workspace, clientOf(fixture.admin))
        val gina = io.hiki.storage.files.HttpFileTransport("http://localhost", credentials, workspace, clientOf(fixture.gina))
        val picture = upload(png(1000, 500))
        assertEquals(HttpStatusCode.OK, fixture.admin.push(workspace, TestDevice(), createBlock(BlockId.generate(), shared, ImageMarkdown.of(picture.id), key = "a5")).status)
        admin.declarePending(picture.id, shared, io.hiki.core.files.PendingFile("image/png", 1000, 500, picture.bytes.size.toLong()))
        assertEquals(io.hiki.storage.files.Download.Pending, gina.download(picture.id, shared, 320))
        assertEquals(500, gina.info(picture.id, shared)!!.height)
        assertEquals(FileStates.READY, admin.upload(picture.id, picture.nonce, shared, picture.bytes).state)
        assertTrue(admin.uploadVariant(picture.id, 320, png(320, 160)))
        assertEquals(false, admin.uploadVariant(picture.id, 320, png(320, 160)))
        val small = gina.download(picture.id, shared, 300) as io.hiki.storage.files.Download.Bytes
        assertEquals(320, small.variantWidth)
        val original = gina.download(picture.id, shared, null) as io.hiki.storage.files.Download.Bytes
        assertContentEquals(picture.bytes, original.bytes)
        // Refusals: gina only views `shared`; a bad SVG is refused for good.
        val refused = kotlin.runCatching { gina.upload(picture.id, picture.nonce, shared, picture.bytes) }.exceptionOrNull()
        assertTrue(refused is io.hiki.storage.files.FileRefusedException, "$refused")
        val svg = upload("""<svg xmlns="http://www.w3.org/2000/svg"><script/></svg>""".encodeToByteArray())
        val unsafe = kotlin.runCatching { admin.upload(svg.id, svg.nonce, shared, svg.bytes) }.exceptionOrNull()
        assertEquals(FileErrors.FILE_UNSAFE_SVG, (unsafe as io.hiki.storage.files.FileRefusedException).code)
        assertEquals(io.hiki.storage.files.Download.NotFound, gina.download(upload(png(5, 5)).id, shared, null))
    }

    @Test
    fun filesTravelWithAnExportAndImport() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val open = fixture.canaryWorkspace.open
        val picture = upload(png(700, 350))
        assertEquals(HttpStatusCode.Created, fixture.maria.put(fixture.workspaceA, picture, open).status)
        fixture.felix.workspaceFeed(fixture.workspaceB)
        val source = FileStore(fixture.open(fixture.workspaceA).service) { System.currentTimeMillis() }
        val target = FileStore(fixture.open(fixture.workspaceB).service) { System.currentTimeMillis() }
        assertEquals(1, target.import(source.export(listOf(picture.id)), "u:${fixture.felixId.value}"))
        assertEquals(0, target.import(source.export(listOf(picture.id)), "u:${fixture.felixId.value}"), "already there")
        assertContentEquals(picture.bytes, target.bytes(target.file(picture.id)!!))
        assertEquals(picture.id, target.file(picture.id)!!.id)
    }
}
