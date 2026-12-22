package io.hiki.server

import io.hiki.core.sync.SyncApi
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.parameters
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Every local-server check of docs/operations.md §8 and PROTOTYPE.md §4.6 on the Ktor test host. */
class SecurityTest {
    private val emptyPush = """{"operations":[]}"""

    private fun ApplicationTestBuilder.startServer(): TestServer {
        val server = TestServer()
        application { hikiModule(server.config) }
        return server
    }

    @Test
    fun missingOrWrongTokenIsUnauthorized() = testApplication {
        val server = startServer()
        val anonymous = testClient(null)
        for (path in listOf(SyncApi.OPERATIONS_PATH, SyncApi.FEED_PATH, SYNC_HEALTH_PATH)) {
            val response = anonymous.get(path)
            assertEquals(HttpStatusCode.Unauthorized, response.status, path)
            assertEquals("Bearer", response.headers[HttpHeaders.WWWAuthenticate])
        }
        assertEquals(HttpStatusCode.Unauthorized, anonymous.pushRaw(emptyPush).status)
        val wrong = testClient(null) { header(HttpHeaders.Authorization, "Bearer ${server.token}x") }
        assertEquals(HttpStatusCode.Unauthorized, wrong.get(SYNC_HEALTH_PATH).status)
        val wrongScheme = testClient(null) { header(HttpHeaders.Authorization, "Basic ${server.token}") }
        assertEquals(HttpStatusCode.Unauthorized, wrongScheme.get(SYNC_HEALTH_PATH).status)
        assertEquals(HttpStatusCode.OK, testClient(server).get(SYNC_HEALTH_PATH).status)
        assertEquals(HttpStatusCode.OK, anonymous.get(SyncApi.HEALTH_PATH).status, "health needs no token")
    }

    @Test
    fun tokenInTheQueryStringIsIgnored() = testApplication {
        val server = startServer()
        val anonymous = testClient(null)
        for (name in listOf("token", "access_token", "authorization")) {
            assertEquals(HttpStatusCode.Unauthorized, anonymous.get(SYNC_HEALTH_PATH + "?$name=${server.token}").status)
        }
    }

    @Test
    fun foreignHostIsForbiddenEvenWithTheToken() = testApplication {
        val server = startServer()
        for (host in listOf("evil.example:$DEFAULT_PORT", "localhost:1", "localhost", "127.0.0.1", "[::1]:$DEFAULT_PORT", "0.0.0.0:$DEFAULT_PORT")) {
            val response = testClient(server, host = host).get(SYNC_HEALTH_PATH)
            assertEquals(HttpStatusCode.Forbidden, response.status, host)
        }
        for (host in listOf("127.0.0.1:$DEFAULT_PORT", "localhost:$DEFAULT_PORT")) {
            assertEquals(HttpStatusCode.OK, testClient(server, host = host).get(SYNC_HEALTH_PATH).status, host)
        }
    }

    @Test
    fun foreignOriginIsForbiddenForStateChangingRequests() = testApplication {
        val server = startServer()
        val client = testClient(server)
        for (origin in listOf("https://evil.example", "http://localhost:1", "null", "http://localhost.evil.example:$DEFAULT_PORT")) {
            assertEquals(HttpStatusCode.Forbidden, client.pushRaw(emptyPush) { header(HttpHeaders.Origin, origin) }.status, origin)
        }
        for (origin in listOf("http://localhost:$DEFAULT_PORT", "http://127.0.0.1:$DEFAULT_PORT")) {
            assertEquals(HttpStatusCode.OK, client.pushRaw(emptyPush) { header(HttpHeaders.Origin, origin) }.status, origin)
        }
        assertEquals(HttpStatusCode.OK, client.pushRaw(emptyPush).status, "no Origin with a bearer token")
        // Reads are not state-changing: a foreign Origin header alone is not refused (the token still is required).
        assertEquals(HttpStatusCode.OK, client.get(SYNC_HEALTH_PATH) { header(HttpHeaders.Origin, "https://evil.example") }.status)
    }

