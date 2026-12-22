package io.hiki.server.security

import io.hiki.core.accounts.ImageRefusals
import io.hiki.core.sync.SyncApi
import io.hiki.server.JsonLimits
import io.hiki.server.SyncSocketsKey
import io.hiki.server.accounts.Browser
import io.hiki.server.accounts.HostedServer
import io.hiki.server.accounts.browser
import io.hiki.server.accounts.firstAdminThroughSetup
import io.hiki.server.images.ImageRules
import io.hiki.server.images.ImageUpload
import io.hiki.core.accounts.SourceImages
import io.hiki.server.images.normalizeImage
import io.hiki.server.redactedPath
import io.hiki.server.workspaces.Workspaces
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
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
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Regression tests of the 2026-11 security review (docs/deploy.md "Security review"), on every target: the native
 * server must survive what crashed it, and every fix stays in place. Findings S1–S9 refer to that section.
 */
class HardeningTest {
    private fun hostedTest(body: suspend ApplicationTestBuilder.(HostedServer, Browser, String) -> Unit) = testApplication {
        val server = HostedServer()
        server.install(this)
        startApplication()
        val admin = browser()
        firstAdminThroughSetup(server, admin)
        assertEquals(HttpStatusCode.OK, admin.request(HttpMethod.Get, SyncApi.WORKSPACES_PATH).status, admin.lastBody)
        val workspaceId = Json.parseToJsonElement(admin.lastBody).jsonObject["workspaces"]!!.jsonArray.first().jsonObject["id"]!!.jsonPrimitive.content
        body(server, admin, workspaceId)
    }

    private suspend fun Browser.postJson(path: String, json: String, headers: Map<String, String> = emptyMap()): HttpResponse =
        request(HttpMethod.Post, path) {
            contentType(ContentType.Application.Json)
            headers.forEach { (name, value) -> this.headers.append(name, value) }
            setBody(json)
        }

    private fun nested(depth: Int, open: String = "[", close: String = "]", inner: String = "") = open.repeat(depth) + inner + close.repeat(depth)

    // ---- S1: deeply nested JSON (a native stack overflow is a crash of the whole server) ----

    @Test
    fun jsonDepthIsMeasuredOutsideStrings() {
        assertFalse(JsonLimits.exceedsJsonDepth("""{"a":[1,2,{"b":[]}]}""", maxDepth = 4))
        assertTrue(JsonLimits.exceedsJsonDepth("""{"a":[1,2,{"b":[]}]}""", maxDepth = 3))
        assertFalse(JsonLimits.exceedsJsonDepth("\"" + "[".repeat(1000) + "\"", maxDepth = 1), "brackets inside a string don't count")
        assertFalse(JsonLimits.exceedsJsonDepth("""{"a":"\"[[[[\\"}""", maxDepth = 1), "escaped quotes keep the string open")
        assertTrue(JsonLimits.exceedsJsonDepth(nested(JsonLimits.MAX_DEPTH + 1)))
        assertFalse(JsonLimits.exceedsJsonDepth(nested(JsonLimits.MAX_DEPTH)))
    }

    @Test
    fun deeplyNestedPushesAreRefusedAndTheServerLivesOn() = hostedTest { _, admin, workspaceId ->
        val operation = """{"formatVersion":1,"operationId":"01933b6e-0000-7000-8000-000000000001","deviceId":"01933b6e-0000-7000-8000-000000000002",""" +
            """"deviceSequence":1,"createdAt":"2026-11-17T00:00:00Z","changes":[{"kind":"savedView.create","savedViewId":"01933b6e-0000-7000-8000-000000000003","view":"""
        // 10,000 levels (20 KB) took the linuxX64 server down with SIGSEGV before the fix.
        for (depth in listOf(10_000, 200_000)) {
            val response = admin.postJson(
                SyncApi.workspaceOperationsPath(workspaceId), """{"operations":[""" + operation + nested(depth) + "}]}]}",
                mapOf(SyncApi.DEVICE_HEADER to "01933b6e-0000-7000-8000-000000000002"),
            )
            assertEquals(HttpStatusCode.BadRequest, response.status, "depth $depth: ${admin.lastBody}")
            assertEquals("invalidBody", errorOf(admin.lastBody))
        }
        for (path in listOf(SyncApi.WORKSPACES_PATH, "${SyncApi.PREFIX}/auth/app/token")) {
            val response = admin.postJson(path, """{"name":""" + nested(100_000, """{"a":""", "}", "1") + "}")
            assertEquals(HttpStatusCode.BadRequest, response.status, "$path: ${admin.lastBody}")
        }
        assertEquals(HttpStatusCode.OK, admin.get(SyncApi.HEALTH_PATH).status, "the server still answers")
    }

