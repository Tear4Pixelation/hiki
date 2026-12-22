package io.hiki.server.admin

import io.hiki.core.files.FileApi
import io.hiki.core.files.FileIds
import io.hiki.core.markdown.ImageMarkdown
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.publish.BundleBlock
import io.hiki.core.publish.BundleMath
import io.hiki.core.publish.BundlePage
import io.hiki.core.publish.PublishBody
import io.hiki.core.publish.PublishBundle
import io.hiki.core.publish.PublishScopes
import io.hiki.core.sync.SyncApi
import io.hiki.server.AdminPanelKey
import io.hiki.server.TestDevice
import io.hiki.server.access.json
import io.hiki.server.access.push
import io.hiki.server.access.workspaceIds
import io.hiki.server.accounts.Actor
import io.hiki.server.accounts.HostedServer
import io.hiki.server.accounts.browser
import io.hiki.server.accounts.firstAdminThroughSetup
import io.hiki.server.admin.backups.BackupKind
import io.hiki.server.admin.backups.BackupNames
import io.hiki.server.admin.backups.RestoreResult
import io.hiki.server.createBlock
import io.hiki.server.createPage
import io.hiki.server.freshDataDirectory
import io.hiki.server.publish.PublishStore
import io.hiki.server.workspaces.StorageQuotasKey
import io.ktor.client.request.header
import io.ktor.client.request.setBody
import io.ktor.client.statement.readRawBytes
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.io.files.Path
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * docs/publish.md §10 and deploy.md: the built-in backups hold the published sites' files (`<data>/published/`), the
 * whole-server restore brings exactly the restored versions' files back (from the backup, not generated again), and the
 * storage quota counts the restored versions.
 */
class PublishedBackupTest {
    private val root = PageId.generate()
    private val child = PageId.generate()

    /** A 1 × 1 PNG (a fallback formula image). */
    private val fallbackPng = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg=="

    private fun png(width: Int, height: Int): ByteArray {
        val picture = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        for (column in 0 until width) picture.setRGB(column, 0, 0x336699 + column)
        return ByteArrayOutputStream().also { ImageIO.write(picture, "png", it) }.toByteArray()
    }

    private fun bundle(pages: List<BundlePage>, rootId: String, scope: String = PublishScopes.PAGE_AND_SUBPAGES, mathFallbacks: List<BundleMath> = emptyList()) =
        PublishBundle(scope = scope, rootPageId = rootId, siteName = "Hiki docs", language = "en", asOf = 1_795_000_000_000L, pages = pages, mathFallbacks = mathFallbacks)

