package io.hiki.server.access

import io.hiki.core.sync.SyncApi
import io.hiki.server.accounts.browser
import io.hiki.server.accounts.signInThroughLogin
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.request.header
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days

/**
 * **A35 suite 8, sessions and CSRF** (M8.4b, with the routes of M8.4a and M8.4b enumerated from the routing tree):
 * every state-changing route refuses a foreign `Origin`; every served form refuses a POST without its CSRF token; every
 * JSON write refuses a form body (a cross-site form can't send JSON); expired and signed-out sessions read nothing on the
 * workspace routes. (Rotated-away app tokens: `AccountRoutesTest.theAppSignsInThroughTheBrowserWithPkce`; login timing:
 * M8.4a's `SignInTest`.)
 */
class SessionLeakTest {
    @Test
    fun everyStateChangingRouteNeedsOurOriginAndEveryFormItsToken() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val routes = routesOf(fixture.builder.application)
        val writes = routes.filter { !it.startsWith("GET ") && !it.startsWith("ANY ") }
        assertTrue(writes.size >= 25, "the enumeration sees the write routes: $writes")
        // JSON APIs: the sync API, and M9.5's `/mcp` (agent keys only; a session cookie gets 401, nothing runs). M9.8: the
        // OAuth token, registration and revocation endpoints are client APIs that never read a cookie (no CSRF token).
        val clientApis = setOf("/oauth/token", "/oauth/register", "/oauth/revoke")
        val isJsonApi = { route: String -> route.substringAfter(' ').let { it.startsWith(SyncApi.PREFIX) || it == "/mcp" || it in clientApis } }
        val problems = ArrayList<String>()
        val fill = { template: String ->
            template.replace("{workspaceId}", fixture.workspaceA).replace("{pageId}", fixture.canaryWorkspace.shared.value)
                .replace("{userId}", fixture.mariaId.value).replace("{id}", "not-a-session").replace("{token}", "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA")
                // M8.6: the admin owns this organization, so its forms reach the CSRF check.
                .replace("{orgId}", fixture.orgId).replace("{typeId}", "0190f0f0-0000-7000-8000-00000000beef").replace("{shareId}", "0190f0f0-0000-7000-8000-00000000cafe")
        }
        // A foreign Origin with the admin's cookie (a malicious page in the admin's browser): 403 before anything runs.
        // M9.8: except the OAuth client APIs, which answer CORS (OAuthCors) because they read no cookie: their answer to
        // a foreign Origin is their own (an OAuth error here), never a cookie's effect (OAuthCorsTest).
        for (route in writes.filter { it.substringAfter(' ') !in clientApis }) {
            val (method, template) = route.split(' ', limit = 2)
            val response = fixture.admin.request(HttpMethod.parse(method), fill(template)) { header(HttpHeaders.Origin, "https://evil.example") }
            if (response.status != HttpStatusCode.Forbidden) problems += "$route with a foreign Origin → ${response.status}"
            val asAdminAccount = fixture.adminAccount.request(HttpMethod.parse(method), fill(template)) { header(HttpHeaders.Origin, "https://evil.example") }
            if (asAdminAccount.status != HttpStatusCode.Forbidden) problems += "$route with a foreign Origin (the admin account) → ${asAdminAccount.status}"
        }
        // Served forms without their CSRF token: 403 formExpired (pre-session forms included). M9.7: a form under /admin is
        // the admin account's or the Owner's (two kinds of viewer, never both): it answers 403 to the one it belongs to,
        // and the generic 404 (or, signing out, a redirect) to the other.
        for (route in writes.filter { !isJsonApi(it) }) {
            val (method, template) = route.split(' ', limit = 2)
            val response = fixture.admin.request(HttpMethod.parse(method), fill(template)) { setBody(FormDataContent(Parameters.Empty)) }
            val status = if (response.status != HttpStatusCode.Forbidden && template.startsWith("/admin/")) {
                fixture.adminAccount.request(HttpMethod.parse(method), fill(template)) { setBody(FormDataContent(Parameters.Empty)) }.status
            } else {
                response.status
            }
            // `/signup` doesn't exist while open sign-up is off (A5, the default): 404, nothing applied.
            val allowed = if (route == "POST /signup") setOf(HttpStatusCode.Forbidden, HttpStatusCode.NotFound) else setOf(HttpStatusCode.Forbidden)
            if (status !in allowed) problems += "$route without a CSRF token → $status: ${fixture.admin.lastBody.take(120)}"
        }
        // JSON writes with a form body (what a cross-site form could send): never applied.
        val signsOut = setOf("POST /api/v1/session/logout", "POST /api/v1/sessions/revoke-others")
        for (route in writes.filter { isJsonApi(it) && !it.startsWith("DELETE ") }.sortedBy { it in signsOut }) {
            val (method, template) = route.split(' ', limit = 2)
            val response = fixture.admin.request(HttpMethod.parse(method), fill(template)) { setBody(FormDataContent(Parameters.build { append("role", "admin"); append("level", "full") })) }
            if (response.status.value < 300 && route != "POST /api/v1/session/logout" && route != "POST /api/v1/sessions/revoke-others") {
                problems += "$route accepted a form body → ${response.status}"
            }
        }
        assertTrue(problems.isEmpty(), problems.joinToString("\n"))
    }

    @Test
    fun expiredAndSignedOutSessionsReadNothing() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val laptop = browser("192.0.2.150")
        signInThroughLogin(laptop, "felix")
        assertEquals(HttpStatusCode.OK, laptop.workspaceFeed(fixture.workspaceB).status)
        val loggedOut = laptop.request(HttpMethod.Post, "${SyncApi.PREFIX}/session/logout") { contentType(ContentType.Application.Json); setBody("{}") }
        assertEquals(HttpStatusCode.OK, loggedOut.status)
        // The web app's Sign out (this JSON route from its fetch): the browser's cookie is cleared too, as by POST /logout.
        val cleared = loggedOut.headers.getAll(HttpHeaders.SetCookie).orEmpty()
        assertTrue(cleared.any { it.contains("hiki_session=;") && "Max-Age=0" in it }, "$cleared")
        for (path in listOf(SyncApi.workspaceFeedPath(fixture.workspaceB), SyncApi.WORKSPACES_PATH, SyncApi.workspaceMembersPath(fixture.workspaceB))) {
            assertEquals(HttpStatusCode.Unauthorized, laptop.request(HttpMethod.Get, path).status, path)
            assertEquals(emptyList(), fixture.leaks(laptop.lastBody, { false }), path)
        }
        fixture.server.clock.advance(8.days)
        assertEquals(HttpStatusCode.Unauthorized, fixture.felix.workspaceFeed(fixture.workspaceB).status, "idle for 8 days: expired (A3)")
        assertTrue("\"reason\":\"expired\"" in fixture.felix.lastBody, fixture.felix.lastBody)
        assertEquals(emptyList(), fixture.leaks(fixture.felix.lastBody, { false }))
    }
}
