package io.hiki.server.access

import io.hiki.core.accounts.IconUploadFormat
import io.hiki.core.accounts.ImageRefusals
import io.hiki.core.accounts.WorkspaceMetadata
import io.hiki.core.accounts.WorkspacesResponse
import io.hiki.core.sync.SyncApi
import io.hiki.server.images.ImageUpload
import io.hiki.server.images.crc32
import io.hiki.server.images.normalizeImage
import io.ktor.client.request.header
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Workspace icons (M8.4b): the shared upload rules, Admin-only changes, delivery to everyone the workspace lists (members
 * and, since the user's decision of 2026-11-17, guests), and to no one else.
 */
class WorkspaceIconTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun image(width: Int, height: Int, format: String): ByteArray {
        val picture = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        picture.setRGB(0, 0, 0x336699)
        return ByteArrayOutputStream().also { ImageIO.write(picture, format, it) }.toByteArray()
    }

    /** [png] with a `tEXt` chunk carrying [secret] inserted after `IHDR` (metadata that must never be served). */
    private fun withTextChunk(png: ByteArray, secret: String): ByteArray {
        val afterHeader = 8 + 12 + 13
        val typeAndData = "tEXt".encodeToByteArray() + "Comment".encodeToByteArray() + byteArrayOf(0) + secret.encodeToByteArray()
        val length = typeAndData.size - 4
        val chunk = byteArrayOf((length ushr 24).toByte(), (length ushr 16).toByte(), (length ushr 8).toByte(), length.toByte()) + typeAndData +
            crc32(typeAndData).let { byteArrayOf((it ushr 24).toByte(), (it ushr 16).toByte(), (it ushr 8).toByte(), it.toByte()) }
        return png.copyOfRange(0, afterHeader) + chunk + png.copyOfRange(afterHeader, png.size)
    }

    /** A prepared upload (deploy.md D1): 256 × 256 pixels of [color], as the apps send them. */
    private fun prepared(color: Int): ByteArray = IconUploadFormat.encode(IntArray(256 * 256) { color })

    @Test
    fun theUploadRulesNeedNoDecoder() {
        assertEquals(ImageRefusals.TOO_LARGE, (normalizeImage(ByteArray(1024 * 1024 + 1)) as ImageUpload.Refused).error)
        assertEquals(ImageRefusals.SVG, (normalizeImage("""  <svg xmlns="http://www.w3.org/2000/svg"><script>x()</script></svg>""".encodeToByteArray()) as ImageUpload.Refused).error)
        assertEquals(ImageRefusals.SVG, (normalizeImage("\uFEFF<?xml version=\"1.0\"?><svg/>".encodeToByteArray()) as ImageUpload.Refused).error)
        // Image files are never decoded on the server: whatever their content, they are refused as not prepared.
        for ((label, file) in listOf("GIF" to image(16, 16, "gif"), "PNG" to image(512, 512, "png"), "JPEG" to image(300, 300, "jpg"))) {
            assertEquals(ImageRefusals.NOT_PREPARED, (normalizeImage(file) as ImageUpload.Refused).error, label)
        }
        assertEquals(ImageRefusals.NOT_PREPARED, (normalizeImage(withTextChunk(image(256, 256, "png"), "SECRETxEXIFZ")) as ImageUpload.Refused).error)
        val bomb = image(10, 10, "png").also { header -> header[16] = 0; header[17] = 0; header[18] = 0x23; header[19] = 0x28 }
        assertEquals(ImageRefusals.NOT_PREPARED, (normalizeImage(bomb) as ImageUpload.Refused).error, "a 9000 px header is never read")
        // The prepared pixels become a 256 × 256 PNG with exactly those pixels.
        val accepted = assertIs<ImageUpload.Accepted>(normalizeImage(prepared(0xFF336699.toInt())))
        val decoded = assertNotNull(ImageIO.read(accepted.png.inputStream()))
        assertEquals(256, decoded.width)
        assertEquals(0xFF336699.toInt(), decoded.getRGB(0, 0))
        assertEquals(0xFF336699.toInt(), decoded.getRGB(255, 255))
    }

    @Test
    fun aMultipartUploadNotifiesMembersSocketsAndTheListCarriesAnEtag() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspaceA = fixture.workspaceA
        val changed = """{"workspace":{"workspaceId":"$workspaceA"}}"""
        val memberMessages = kotlinx.coroutines.CompletableDeferred<List<String>>()
        val guestMessages = kotlinx.coroutines.CompletableDeferred<List<String>>()
        val ready = kotlinx.coroutines.CompletableDeferred<Unit>()
        val guestReady = kotlinx.coroutines.CompletableDeferred<Unit>()
        kotlinx.coroutines.coroutineScope {
            launch {
                socketAs(fixture.maria) {
                    send(io.ktor.websocket.Frame.Text("""{"subscribe":{"workspaces":["$workspaceA"]}}"""))
                    nextText()
                    ready.complete(Unit)
                    memberMessages.complete(textsWithin(kotlin.time.Duration.parse("1.5s")))
                }
            }
            launch {
                socketAs(fixture.gina) {
                    send(io.ktor.websocket.Frame.Text("""{"subscribe":{"workspaces":["$workspaceA"]}}"""))
                    nextText()
                    guestReady.complete(Unit)
                    guestMessages.complete(textsWithin(kotlin.time.Duration.parse("1.5s")))
                }
            }
            ready.await()
            guestReady.await()
            val form = io.ktor.client.request.forms.MultiPartFormDataContent(io.ktor.client.request.forms.formData {
                append("file", prepared(0xFF336699.toInt()), io.ktor.http.Headers.build {
                    append(HttpHeaders.ContentType, "application/octet-stream")
                    append(HttpHeaders.ContentDisposition, "filename=\"icon.hikirgba\"")
                })
            })
            val uploaded = fixture.admin.request(HttpMethod.Put, SyncApi.workspaceIconPath(workspaceA)) { setBody(form) }
            assertEquals(HttpStatusCode.OK, uploaded.status, fixture.admin.lastBody)
        }
        assertTrue(changed in memberMessages.await(), "members following A are told: ${memberMessages.await()}")
        assertTrue(changed in guestMessages.await(), "guests following A are told too (they see the icon): ${guestMessages.await()}")

        // The switcher's list: role source, the view-only flag, and an ETag for cheap refreshes.
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Post, SyncApi.workspaceMembersPath(workspaceA), """{"username":"felix","role":"viewer"}""").status)
        val first = fixture.felix.request(HttpMethod.Get, SyncApi.WORKSPACES_PATH)
        val tag = assertNotNull(first.headers[HttpHeaders.ETag])
        val listed = json.decodeFromString(WorkspacesResponse.serializer(), fixture.felix.lastBody).workspaces
        val inA = listed.single { it.id == workspaceA }
        assertTrue(inA.viewOnly && inA.roleSource == "direct" && inA.icon != null, "$inA")
        val own = listed.single { it.id == fixture.workspaceB }
        assertTrue(!own.viewOnly && own.roleSource == "ownerUser", "$own")
        val again = fixture.felix.request(HttpMethod.Get, SyncApi.WORKSPACES_PATH) { header(HttpHeaders.IfNoneMatch, tag) }
        assertEquals(HttpStatusCode.NotModified, again.status)
    }

    /** Workspace settings → General → Name: `PATCH /api/v1/w/{id}` (Admins), validated, seen in the metadata. */
    @Test
    fun adminsRenameTheWorkspace() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val path = SyncApi.workspacePath(fixture.workspaceA)
        val renamed = fixture.admin.json(HttpMethod.Patch, path, """{"name":"  Ontic Labs  "}""")
        assertEquals(HttpStatusCode.OK, renamed.status, fixture.admin.lastBody)
        assertEquals("Ontic Labs", json.decodeFromString(WorkspaceMetadata.serializer(), fixture.admin.lastBody).name)
        assertEquals(HttpStatusCode.OK, fixture.maria.request(HttpMethod.Get, path).status)
        assertEquals("Ontic Labs", json.decodeFromString(WorkspaceMetadata.serializer(), fixture.maria.lastBody).name, "members see the new name")
        assertEquals(HttpStatusCode.BadRequest, fixture.admin.json(HttpMethod.Patch, path, """{"name":"   "}""").status)
        assertEquals(HttpStatusCode.BadRequest, fixture.admin.json(HttpMethod.Patch, path, """{"name":"${"x".repeat(101)}"}""").status)
        assertEquals(HttpStatusCode.Forbidden, fixture.maria.json(HttpMethod.Patch, path, """{"name":"Mine now"}""").status, "only Admins rename")
        assertEquals(HttpStatusCode.NotFound, fixture.gina.json(HttpMethod.Patch, path, """{"name":"Mine now"}""").status, "a guest can't even see the workspace's settings")
    }

    @Test
    fun adminsSetTheIconMembersSeeItEveryoneElseDoesnt() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspaceA = fixture.workspaceA
        val iconPath = SyncApi.workspaceIconPath(workspaceA)
        val upload = prepared(0xFF336699.toInt())
        suspend fun io.hiki.server.accounts.Browser.putIcon(bytes: ByteArray) = request(HttpMethod.Put, iconPath) {
            contentType(ContentType.Application.OctetStream)
            setBody(bytes)
        }

        assertEquals(HttpStatusCode.NotFound, fixture.admin.request(HttpMethod.Get, iconPath).status, "no icon yet")
        assertEquals(HttpStatusCode.Forbidden, fixture.maria.putIcon(upload).status, "an Editor isn't an Admin")
        assertTrue("needsWorkspaceAdmin" in fixture.maria.lastBody)
        assertEquals(HttpStatusCode.NotFound, fixture.gina.putIcon(upload).status, "a guest isn't a member")
        assertEquals(HttpStatusCode.NotFound, fixture.felix.putIcon(upload).status, "an outsider isn't listed")
        assertEquals(HttpStatusCode.UnprocessableEntity, fixture.admin.putIcon("<svg/>".encodeToByteArray()).status)
        assertTrue(ImageRefusals.SVG in fixture.admin.lastBody)
        assertEquals(HttpStatusCode.UnprocessableEntity, fixture.admin.putIcon(ByteArray(2 * 1024 * 1024)).status)
        assertTrue(ImageRefusals.TOO_LARGE in fixture.admin.lastBody && "2097152" in fixture.admin.lastBody, fixture.admin.lastBody)

        assertEquals(HttpStatusCode.OK, fixture.admin.putIcon(upload).status, fixture.admin.lastBody)
        val icon = assertNotNull(json.decodeFromString(WorkspaceMetadata.serializer(), fixture.admin.lastBody).icon)
        assertEquals("$iconPath?v=${icon.hash}", icon.url)

        // Members and guests get it (and in their workspace list); outsiders get 404.
        val served = fixture.maria.request(HttpMethod.Get, icon.url)
        assertEquals(HttpStatusCode.OK, served.status)
        assertEquals("image/png", served.headers[HttpHeaders.ContentType])
        assertEquals("nosniff", served.headers["X-Content-Type-Options"])
        assertTrue("immutable" in served.headers[HttpHeaders.CacheControl]!!)
        assertEquals("default-src 'none'; sandbox", served.headers["Content-Security-Policy"])
        fixture.maria.request(HttpMethod.Get, SyncApi.WORKSPACES_PATH)
        assertEquals(icon, json.decodeFromString(WorkspacesResponse.serializer(), fixture.maria.lastBody).workspaces.single { it.id == workspaceA }.icon)
        val servedToGuest = fixture.gina.request(HttpMethod.Get, icon.url)
        assertEquals(HttpStatusCode.OK, servedToGuest.status, "a guest of A sees A's icon, as they see its name")
        assertEquals("image/png", servedToGuest.headers[HttpHeaders.ContentType])
        fixture.gina.request(HttpMethod.Get, SyncApi.WORKSPACES_PATH)
        assertEquals(icon, json.decodeFromString(WorkspacesResponse.serializer(), fixture.gina.lastBody).workspaces.single { it.id == workspaceA }.icon)
        assertEquals(HttpStatusCode.OK, fixture.gina.request(HttpMethod.Get, SyncApi.workspacePath(workspaceA)).status)
        val forGuest = json.decodeFromString(WorkspaceMetadata.serializer(), fixture.gina.lastBody)
        assertEquals("guest", forGuest.relation)
        assertEquals(icon, forGuest.icon)
        assertEquals(HttpStatusCode.NotFound, fixture.felix.request(HttpMethod.Get, icon.url).status)
        assertEquals(HttpStatusCode.NotFound, fixture.felix.request(HttpMethod.Get, SyncApi.workspacePath(workspaceA)).status)

        // A guest of A gets no other workspace's icon: Felix's B (where Gina has nothing) answers 404 for the icon and
        // the metadata, and B's icon reference is in none of Gina's answers. Maria (a member of A) isn't listed in B either.
        val iconPathB = SyncApi.workspaceIconPath(fixture.workspaceB)
        val uploadedB = fixture.felix.request(HttpMethod.Put, iconPathB) {
            contentType(ContentType.Application.OctetStream)
            setBody(prepared(0xFF993366.toInt()))
        }
        assertEquals(HttpStatusCode.OK, uploadedB.status, fixture.felix.lastBody)
        val iconB = assertNotNull(json.decodeFromString(WorkspaceMetadata.serializer(), fixture.felix.lastBody).icon)
        assertEquals(HttpStatusCode.NotFound, fixture.gina.request(HttpMethod.Get, iconB.url).status)
        assertEquals(HttpStatusCode.NotFound, fixture.gina.request(HttpMethod.Get, iconPathB).status)
        assertEquals(HttpStatusCode.NotFound, fixture.gina.request(HttpMethod.Get, SyncApi.workspacePath(fixture.workspaceB)).status)
        assertTrue(iconB.hash !in fixture.gina.lastBody)
        fixture.gina.request(HttpMethod.Get, SyncApi.WORKSPACES_PATH)
        assertTrue(fixture.workspaceB !in fixture.gina.lastBody && iconB.hash !in fixture.gina.lastBody, fixture.gina.lastBody)
        assertEquals(HttpStatusCode.NotFound, fixture.maria.request(HttpMethod.Get, iconB.url).status)

        // Removing it brings the initials back.
        assertEquals(HttpStatusCode.OK, fixture.admin.request(HttpMethod.Delete, iconPath).status)
        assertNull(json.decodeFromString(WorkspaceMetadata.serializer(), fixture.admin.lastBody).icon)
        assertEquals(HttpStatusCode.NotFound, fixture.maria.request(HttpMethod.Get, icon.url).status)
    }
}