    @Test
    fun publishedSitesGoWithABackupAndComeBackWithARestore() = testApplication {
        val server = HostedServer()
        server.install(this)
        startApplication()
        val admin = browser()
        firstAdminThroughSetup(server, admin)
        val workspaceId = admin.workspaceIds().single()
        val panel = application.attributes[AdminPanelKey]
        val quotas = application.attributes[StorageQuotasKey]
        val accounts = server.accounts(this)
        val dataDirectory = server.config.dataDirectory
        val wire = kotlinx.serialization.json.Json { encodeDefaults = true; ignoreUnknownKeys = true }

        // A site with an image of the workspace, a formula (MathML, so the math font) and a fallback formula image.
        val picture = png(1200, 600)
        val nonce = FileIds.newNonce()
        val fileId = FileIds.derive(nonce, picture)
        assertEquals(HttpStatusCode.OK, admin.push(workspaceId, TestDevice(), createPage(root, title = "Hiki docs"), createPage(child, title = "Formulas", parentId = root, key = "a1")).status, admin.lastBody)
        val uploaded = admin.request(HttpMethod.Put, FileApi.filePath(workspaceId, fileId) + "?${FileApi.PAGE_PARAMETER}=${root.value}") {
            header(FileApi.NONCE_HEADER, FileIds.nonceHex(nonce))
            setBody(picture)
        }
        assertEquals(HttpStatusCode.Created, uploaded.status, admin.lastBody)
        admin.push(workspaceId, TestDevice(), createBlock(BlockId.generate(), root, ImageMarkdown.of(fileId, "A chart"), key = "a2"))
        assertEquals(HttpStatusCode.NoContent, admin.json(HttpMethod.Put, "${SyncApi.WORKSPACE_PREFIX}/$workspaceId/publish/settings", """{"allowPublishing":true}""").status, admin.lastBody)
        val pages = listOf(
            BundlePage(root.value, null, "Hiki docs", blocks = listOf(BundleBlock("Welcome."), BundleBlock(ImageMarkdown.of(fileId, "A chart")))),
            BundlePage(child.value, root.value, "Formulas", blocks = listOf(BundleBlock("$$\\frac{1}{2}$$"), BundleBlock("$$\\nosuchmacro{x}$$"))),
        )
        val body = PublishBody("v1", "", "hiki-docs", false, bundle(pages, root.value, mathFallbacks = listOf(BundleMath("\\nosuchmacro{x}", true, fallbackPng, 10f, 10f))))
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/$workspaceId/publish", wire.encodeToString(PublishBody.serializer(), body)).status, admin.lastBody)
        val referenced = accounts.database.transaction { with(PublishStore) { referencedBlobs() } }
        val publishedBytes = accounts.database.transaction { with(PublishStore) { workspaceBytes(workspaceId) } }
        val blobBytes = referenced.associateWith { File(dataDirectory, "published/${it.take(2)}/$it").readBytes() }

        // The backup lists and holds every file the versions name, and survives a download and an upload.
        val backup = panel.backups.backUp(BackupKind.Manual, Actor.System)
        assertTrue(backup.hasPublished)
        val listed = backup.manifest.files.mapNotNull { BackupNames.publishedHashOf(it.path) }.toSet()
        assertEquals(referenced, listed)
        for (hash in referenced) assertContentEquals(blobBytes.getValue(hash), File(dataDirectory, "backups/${backup.id}/published/${hash.take(2)}/$hash").readBytes())
        assertNull(panel.backups.verify(backup.id))
        val archive = File(freshDataDirectory(), "download.tar").apply { parentFile.mkdirs() }
        archive.outputStream().use { output -> panel.backups.writeArchive(backup) { bytes, count -> output.write(bytes, 0, count) } }
        val imported = panel.backups.importArchive(Path(archive.path))
        assertEquals(BackupKind.Uploaded, imported.kind)
        assertTrue(imported.hasPublished)
        assertNull(panel.backups.verify(imported.id))

        // After the backup: another site (its files must go with the restore), and every file lost from disk.
        val later = PublishBody("", "", "later", false, bundle(listOf(BundlePage(child.value, null, "Formulas", blocks = listOf(BundleBlock("Only after the backup.")))), child.value, PublishScopes.PAGE))
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/$workspaceId/publish", wire.encodeToString(PublishBody.serializer(), later)).status, admin.lastBody)
        val laterOnly = accounts.database.transaction { with(PublishStore) { referencedBlobs() } } - referenced
        assertTrue(laterOnly.isNotEmpty())
        assertTrue(accounts.database.transaction { with(PublishStore) { workspaceBytes(workspaceId) } } > publishedBytes)
        File(dataDirectory, "published").walkTopDown().filter { it.isFile && it.name in referenced }.forEach { it.delete() }

        // The whole-server restore (from the uploaded copy) puts back exactly the restored versions' files, before any is served.
        assertIs<RestoreResult.Done>(panel.backups.restoreServer(imported.id, Actor.System, null))
        val onDisk = File(dataDirectory, "published").walkTopDown().filter { it.isFile }.map { it.name }.toSet()
        assertEquals(referenced, onDisk, "the backup's files are back and the later site's are gone")
        for (hash in referenced) assertContentEquals(blobBytes.getValue(hash), File(dataDirectory, "published/${hash.take(2)}/$hash").readBytes())
        assertEquals(referenced, accounts.database.transaction { with(PublishStore) { referencedBlobs() } })
        // The safety backup kept the later site's files.
        val safety = panel.backups.list().first { it.kind == BackupKind.Safety }
        assertTrue(laterOnly.all { hash -> safety.manifest.files.any { it.path == BackupNames.published(hash) } })

        // The quota counts the restored versions only, measured afresh.
        assertEquals(publishedBytes, accounts.database.transaction { with(PublishStore) { workspaceBytes(workspaceId) } })
        val usage = quotas.usageOf(workspaceId)
        val fileBytes = listOf("$workspaceId.db", "$workspaceId.db-wal").sumOf { File(dataDirectory, "workspaces/$it").takeIf(File::exists)?.length() ?: 0L } +
            (File(dataDirectory, "workspaces/$workspaceId.icon.png").takeIf(File::exists)?.length() ?: 0L)
        assertEquals(fileBytes + publishedBytes, usage)

        // Served afterwards: pages, the image, the fallback formula image and the math font; the later site is gone.
        val reader = browser("203.0.113.7")
        assertEquals(HttpStatusCode.OK, reader.get("/p/hiki-docs/").status, reader.lastBody)
        val imagePath = Regex("src=\"(_f/[0-9a-f]{64}\\.png)\"").find(reader.lastBody)?.groupValues?.get(1)
        assertTrue(imagePath != null, reader.lastBody)
        val image = reader.get("/p/hiki-docs/$imagePath")
        assertEquals(HttpStatusCode.OK, image.status)
        assertContentEquals(picture, image.readRawBytes())
        assertEquals(HttpStatusCode.OK, reader.get("/p/hiki-docs/formulas").status, reader.lastBody)
        assertTrue("<annotation encoding=\"application/x-tex\">\\frac{1}{2}</annotation>" in reader.lastBody, reader.lastBody)
        val fallbackPath = Regex("src=\"(_f/[0-9a-f]{64}\\.png)\"").find(reader.lastBody)?.groupValues?.get(1)
        assertTrue(fallbackPath != null, reader.lastBody)
        val css = Regex("href=\"(/_hiki/site/hiki-site\\.[0-9a-f]+\\.css)\"").find(reader.lastBody)!!.groupValues[1]
        assertEquals(HttpStatusCode.OK, reader.get("/p/hiki-docs/$fallbackPath").status)
        reader.get(css)
        val font = Regex("url\\((/_hiki/site/fonts/latinmodern-math\\.[0-9a-f]+\\.woff2)\\)").find(reader.lastBody)!!.groupValues[1]
        assertEquals(HttpStatusCode.OK, reader.get(font).status)
        assertEquals(HttpStatusCode.NotFound, reader.get("/p/later/").status)
        // Nothing had to be generated again.
        assertEquals(referenced, File(dataDirectory, "published").walkTopDown().filter { it.isFile }.map { it.name }.toSet())
    }
}