    // S2 (an `Upgrade` header relaxed the Origin rule and lifted the body limit) is tested over a real socket in
    // RouteHardeningTest: Ktor's clients refuse to set `Upgrade` by hand.

    // ---- S3, S6: baseline headers everywhere; failures answer a constant body ----

    @Test
    fun everyKindOfResponseCarriesTheBaselineHeaders() = hostedTest { _, admin, workspaceId ->
        val anonymous = browser("192.0.2.77")
        val responses = listOf(
            "health" to anonymous.get(SyncApi.HEALTH_PATH),
            "unknown path" to anonymous.get("/no/such/path"),
            "401" to anonymous.get("${SyncApi.PREFIX}/me"),
            "me" to admin.get("${SyncApi.PREFIX}/me"),
            "workspace" to admin.get(SyncApi.workspacePath(workspaceId)),
            "members" to admin.get("${SyncApi.workspacePath(workspaceId)}/members"),
            "foreign workspace 404" to admin.request(HttpMethod.Get, SyncApi.workspacePath("01933b6e-0000-7000-8000-00000000dead")),
            "page" to admin.get("/account"),
            "403 Origin" to admin.request(HttpMethod.Post, SyncApi.WORKSPACES_PATH) {
                headers.remove(HttpHeaders.Origin)
                headers.append(HttpHeaders.Origin, "https://evil.example")
            },
        )
        for ((label, response) in responses) {
            for (name in listOf("X-Content-Type-Options", "X-Frame-Options", "Referrer-Policy", "Cache-Control", "Content-Security-Policy",
                "Cross-Origin-Resource-Policy", "Permissions-Policy", "Strict-Transport-Security")) {
                assertTrue(response.headers[name] != null, "$label (${response.status}) lacks $name")
            }
            assertEquals("nosniff", response.headers["X-Content-Type-Options"], label)
        }
        for ((label, response) in responses.filter { it.first in setOf("me", "workspace", "members", "401", "foreign workspace 404") }) {
            val cache = response.headers[HttpHeaders.CacheControl].orEmpty()
            assertTrue("no-store" in cache || "private" in cache, "$label must not be cached by shared caches: $cache")
        }
        assertTrue("frame-ancestors 'none'" in admin.get("/account").headers["Content-Security-Policy"].orEmpty())
    }

    @Test
    fun malformedBodiesAreAnsweredWithoutTheExceptionAndTokenPathsStayOutOfTheLog() = hostedTest { _, admin, _ ->
        for (path in listOf("/login", "/reset/SECRETTOKENPATH1234567890123456789012345", "/invite/SECRETTOKENPATH1234567890123456789012345")) {
            val response = admin.request(HttpMethod.Post, path) {
                contentType(ContentType.Application.FormUrlEncoded)
                setBody("password=Hunter2%zz&csrf=%")
            }
            assertEquals(HttpStatusCode.BadRequest, response.status, "$path: ${admin.lastBody}")
            assertEquals("invalidBody", errorOf(admin.lastBody))
            assertFalse("Hunter2" in admin.lastBody || "escape" in admin.lastBody.lowercase(), "the body never echoes the request: ${admin.lastBody}")
        }
        assertEquals("/reset/REDACTED", redactedPath("/reset/SECRETTOKENPATH"))
        assertEquals("/invite/REDACTED", redactedPath("/invite/abc"))
        assertEquals("/setup/REDACTED", redactedPath("/setup/abc"))
        assertEquals("/s/REDACTED/unlock", redactedPath("/s/abc/unlock"))
        assertEquals("/setup/server", redactedPath("/setup/server"))
        assertEquals("/setup/done", redactedPath("/setup/done"))
        assertEquals("/login", redactedPath("/login"))
        // A truncated multipart body (setup step 3's upload) is the client's fault: 400, not 500.
        val truncated = admin.request(HttpMethod.Post, "/setup/server") {
            setBody(io.ktor.http.content.TextContent("--x\r\nbroken", ContentType.MultiPart.FormData.withParameter("boundary", "x")))
        }
        assertEquals(HttpStatusCode.BadRequest, truncated.status, admin.lastBody)
        assertEquals("/api/v1/session", redactedPath("/api/v1/session"))
    }

    // ---- S4, S5: image uploads ----

