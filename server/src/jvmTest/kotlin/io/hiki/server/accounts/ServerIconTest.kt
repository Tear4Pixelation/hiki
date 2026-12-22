package io.hiki.server.accounts

import io.hiki.core.accounts.ImageRefusals
import io.hiki.core.sync.SyncApi
import io.hiki.server.freshDataDirectory
import io.hiki.server.prepareDataDirectory
import io.hiki.server.images.ImageUpload
import io.hiki.server.images.IconFixtures
import io.ktor.client.statement.readRawBytes
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * The server image (ui-login.md "Server image"; deploy.md D1): the browser prepares the pixels, the server checks them,
 * writes its own PNG, stores and serves it; image files are never decoded here.
 */
class ServerIconTest {
    private fun image(width: Int, height: Int, paint: (x: Int, y: Int) -> Color): BufferedImage =
        BufferedImage(width, height, BufferedImage.TYPE_INT_RGB).apply { for (y in 0 until height) for (x in 0 until width) setRGB(x, y, paint(x, y).rgb) }

    private fun encode(image: BufferedImage, format: String): ByteArray = ByteArrayOutputStream().also { ImageIO.write(image, format, it) }.toByteArray()

    private fun halves(width: Int = 200, height: Int = 100) = image(width, height) { x, _ -> if (x < width / 2) Color.RED else Color.BLUE }

    /** What hiki.js and hiki-admin.js post: 256 × 256 RGBA pixels as `HIKIRGBA`, red left and blue right. */
    private fun prepared(): ByteArray = IconFixtures.halves

    private fun chunkNames(png: ByteArray): List<String> = IconFixtures.chunks(png).map { it.first }

    private fun store() = ServerIconStore(freshDataDirectory().also(::prepareDataDirectory))

    @Test
    fun svgIsRefused() {
        val svg = """<?xml version="1.0"?><svg xmlns="http://www.w3.org/2000/svg"><script>alert(1)</script></svg>""".encodeToByteArray()
        assertEquals(ImageRefusals.SVG, assertIs<ImageUpload.Refused>(store().save(svg)).error)
        assertEquals("Use a PNG, JPEG or WebP image (that was an SVG)", iconRefusalMessage(ImageUpload.Refused(ImageRefusals.SVG), svg.size.toLong()))
    }

    @Test
    fun polyglotsAndImageFilesAreRefused() {
        val html = "<html><script>alert(document.cookie)</script></html>".encodeToByteArray()
        assertEquals(ImageRefusals.UNDECODABLE, assertIs<ImageUpload.Refused>(store().save(prepared() + html)).error)
        assertEquals(ImageRefusals.NOT_PREPARED, assertIs<ImageUpload.Refused>(store().save(encode(halves(), "png") + html)).error)
        assertEquals(ImageRefusals.NOT_PREPARED, assertIs<ImageUpload.Refused>(store().save(encode(halves(), "jpeg"))).error, "a JPEG as it is")
        assertTrue("JavaScript" in iconRefusalMessage(ImageUpload.Refused(ImageRefusals.NOT_PREPARED), 0))
        assertIs<ImageUpload.Accepted>(store().save(prepared()), "the prepared pixels without the tail are fine")
    }

    @Test
    fun anOversizedUploadAndOversizeDimensionsAreRefusedUnread() {
        val big = ByteArray(1024 * 1024 + 1).also { prepared().copyInto(it) }
        val refused = assertIs<ImageUpload.Refused>(store().save(big))
        assertEquals(ImageRefusals.TOO_LARGE, refused.error)
        assertEquals("That file is 2.4 MB. Use an image up to 1 MB", iconRefusalMessage(ImageUpload.Refused(ImageRefusals.TOO_LARGE, 2_400_000), 0))
        assertEquals(ImageRefusals.TOO_MANY_PIXELS, assertIs<ImageUpload.Refused>(store().save(IconFixtures.withHeader(9000, 9000, pixelBytes = 0))).error)
    }

    @Test
    fun theStoredPngIsTheServersOwn() {
        val accepted = assertIs<ImageUpload.Accepted>(store().save(prepared()))
        assertEquals(listOf("IHDR", "IDAT", "IEND"), chunkNames(accepted.png), "no metadata chunk")
        val decoded = ImageIO.read(ByteArrayInputStream(accepted.png))
        assertEquals(256, decoded.width)
        assertEquals(256, decoded.height)
        assertEquals(Color.RED.rgb, decoded.getRGB(20, 128))
        assertEquals(Color.BLUE.rgb, decoded.getRGB(235, 128))
    }

    private fun hostedTest(body: suspend ApplicationTestBuilder.(HostedServer) -> Unit) = testApplication {
        val server = HostedServer()
        server.install(this)
        startApplication()
        body(server)
    }

