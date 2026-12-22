package io.hiki.server.accounts

import io.hiki.core.accounts.ImageRefusals
import io.hiki.core.sync.SyncApi
import io.hiki.server.images.IconFixtures
import io.hiki.server.images.ImageFixtures
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * Workspace icons through the route, on every target (deploy.md D1): the prepared `HIKIRGBA` pixels become the server's
 * own 256 × 256 PNG, served as an image that never runs; image files, SVG, polyglots and malformed or oversized
 * headers are refused and nothing is stored.
 */
class WorkspaceIconUploadTest {
    private fun hostedTest(body: suspend ApplicationTestBuilder.(Browser, String) -> Unit) = testApplication {
        val server = HostedServer()
        server.install(this)
        startApplication()
        val admin = browser()
        firstAdminThroughSetup(server, admin)
        assertEquals(HttpStatusCode.OK, admin.request(HttpMethod.Get, SyncApi.WORKSPACES_PATH).status, admin.lastBody)
        val workspaceId = Json.parseToJsonElement(admin.lastBody).jsonObject["workspaces"]!!.jsonArray.first().jsonObject["id"]!!.jsonPrimitive.content
        body(admin, workspaceId)
    }

    private suspend fun Browser.putIcon(workspaceId: String, image: ByteArray) = request(HttpMethod.Put, SyncApi.workspaceIconPath(workspaceId)) {
        contentType(ContentType.Application.OctetStream)
        setBody(image)
    }

    @Test
    fun aPreparedUploadIsStoredAndServedAsTheServersOwnPng() = hostedTest { admin, workspaceId ->
        assertEquals(HttpStatusCode.OK, admin.putIcon(workspaceId, IconFixtures.halves).status, admin.lastBody)
        val served = admin.request(HttpMethod.Get, SyncApi.workspaceIconPath(workspaceId))
        assertEquals(HttpStatusCode.OK, served.status)
        val png = served.bodyAsBytes()
        assertEquals(256, IconFixtures.width(png))
        assertEquals(256, IconFixtures.height(png))
        assertEquals(listOf("IHDR", "IDAT", "IEND"), IconFixtures.chunks(png).map { it.first }, "a fresh PNG, no metadata")
        assertEquals(ContentType.Image.PNG, served.contentType()?.withoutParameters())
        assertEquals("nosniff", served.headers["X-Content-Type-Options"])
        assertEquals("default-src 'none'; sandbox", served.headers["Content-Security-Policy"], "opened as a page, it runs nothing")
        assertEquals("inline; filename=\"icon.png\"", served.headers[HttpHeaders.ContentDisposition])
    }

    @Test
    fun aMultipartUploadWorksToo() = hostedTest { admin, workspaceId ->
        val response = admin.request(HttpMethod.Put, SyncApi.workspaceIconPath(workspaceId)) {
            setBody(
                MultiPartFormDataContent(
                    formData {
                        append("icon", IconFixtures.halves, Headers.build {
                            append(HttpHeaders.ContentType, "application/octet-stream")
                            append(HttpHeaders.ContentDisposition, "filename=\"icon.hikirgba\"")
                        })
                    },
                ),
            )
        }
        assertEquals(HttpStatusCode.OK, response.status, admin.lastBody)
    }

    @Test
    fun imageFilesSvgPolyglotsAndBadHeadersAreRefused() = hostedTest { admin, workspaceId ->
        val html = "<html><script>alert(1)</script></html>".encodeToByteArray()
        val refusals = listOf(
            Triple("SVG", """<svg xmlns="http://www.w3.org/2000/svg"><script>alert(1)</script></svg>""".encodeToByteArray(), ImageRefusals.SVG),
            Triple("a PNG as it is", ImageFixtures.png, ImageRefusals.NOT_PREPARED),
            Triple("a JPEG as it is", ImageFixtures.jpegExif, ImageRefusals.NOT_PREPARED),
            Triple("a WebP as it is", ImageFixtures.webpLossy, ImageRefusals.NOT_PREPARED),
            Triple("a GIF", ImageFixtures.gif, ImageRefusals.NOT_PREPARED),
            Triple("PNG polyglot", ImageFixtures.png + html, ImageRefusals.NOT_PREPARED),
            Triple("prepared polyglot", IconFixtures.halves + html, ImageRefusals.UNDECODABLE),
            Triple("wrong magic", "HIKIRGBX".encodeToByteArray() + IconFixtures.halves.copyOfRange(8, IconFixtures.halves.size), ImageRefusals.UNSUPPORTED_TYPE),
            Triple("malformed header", "HIKIRGBA".encodeToByteArray() + byteArrayOf(1), ImageRefusals.UNDECODABLE),
            Triple("oversize dimensions", IconFixtures.withHeader(4096, 4096, pixelBytes = 0), ImageRefusals.TOO_MANY_PIXELS),
            Triple("truncated pixels", IconFixtures.halves.copyOf(IconFixtures.halves.size - 4), ImageRefusals.UNDECODABLE),
        )
        for ((label, image, expected) in refusals) {
            assertEquals(HttpStatusCode.UnprocessableEntity, admin.putIcon(workspaceId, image).status, "$label: ${admin.lastBody}")
            val error = Json.parseToJsonElement(admin.lastBody).jsonObject["error"]?.jsonPrimitive?.content
            assertEquals(expected, assertNotNull(error, admin.lastBody), label)
        }
        assertEquals(HttpStatusCode.NotFound, admin.request(HttpMethod.Get, SyncApi.workspaceIconPath(workspaceId)).status, "nothing was stored")
    }
}