    @Test
    fun theServerDecodesNoImageFileAndTheClientsCheckThePixelBudgetFirst() {
        // S4's crop and S5's decoder are gone (D1): the server takes only prepared 256 × 256 pixels. A bomb's header
        // is an image file (refused as such, unread), and the clients' own check refuses it before their decoder runs.
        fun pngHeader(width: Int, height: Int): ByteArray {
            val bytes = ByteArray(33)
            byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A).copyInto(bytes)
            bytes[11] = 13
            "IHDR".encodeToByteArray().copyInto(bytes, 12)
            for ((offset, value) in listOf(16 to width, 20 to height)) {
                for (i in 0 until 4) bytes[offset + i] = (value ushr (24 - 8 * i)).toByte()
            }
            return bytes
        }
        val refused = normalizeImage(pngHeader(5000, 5000))
        assertTrue(refused is ImageUpload.Refused && refused.error == ImageRefusals.NOT_PREPARED, "$refused")
        assertEquals(ImageRefusals.TOO_MANY_PIXELS, SourceImages.refusalOf(pngHeader(5000, 5000)))
        assertEquals(ImageRefusals.TOO_MANY_PIXELS, SourceImages.refusalOf(pngHeader(8001, 10)))
        assertEquals(null, SourceImages.refusalOf(pngHeader(4096, 4096)))
        assertTrue(4096L * 4096L == SourceImages.MAX_PIXELS)
        assertTrue(ImageRules.MAX_BYTES >= io.hiki.core.accounts.IconUploadFormat.TOTAL_BYTES)
    }

    // ---- S7: sockets waiting for their first-message credential ----

    @Test
    fun socketsWaitingForTheirCredentialAreCapped() = hostedTest { _, _, _ ->
        val sockets = application.attributes[SyncSocketsKey]
        repeat(8) { assertTrue(sockets.tryBeginPending("203.0.113.1"), "pending socket $it") }
        assertFalse(sockets.tryBeginPending("203.0.113.1"), "a ninth from one network waits its turn")
        assertTrue(sockets.tryBeginPending("203.0.113.2"), "another network is not affected")
        sockets.endPending("203.0.113.1")
        assertTrue(sockets.tryBeginPending("203.0.113.1"))
        // 8 + 1 pending so far; 119 more fill the 128.
        repeat(119) { assertTrue(sockets.tryBeginPending("198.51.100.$it")) }
        assertFalse(sockets.tryBeginPending("192.0.2.200"), "128 server-wide")
    }

    // ---- S9: workspaces per organization (item 14: every new workspace is the server's organization's) ----

    @Test
    fun theOrganizationHoldsAtMostItsLimitOfWorkspaces() = hostedTest { server, admin, _ ->
        val accounts = server.accounts(this)
        val orgId = assertNotNull(accounts.organizations.serverOrganization(), "setup created the organization").id
        // Registry rows stand in for all but the last one (no files: the limit counts the registry).
        repeat(Workspaces.MAX_ORGANIZATION_WORKSPACES - 1) { index ->
            accounts.workspaces.registerOrganization(io.hiki.core.model.newUuidV7(), "W$index", orgId, io.hiki.core.access.OrgAccess.DEFAULT)
        }
        assertEquals(HttpStatusCode.Created, admin.postJson(SyncApi.WORKSPACES_PATH, """{"name":"the last one"}""").status, admin.lastBody)
        assertEquals(HttpStatusCode.Conflict, admin.postJson(SyncApi.WORKSPACES_PATH, """{"name":"one too many"}""").status)
    }

    // ---- S10: unanswered `/login/app` requests (anyone may open one) are removed once they run out ----

    @Test
    fun expiredAppSignInRequestsAreRemoved() = io.hiki.server.accounts.accountsTest {
        val opening = accounts.appSignIn.open("A".repeat(43), "io.hiki:/callback", "Phone", null, null, freshClient())
        assertTrue(opening is io.hiki.server.accounts.AppRequestOpening.Opened, "$opening")
        clock.advance(kotlin.time.Duration.parse("11m"))
        accounts.maintenance()
        val left = accounts.database.transaction { queryOne("SELECT COUNT(*) FROM app_requests") { it.long(0) } }
        assertEquals(0L, left)
    }

    private fun errorOf(body: String): String? =
        runCatching { Json.parseToJsonElement(body).jsonObject["error"]?.jsonPrimitive?.content }.getOrNull()

    @Test
    fun redactionLeavesOrdinaryPathsAlone() {
        assertNull(Regex("REDACTED").find(redactedPath("/api/v1/w/abc/members")))
    }
}