    @Test
    fun setupStepThreeUploadsTheImageAndTheServerServesIt() = hostedTest { server ->
        val browser = browser()
        firstAdminThroughSetup(server, browser)
        browser.get("/setup/server")
        val tooBig = browser.postMultipart("/setup/server", mapOf("serverName" to "Hiki at home"), "huge.png", ByteArray(2_400_000))
        assertEquals(HttpStatusCode.UnprocessableEntity, tooBig.status, "the body limit lets a large image reach the form")
        assertTrue("That file is 2.4 MB. Use an image up to 1 MB" in browser.lastBody, browser.lastBody.take(200))
        assertTrue("value=\"Hiki at home\"" in browser.lastBody, "the name is kept")
        browser.postMultipart("/setup/server", mapOf("serverName" to "Hiki at home"), "logo.svg", "<svg xmlns=\"http://www.w3.org/2000/svg\"/>".encodeToByteArray())
        assertTrue("Use a PNG, JPEG or WebP image (that was an SVG)" in browser.lastBody)
        // Without the page's script the file arrives as it is: refused, with what to do.
        val raw = browser.postMultipart("/setup/server", mapOf("serverName" to "Hiki at home"), "photo.jpg", encode(halves(), "jpeg"))
        assertEquals(HttpStatusCode.UnprocessableEntity, raw.status)
        assertTrue("turn on JavaScript" in browser.lastBody, browser.lastBody.take(300))
        val done = browser.postMultipart("/setup/server", mapOf("serverName" to "Hiki at home", "dailyBackups" to "true"), "icon.hikirgba", prepared())
        assertEquals("/setup/done", done.headers[HttpHeaders.Location], browser.lastBody.take(300))
        // /health and the page avatars name it by hash.
        browser.get(SyncApi.HEALTH_PATH)
        val icon = Json.parseToJsonElement(browser.lastBody).jsonObject["icon"]!!.jsonObject
        val hash = icon["hash"]!!.jsonPrimitive.content
        assertEquals("/server-icon?v=$hash", icon["url"]!!.jsonPrimitive.content)
        browser.get("/setup/done")
        assertTrue("<div class=\"av img\"><img src=\"/server-icon?v=$hash\" alt=\"\"></div>" in browser.lastBody)
        val anonymous = browser("192.0.2.200")
        val served = anonymous.get("/server-icon?v=$hash")
        assertEquals(HttpStatusCode.OK, served.status)
        assertEquals("image/png", served.headers[HttpHeaders.ContentType])
        assertEquals("nosniff", served.headers["X-Content-Type-Options"])
        assertEquals("default-src 'none'; sandbox", served.headers["Content-Security-Policy"])
        assertEquals("inline; filename=\"server-icon.png\"", served.headers[HttpHeaders.ContentDisposition])
        assertEquals("public, max-age=31536000, immutable", served.headers[HttpHeaders.CacheControl])
        assertEquals(hash, io.hiki.server.crypto.sha256(served.readRawBytes()).let { bytes -> bytes.joinToString("") { "%02x".format(it) } })
        val plain = anonymous.get("/server-icon")
        assertEquals("public, max-age=300", plain.headers[HttpHeaders.CacheControl])
        assertEquals(HttpStatusCode.NotModified, anonymous.get("/server-icon") { headers.append(HttpHeaders.IfNoneMatch, "\"$hash\"") }.status)
        assertTrue(java.io.File(server.config.dataDirectory, SERVER_ICON_FILE_NAME).isFile, "in the data directory (and so in backups)")
        // Remove from step 3.
        browser.get("/setup/server")
        assertTrue("Current image" in browser.lastBody && "name=\"iconAction\" value=\"remove\"" in browser.lastBody)
        assertEquals("/setup/server", browser.postMultipart("/setup/server", mapOf("iconAction" to "remove")).headers[HttpHeaders.Location])
        assertEquals(HttpStatusCode.NotFound, anonymous.get("/server-icon").status)
        val audit = runBlocking { server.accounts(this@hostedTest).admin.auditEvents(actionPrefix = "server.iconChanged") }
        assertEquals(2, audit.size, "uploaded, removed")
    }

    @Test
    fun theAdminEndpointNeedsAFreshPasswordAndWritesTheAuditLog() = hostedTest { server ->
        val browser = browser()
        firstAdminThroughSetup(server, browser)
        browser.get("/account")
        val csrf = browser.csrf
        val ok = browser.postMultipart("/admin/server-icon", emptyMap(), "icon.hikirgba", prepared(), csrf = csrf)
        assertEquals(HttpStatusCode.OK, ok.status, browser.lastBody)
        assertTrue("\"url\":\"/server-icon?v=" in browser.lastBody)
        assertEquals(HttpStatusCode.Forbidden, browser.postMultipart("/admin/server-icon", emptyMap(), "icon.hikirgba", prepared(), csrf = "wrong").status)
        server.clock.advance(11.minutes)
        browser.get("/account")
        val stale = browser.postMultipart("/admin/server-icon", emptyMap(), "icon.hikirgba", prepared(), csrf = browser.csrf)
        assertEquals(HttpStatusCode.Forbidden, stale.status)
        assertTrue("reauthRequired" in browser.lastBody)
        browser.get("/reauth?next=%2Faccount")
        browser.post("/reauth", mapOf("password" to GOOD_PASSWORD, "next" to "/account"))
        val removed = browser.request(HttpMethod.Delete, "/admin/server-icon") { headers.append("Hiki-CSRF-Token", csrf) }
        assertEquals(HttpStatusCode.OK, removed.status, browser.lastBody)
        assertEquals("{}", browser.lastBody, "no icon (identity JSON leaves nulls out)")
        val member = browser("192.0.2.201")
        val accounts = server.accounts(this)
        val admin = accounts.userByUsername("admin")!!
        val (_, link) = (accounts.admin.createAccount("mira", "Mira", ServerRole.User, Actor.Person(admin.id, null)) as AdminResult.Done).value
        member.get(link.path)
        member.post(link.path, mapOf("displayName" to "Mira", "password" to GOOD_PASSWORD, "confirm" to GOOD_PASSWORD))
        member.get("/account")
        assertEquals(HttpStatusCode.NotFound, member.postMultipart("/admin/server-icon", emptyMap(), "icon.hikirgba", prepared(), csrf = member.csrf).status, "not an admin: 404")
        val events = accounts.admin.auditEvents(actionPrefix = "server.iconChanged")
        assertEquals(2, events.size)
        assertNotNull(events.firstOrNull { "removed" in it.detailJson })
    }
}