    @Test
    fun loginPageIsPlainHtmlAndSetsAStrictHttpOnlyCookie() = testApplication {
        val server = startServer()
        val browser = testClient(null)
        val page = browser.get("/login")
        assertEquals(HttpStatusCode.OK, page.status)
        assertTrue(page.contentType()?.match(ContentType.Text.Html) == true)
        val html = page.bodyAsText()
        assertTrue("<form method=\"post\" action=\"/login\">" in html)
        assertTrue("autocomplete=\"current-password\"" in html)
        assertFalse("<script" in html)
        assertTrue(page.headers["Content-Security-Policy"]!!.startsWith("default-src 'none'"))

        val wrong = browser.login("not the token")
        assertEquals(HttpStatusCode.Unauthorized, wrong.status)
        assertEquals(null, wrong.headers[HttpHeaders.SetCookie])

        val signedIn = browser.login(server.token)
        assertEquals(HttpStatusCode.SeeOther, signedIn.status)
        val cookie = assertNotNull(signedIn.headers[HttpHeaders.SetCookie])
        assertTrue(cookie.startsWith("$SESSION_COOKIE="))
        assertTrue("HttpOnly" in cookie && "SameSite=Strict" in cookie && "Path=/" in cookie, cookie)
        assertFalse("Secure" in cookie, "plain http on localhost")
        val sessionCookie = cookie.substringBefore(";")
        assertFalse(server.token in sessionCookie, "the session id is not the token")

        val withSession = testClient(null) { header(HttpHeaders.Cookie, sessionCookie) }
        assertEquals(HttpStatusCode.OK, withSession.get(SYNC_HEALTH_PATH).status)
        assertEquals(HttpStatusCode.OK, withSession.get("/").status)
        // A cookie-authenticated write needs our Origin (CSRF): without it, or with a foreign one, it is refused.
        assertEquals(HttpStatusCode.Forbidden, withSession.pushRaw(emptyPush).status)
        assertEquals(HttpStatusCode.Forbidden, withSession.pushRaw(emptyPush) { header(HttpHeaders.Origin, "https://evil.example") }.status)
        assertEquals(HttpStatusCode.OK, withSession.pushRaw(emptyPush) { header(HttpHeaders.Origin, "http://localhost:$DEFAULT_PORT") }.status)

        val forged = testClient(null) { header(HttpHeaders.Cookie, "$SESSION_COOKIE=forged") }
        assertEquals(HttpStatusCode.Unauthorized, forged.get(SYNC_HEALTH_PATH).status)
    }

    @Test
    fun loginIsThrottledAfterRepeatedFailures() = testApplication {
        val server = startServer()
        val browser = testClient(null)
        repeat(10) { assertEquals(HttpStatusCode.Unauthorized, browser.login("wrong $it").status) }
        assertEquals(HttpStatusCode.TooManyRequests, browser.login("wrong again").status)
        assertEquals(HttpStatusCode.TooManyRequests, browser.login(server.token).status, "even the right token waits")
    }

    @Test
    fun loginFromAForeignOriginIsForbidden() = testApplication {
        val server = startServer()
        val response = testClient(null).submitForm("/login", parameters { append("token", server.token) }) {
            header(HttpHeaders.Origin, "https://evil.example")
        }
        assertEquals(HttpStatusCode.Forbidden, response.status)
    }

    @Test
    fun oversizedBodiesAreRefusedBeforeDecoding() = testApplication {
        val server = startServer()
        val client = testClient(server)
        assertEquals(HttpStatusCode.PayloadTooLarge, client.pushRaw(" ".repeat(SyncApi.MAX_BODY_BYTES.toInt() + 1)).status)
        val login = testClient(null).post("/login") {
            contentType(ContentType.Application.FormUrlEncoded)
            setBody("token=" + "x".repeat(SyncApi.MAX_BODY_BYTES.toInt() + 1))
        }
        assertEquals(HttpStatusCode.PayloadTooLarge, login.status)
        assertEquals(server.token.length, 43)
    }

    @Test
    fun tokensAreLongRandomAndStable() {
        val server = TestServer()
        assertEquals(server.token, loadOrCreateAccessToken(server.config.dataDirectory).token, "read back, not regenerated")
        assertTrue(server.token.all { it.isLetterOrDigit() || it == '-' || it == '_' }, "base64url")
        assertEquals(100, List(100) { generateSecret() }.toSet().size)
    }

    @Test
    fun dataDirectoriesAreNeverRelative() {
        assertEquals("/data/xdg/hiki", linuxDataDirectory("/data/xdg/", "/home/someone"))
        assertEquals("/home/someone/.local/share/hiki", linuxDataDirectory(null, "/home/someone"))
        assertEquals("/home/someone/.local/share/hiki", linuxDataDirectory("relative/xdg", "/home/someone"), "XDG ignores relative")
        assertFailsWith<IllegalArgumentException> { linuxDataDirectory(null, null) }
        assertFailsWith<IllegalArgumentException> { linuxDataDirectory("", "relative") }
        assertEquals("C:\\Users\\someone\\AppData\\Roaming\\Hiki", windowsDataDirectory("C:\\Users\\someone\\AppData\\Roaming"))
        assertFailsWith<IllegalArgumentException> { windowsDataDirectory(null) }
        assertFailsWith<IllegalArgumentException> { ServerConfig(dataDirectory = "./hiki-data") }
        assertFailsWith<IllegalArgumentException> { ServerConfig(dataDirectory = "hiki-data") }
        assertTrue(isAbsolutePath(defaultDataDirectory()))
    }

    private suspend fun io.ktor.client.HttpClient.login(token: String): HttpResponse =
        submitForm("/login", parameters { append("token", token) }) {
            header(HttpHeaders.Origin, "http://localhost:$DEFAULT_PORT")
        }
}
