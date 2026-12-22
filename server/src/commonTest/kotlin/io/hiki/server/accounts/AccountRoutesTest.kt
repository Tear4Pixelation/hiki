package io.hiki.server.accounts

import io.hiki.core.operations.CoreProtocol
import io.hiki.core.sync.SyncApi
import io.hiki.server.FEED_READER
import io.hiki.server.HOSTED_ADMIN_COOKIE
import io.hiki.server.HOSTED_SESSION_COOKIE
import io.hiki.server.SyncServiceKey
import io.hiki.server.WorkspacesKey
import io.hiki.server.TestServer
import io.hiki.server.TOKEN_FILE_NAME
import io.hiki.server.createPage
import io.hiki.server.TestDevice
import io.hiki.server.hikiModule
import io.hiki.server.push
import io.hiki.server.testClient
import io.hiki.server.crypto.Base32
import io.hiki.server.crypto.Totp
import io.hiki.server.crypto.sha256
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.encodeURLParameter
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The served identity pages and the identity API of hosted mode on the Ktor test host (accounts.md §11.3, §11.4). */
class AccountRoutesTest {
    private val firefox = "Mozilla/5.0 (X11; Linux x86_64; rv:146.0) Gecko/20100101 Firefox/146.0"

    private fun hostedTest(body: suspend ApplicationTestBuilder.(HostedServer) -> Unit) = testApplication {
        val server = HostedServer()
        server.install(this)
        startApplication()
        body(server)
    }

    /** The signed-in user's first workspace (`GET /api/v1/workspaces`, which creates the personal one on first use). */
    private suspend fun Browser.firstWorkspaceId(bearerToken: String? = null): String? {
        val response = request(HttpMethod.Get, SyncApi.WORKSPACES_PATH) { if (bearerToken != null) header(HttpHeaders.Authorization, "Bearer $bearerToken") }
        if (response.status != HttpStatusCode.OK) return null
        return json(lastBody)["workspaces"]!!.jsonArray.firstOrNull()?.jsonObject?.get("id")?.jsonPrimitive?.content
    }

    /** The feed of [workspaceId] (default: the user's first workspace); a failing workspace list answers for itself. */
    private suspend fun Browser.feed(workspaceId: String? = null, bearerToken: String? = null): HttpResponse {
        val id = workspaceId ?: firstWorkspaceId(bearerToken)
            ?: return request(HttpMethod.Get, SyncApi.WORKSPACES_PATH) { if (bearerToken != null) header(HttpHeaders.Authorization, "Bearer $bearerToken") }
        return request(HttpMethod.Get, SyncApi.workspaceFeedPath(id)) {
            if (bearerToken != null) header(HttpHeaders.Authorization, "Bearer $bearerToken")
            header(SyncApi.DEVICE_HEADER, FEED_READER.value)
            header(CoreProtocol.OPS_VERSION_HEADER, CoreProtocol.OPS_VERSION.toString())
        }
    }

    private suspend fun Browser.bearer(method: HttpMethod, path: String, token: String, json: String? = null): HttpResponse = request(method, path) {
        header(HttpHeaders.Authorization, "Bearer $token")
        if (json != null) {
            contentType(ContentType.Application.Json)
            setBody(json)
        }
    }

    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

    @Test
    fun beforeSetupEverythingAsksForSetup() = hostedTest { server ->
        val browser = browser()
        val health = json(browser.get(SyncApi.HEALTH_PATH).also { assertEquals(HttpStatusCode.OK, it.status) }.let { browser.lastBody })
        assertEquals("hosted", health["mode"]!!.jsonPrimitive.content)
        assertEquals("true", health["setupRequired"]!!.jsonPrimitive.content)
        assertEquals(CoreProtocol.OPS_VERSION, health["opsVersion"]!!.jsonPrimitive.int)
        // 21: OPS-20 clients can't read feeds with Block.textState (FEED_COMPATIBLE_SINCE); they are told to update.
        assertEquals(21, health["minOpsVersion"]!!.jsonPrimitive.int)
        assertTrue(health["minOpsVersion"]!!.jsonPrimitive.int >= CoreProtocol.FEED_COMPATIBLE_SINCE)
        assertEquals("hiki.test", health["name"]!!.jsonPrimitive.content)
        assertNotNull(health["version"])
        for (path in listOf(SyncApi.FEED_PATH, "${SyncApi.PREFIX}/me", "${SyncApi.PREFIX}/sessions")) {
            val response = browser.get(path)
            assertEquals(HttpStatusCode.ServiceUnavailable, response.status, path)
            assertTrue("setupRequired" in browser.lastBody, browser.lastBody)
        }
        assertEquals(HttpStatusCode.ServiceUnavailable, browser.get("/login").status)
        assertTrue("set up yet" in browser.lastBody, browser.lastBody)
        assertNotNull(server.announcedSetupPath)
        assertFalse(SystemFileSystem.exists(Path(server.config.dataDirectory, TOKEN_FILE_NAME)), "hosted mode creates no access token")
    }

    /**
     * M9.7 (ui-admin-merged.md §5): step 1 creates the admin account, signed in with its own cookie scoped to `/admin`
     * (`__Secure-`: `__Host-` needs `Path=/`); step 2 the first person's own account, the Owner, with the host-only
     * session cookie. The admin account's cookie reaches nothing outside `/admin`.
     */
    @Test
    fun setupCreatesTheAdminAccountThenTheOwnerEachWithItsOwnCookie() = hostedTest { server ->
        val browser = browser()
        val setupPath = server.announcedSetupPath!!
        assertEquals(HttpStatusCode.OK, browser.get(setupPath).status)
        assertTrue("Create the admin account" in browser.lastBody, browser.lastBody)
        assertEquals("same-origin", browser.get(setupPath).headers["Referrer-Policy"], "no Referer to other sites; Origin still sent with posts")
        val created = browser.post(setupPath, mapOf("username" to "root", "password" to GOOD_PASSWORD, "confirm" to GOOD_PASSWORD))
        assertEquals(HttpStatusCode.SeeOther, created.status, browser.lastBody)
        assertEquals("/admin/account/2fa?flow=admin-setup", created.headers[HttpHeaders.Location])
        val setCookies = created.headers.getAll(HttpHeaders.SetCookie)!!
        assertTrue(setCookies.none { it.startsWith("$HOSTED_SESSION_COOKIE=") }, "no session cookie for the admin account: $setCookies")
        val adminCookie = assertNotNull(setCookies.firstOrNull { it.startsWith("$HOSTED_ADMIN_COOKIE=") })
        val adminAttributes = adminCookie.split(';').map { it.trim() }
        for (attribute in listOf("Path=/admin", "Secure", "HttpOnly", "SameSite=Lax")) assertTrue(attribute in adminAttributes, "$attribute in $adminCookie")
        assertFalse(adminAttributes.any { it.startsWith("Domain", ignoreCase = true) })
        // The admin account syncs nothing, even if its secret came in the session cookie.
        val adminSecret = adminCookie.substringBefore(';').substringAfter('=')
        val smuggled = browser("192.0.2.78")
        smuggled.cookies[HOSTED_SESSION_COOKIE] = adminSecret
        assertEquals(HttpStatusCode.Unauthorized, smuggled.get("${SyncApi.PREFIX}/me").status)
        assertTrue("adminAccountOnly" in smuggled.lastBody, smuggled.lastBody)
        // The 2FA offer (Skip), then step 2: every admin page waits for the Owner.
        assertEquals(HttpStatusCode.OK, browser.get("/admin/account/2fa?flow=admin-setup").status)
        assertTrue("Skip for now" in browser.lastBody && "Step 1 of 3" in browser.lastBody, browser.lastBody)
        assertEquals("/admin/account/owner", browser.get("/admin").headers[HttpHeaders.Location], "no state without an Owner")
        browser.get("/admin/account/owner")
        assertTrue("Your own account" in browser.lastBody && "Skip" !in browser.lastBody, "step 2 has no skip")
        val owner = browser.post("/admin/account/owner", mapOf("displayName" to "Jan", "username" to "jan", "password" to GOOD_PASSWORD, "confirm" to GOOD_PASSWORD))
        assertEquals(HttpStatusCode.SeeOther, owner.status, browser.lastBody)
        assertEquals("/setup/server", owner.headers[HttpHeaders.Location])
        val cookie = assertNotNull(owner.headers.getAll(HttpHeaders.SetCookie)!!.firstOrNull { it.startsWith("$HOSTED_SESSION_COOKIE=") })
        val attributes = cookie.split(';').map { it.trim() }
        for (attribute in listOf("Path=/", "Secure", "HttpOnly", "SameSite=Lax")) assertTrue(attribute in attributes, "$attribute in $cookie")
        assertFalse(attributes.any { it.startsWith("Domain", ignoreCase = true) }, "__Host- cookies have no Domain")
        assertEquals(HttpStatusCode.OK, browser.feed().status, "the Owner syncs")
        assertEquals(HttpStatusCode.OK, browser.get("/setup/server").status, "step 3 is the Owner's")
        assertEquals("false", json(browser.get(SyncApi.HEALTH_PATH).let { browser.lastBody })["setupRequired"]!!.jsonPrimitive.content)
        val again = browser("192.0.2.77")
        assertEquals(HttpStatusCode.NotFound, again.get(setupPath).status, "a setup link works once")
        assertEquals(HttpStatusCode.OK, again.get("/login").status)
    }

    /**
     * The served pages say `Referrer-Policy: same-origin` (header and meta), not ui-login.md's earlier `no-referrer`:
     * under `no-referrer` a browser serializes a form post's `Origin` as `null` (Fetch, "serialize a request origin"),
     * and the Origin rule refuses that. Here the post is sent as a browser sends it under the served policy: `Origin`
     * is the public origin and the only `Referer` is this server's own page.
     */
    @Test
    fun aFormPostSentAsABrowserDoesUnderTheServedReferrerPolicyPassesTheOriginCheck() = hostedTest { server ->
        firstAdminThroughSetup(server, browser())
        val page = browser("192.0.2.31")
        val policy = assertNotNull(page.get("/login").headers["Referrer-Policy"])
        assertEquals("same-origin", policy, "no Referer to other sites, yet Origin is sent with posts")
        assertTrue("""name="referrer" content="same-origin"""" in page.lastBody, "the meta says the same")
        val browserOrigin = if (policy == "no-referrer") "null" else TEST_ORIGIN
        val signedIn = page.post(
            "/login",
            mapOf("username" to "admin", "password" to GOOD_PASSWORD),
            originHeader = browserOrigin,
            extraHeaders = mapOf(HttpHeaders.Referrer to "$TEST_ORIGIN/login"),
        )
        assertEquals(HttpStatusCode.SeeOther, signedIn.status, page.lastBody)
        assertTrue(signedIn.headers.getAll(HttpHeaders.SetCookie).orEmpty().any { it.startsWith("$HOSTED_SESSION_COOKIE=") }, "signed in")

        // What no-referrer would have made the browser send: `Origin: null`, refused.
        val underNoReferrer = browser("192.0.2.32")
        underNoReferrer.get("/login")
        val refused = underNoReferrer.post("/login", mapOf("username" to "admin", "password" to GOOD_PASSWORD), originHeader = "null")
        assertEquals(HttpStatusCode.Forbidden, refused.status)
        assertTrue("forbiddenOrigin" in underNoReferrer.lastBody, underNoReferrer.lastBody)
    }

    @Test
    fun anUpgradedLocalServerKeepsItsWorkspaceAndRetiresTheToken() {
        val local = TestServer()
        var workspaceId = ""
        testApplication {
            application { hikiModule(local.config) }
            val client = testClient(local)
            client.push(TestDevice().operation(createPage(title = "Kept page")))
            workspaceId = application.attributes[SyncServiceKey].workspaceId
        }
        val hosted = HostedServer()
        val config = hosted.config.copy(dataDirectory = local.config.dataDirectory)
        var setupPath: String? = null
        testApplication {
            application { hikiModule(config, announce = { setupPath = Regex("/setup/[A-Za-z0-9_-]+").find(it)?.value }, tuning = AccountsTuning(CHEAP_COST, hosted.clock)) }
            startApplication()
            assertEquals(listOf(workspaceId), application.attributes[WorkspacesKey].registry.files.list(), "same workspace id, now workspaces/<id>.db (A12)")
            val browser = browser()
            assertEquals(HttpStatusCode.ServiceUnavailable, browser.bearer(HttpMethod.Get, SyncApi.FEED_PATH, local.token).status, "setup first")
            browser.get(setupPath!!)
            browser.post(setupPath!!, mapOf("username" to "root", "password" to GOOD_PASSWORD, "confirm" to GOOD_PASSWORD))
            // M9.7: the workspace becomes the first person's own account's (setup step 2), never the admin account's.
            browser.get("/admin/account/owner")
            assertTrue("already holds a workspace" in browser.lastBody, browser.lastBody)
            browser.post("/admin/account/owner", mapOf("username" to "jan", "displayName" to "Jan", "password" to GOOD_PASSWORD, "confirm" to GOOD_PASSWORD))
            assertFalse(SystemFileSystem.exists(Path(config.dataDirectory, TOKEN_FILE_NAME)))
            assertTrue(SystemFileSystem.exists(Path(config.dataDirectory, OLD_TOKEN_FILE_NAME)), "server-token is renamed (A12 (22))")
            val tokenClient = browser("192.0.2.200")
            assertEquals(HttpStatusCode.Unauthorized, tokenClient.bearer(HttpMethod.Get, SyncApi.FEED_PATH, local.token).status, "the old token stops working")
            assertEquals(workspaceId, browser.firstWorkspaceId(), "the migrated workspace is the first admin's (A12 (21))")
            val feed = browser.feed(workspaceId)
            assertEquals(HttpStatusCode.OK, feed.status)
            assertTrue("Kept page" in browser.lastBody, "every row is still there")
        }
    }

    @Test
    fun signInCantTellUnknownUsersFromWrongPasswords() = hostedTest { server ->
        firstAdminThroughSetup(server, browser())
        val stranger = browser("198.51.100.20")
        val unknown = signInThroughLogin(stranger, "nobody", "some password here")
        val unknownBody = stranger.lastBody.replace(Regex("""name="csrf" value="[^"]+""""), "")
        val wrong = signInThroughLogin(stranger, "admin", "some password here")
        val wrongBody = stranger.lastBody.replace(Regex("""name="csrf" value="[^"]+""""), "").replace("value=\"admin\"", "value=\"nobody\"")
        assertEquals(HttpStatusCode.Unauthorized, unknown.status)
        assertEquals(unknown.status, wrong.status)
        assertEquals(unknownBody, wrongBody, "one answer for both, apart from echoing the typed username")
        assertTrue("Username or password is incorrect." in unknownBody, unknownBody)
        assertTrue(stranger.setCookies.none { it.startsWith(HOSTED_SESSION_COOKIE) })
    }

    @Test
    fun formsNeedTheirTokenAndOurOrigin() = hostedTest { server ->
        firstAdminThroughSetup(server, browser())
        val browser = browser("198.51.100.21")
        browser.get("/login")
        val fields = mapOf("username" to "admin", "password" to GOOD_PASSWORD)
        assertEquals(HttpStatusCode.Forbidden, browser.post("/login", fields, csrf = null).status, "no token")
        assertEquals(HttpStatusCode.Forbidden, browser.post("/login", fields, csrf = "forged").status, "a wrong token")
        browser.get("/login")
        val foreign = Browser(createClient { followRedirects = false }, "198.51.100.21", origin = "https://evil.example")
        foreign.cookies.putAll(browser.cookies)
        foreign.lastBody = browser.lastBody
        assertEquals(HttpStatusCode.Forbidden, foreign.post("/login", fields).status, "a foreign Origin")
        assertEquals(HttpStatusCode.SeeOther, browser.post("/login", fields).status)
        val signedIn = browser
        signedIn.get("/account")
        assertEquals(HttpStatusCode.Forbidden, signedIn.post("/logout", emptyMap(), csrf = "forged").status, "session forms need the session's token")
        signedIn.get("/account")
        assertEquals(HttpStatusCode.Forbidden, signedIn.post("/logout", emptyMap(), withOrigin = false).status, "a cookie-carrying post needs Origin")
    }

    @Test
    fun theNetworkLimitAnswers429WithRetryAfter() = hostedTest { server ->
        firstAdminThroughSetup(server, browser())
        val attacker = browser("203.0.113.66")
        // Guesses at unknown names: the per-account delay (A4) stays out of it; only the network bucket runs dry.
        repeat(10) { assertEquals(HttpStatusCode.Unauthorized, signInThroughLogin(attacker, "user$it", "guess number $it").status) }
        val limited = signInThroughLogin(attacker, "admin", GOOD_PASSWORD)
        assertEquals(HttpStatusCode.TooManyRequests, limited.status)
        assertTrue(limited.headers[HttpHeaders.RetryAfter]!!.toInt() in 1..60)
        assertEquals(HttpStatusCode.SeeOther, signInThroughLogin(browser("203.0.114.66"), "admin", GOOD_PASSWORD).status, "other networks sign in")
    }

    @Test
    fun twoFactorEnrolmentAndSignInThroughThePages() = hostedTest { server ->
        val browser = browser()
        firstAdminThroughSetup(server, browser)
        assertEquals(HttpStatusCode.OK, browser.get("/account/2fa?flow=setup").status)
        assertTrue("Set up now" in browser.lastBody && "Skip for now" in browser.lastBody, "step 2 offers 2FA first")
        assertEquals(HttpStatusCode.OK, browser.get("/account/2fa?flow=setup&step=scan").status, "setup counts as a fresh password entry")
        assertTrue("<svg viewBox=\"0 0 " in browser.lastBody, "the QR code, inline")
        val key = assertNotNull(Regex("""id="totpkey" data-copy-text="([A-Z2-7]+)"""").find(browser.lastBody)).groupValues[1]
        val secret = Base32.decode(key)!!
        fun code() = Totp.codeAt(secret, Totp.stepAt(server.clock.now().epochSeconds))
        val confirmed = browser.post("/account/2fa", mapOf("code" to code(), "setup" to "1"))
        assertEquals(HttpStatusCode.OK, confirmed.status, browser.lastBody)
        assertEquals(10, Regex("<div><i>\\d+</i>[A-Z2-7]{4}-[A-Z2-7]{4}-[A-Z2-7]{4}-[A-Z2-7]{4}</div>").findAll(browser.lastBody).count())
        server.clock.advance(30.seconds)

        val laptop = browser("192.0.2.30")
        val passwordStep = signInThroughLogin(laptop, "admin", GOOD_PASSWORD)
        assertEquals("/login/2fa", passwordStep.headers[HttpHeaders.Location])
        val challengeCookie = laptop.setCookies.last { it.startsWith("__Host-hiki_2fa=") }
        assertTrue("HttpOnly" in challengeCookie && "SameSite=Strict" in challengeCookie && "Secure" in challengeCookie, challengeCookie)
        assertTrue(laptop.setCookies.none { it.startsWith(HOSTED_SESSION_COOKIE) }, "no session before the second factor")
        laptop.get("/login/2fa")
        assertTrue("@admin" in laptop.lastBody)
        val usedCode = code()
        assertEquals(HttpStatusCode.SeeOther, laptop.post("/login/2fa", mapOf("code" to usedCode)).status)
        assertEquals(HttpStatusCode.OK, laptop.feed().status)

        val phone = browser("192.0.2.31")
        signInThroughLogin(phone, "admin", GOOD_PASSWORD)
        phone.get("/login/2fa")
        assertEquals(HttpStatusCode.Unauthorized, phone.post("/login/2fa", mapOf("code" to usedCode)).status, "a replayed code")
        assertTrue("That code didn’t work. Type the newest one" in phone.lastBody)
    }

    @Test
    fun signingOutRevokesAndTheSessionExplainsWhy() = hostedTest { server ->
        val browser = browser()
        firstAdminThroughSetup(server, browser)
        val sessionCookie = browser.cookies[HOSTED_SESSION_COOKIE]!!
        browser.get("/account")
        val signedOut = browser.post("/logout", emptyMap())
        assertEquals("/login?m=signedOut", signedOut.headers[HttpHeaders.Location])
        assertTrue(signedOut.headers.getAll(HttpHeaders.SetCookie)!!.any { it.startsWith("$HOSTED_SESSION_COOKIE=;") && "Max-Age=0" in it })
        val stale = browser("192.0.2.40").also { it.cookies[HOSTED_SESSION_COOKIE] = sessionCookie }
        assertEquals(HttpStatusCode.Unauthorized, stale.feed().status)
        val body = json(stale.lastBody)
        assertEquals("sessionRevoked", body["error"]!!.jsonPrimitive.content)
        assertEquals("revokedByUser", body["reason"]!!.jsonPrimitive.content)
    }

    /**
     * G-W1: a web request pinned to another user than its session cookie's (`Hiki-Expect-User`, sent by the web app's
     * tab of that user) is refused with 401 `sessionRevoked`, reason `anotherAccount` (even with the reasons switched
     * off), on the account API and the authenticated routes alike; the session itself stays valid.
     */
    @Test
    fun aRequestPinnedToAnotherUserIsRefusedNotServed() = hostedTest { server ->
        val browser = browser()
        firstAdminThroughSetup(server, browser)
        browser.request(HttpMethod.Get, "${SyncApi.PREFIX}/me")
        val adminId = json(browser.lastBody)["id"]!!.jsonPrimitive.content
        val workspaceId = assertNotNull(browser.firstWorkspaceId())
        server.accounts(this).sessions.explainEndedSessions = false
        val anotherAccount = """{"error":"sessionRevoked","reason":"anotherAccount"}"""
        for (path in listOf("${SyncApi.PREFIX}/me", SyncApi.WORKSPACES_PATH, SyncApi.workspacePath(workspaceId))) {
            val refused = browser.request(HttpMethod.Get, path) { header(SyncApi.EXPECT_USER_HEADER, "u-someone-else") }
            assertEquals(HttpStatusCode.Unauthorized, refused.status, path)
            assertEquals(anotherAccount, browser.lastBody, path)
            assertEquals(HttpStatusCode.OK, browser.request(HttpMethod.Get, path) { header(SyncApi.EXPECT_USER_HEADER, adminId) }.status, path)
            assertEquals(HttpStatusCode.OK, browser.request(HttpMethod.Get, path).status, "$path unpinned")
        }
        val feed = browser.request(HttpMethod.Get, SyncApi.workspaceFeedPath(workspaceId)) {
            header(SyncApi.EXPECT_USER_HEADER, "u-someone-else")
            header(SyncApi.DEVICE_HEADER, FEED_READER.value)
            header(CoreProtocol.OPS_VERSION_HEADER, CoreProtocol.OPS_VERSION.toString())
        }
        assertEquals(HttpStatusCode.Unauthorized, feed.status)
        assertEquals(anotherAccount, browser.lastBody)
        // The query parameter pins only socket upgrades; on a plain request it means nothing.
        assertEquals(HttpStatusCode.OK, browser.request(HttpMethod.Get, "${SyncApi.PREFIX}/me?${SyncApi.EXPECT_USER_PARAMETER}=u-someone-else").status)
    }

    @Test
    fun revokingAnotherDeviceNamesTheRevokingDevice() = hostedTest { server ->
        firstAdminThroughSetup(server, browser())
        val phone = browser("192.0.2.51")
        signInThroughLogin(phone, "admin")
        phone.request(HttpMethod.Get, "${SyncApi.PREFIX}/session")
        val phoneSessionId = json(phone.lastBody)["sessionId"]!!.jsonPrimitive.content
        val desk = browser("192.0.2.50").also { it.userAgent = firefox }
        signInThroughLogin(desk, "admin")
        desk.request(HttpMethod.Get, "${SyncApi.PREFIX}/sessions")
        assertTrue("\"current\":true" in desk.lastBody && "Firefox on Linux" in desk.lastBody, desk.lastBody)
        desk.get("/account")
        assertEquals(HttpStatusCode.SeeOther, desk.post("/account/sessions/$phoneSessionId/revoke", emptyMap()).status)
        assertEquals(HttpStatusCode.Unauthorized, phone.request(HttpMethod.Get, "${SyncApi.PREFIX}/me").status)
        val body = json(phone.lastBody)
        assertEquals("revokedByUser", body["reason"]!!.jsonPrimitive.content)
        assertEquals("Firefox on Linux", body["endedByDevice"]!!.jsonPrimitive.content, "ui-login.md question 8")
        desk.get("/account")
        assertEquals(HttpStatusCode.NotFound, desk.post("/account/sessions/$phoneSessionId/revoke", emptyMap()).status, "already gone reads as not found")
        server.accounts(this).sessions.explainEndedSessions = false
        phone.request(HttpMethod.Get, "${SyncApi.PREFIX}/me")
        assertEquals("""{"error":"sessionRevoked"}""", phone.lastBody, "the switch off: the bare code")
    }

    @Test
    fun theAppSignsInThroughTheBrowserWithPkce() = hostedTest { server ->
        firstAdminThroughSetup(server, browser())
        val verifier = "x".repeat(64)
        val challenge = base64Url.encode(sha256(verifier.encodeToByteArray()))
        val redirect = "http://127.0.0.1:43123/callback"
        val browser = browser("192.0.2.60")
        val opened = browser.get("/login/app?challenge=$challenge&redirect=${redirect.encodeURLParameter()}&device=jan-thinkpad&state=st4te")
        val requestPath = assertNotNull(opened.headers[HttpHeaders.Location])
        assertTrue(requestPath.startsWith("/login/app?request="), requestPath)
        val toLogin = browser.get(requestPath)
        assertEquals("/login?next=" + requestPath.encodeURLParameter(), toLogin.headers[HttpHeaders.Location])
        browser.get(toLogin.headers[HttpHeaders.Location]!!)
        assertTrue("Hiki on jan-thinkpad" in browser.lastBody, "the login page names the app")
        val signedIn = browser.post("/login", mapOf("username" to "admin", "password" to GOOD_PASSWORD, "next" to requestPath))
        assertEquals(requestPath, signedIn.headers[HttpHeaders.Location])
        val confirm = browser.get(requestPath)
        assertEquals(HttpStatusCode.OK, confirm.status)
        val policy = confirm.headers["Content-Security-Policy"]!!
        assertTrue("form-action 'self' http://127.0.0.1:43123;" in policy, policy)
        assertTrue("frame-ancestors 'none'" in policy)
        val requestId = requestPath.substringAfter("request=")
        val approved = browser.post("/login/app/confirm", mapOf("request" to requestId, "action" to "approve"))
        val callback = assertNotNull(approved.headers[HttpHeaders.Location])
        assertTrue(callback.startsWith("$redirect?code=") && callback.endsWith("&state=st4te"), callback)
        val code = callback.substringAfter("code=").substringBefore('&')

        val app = browser("192.0.2.61")
        val wrong = app.request(HttpMethod.Post, "${SyncApi.PREFIX}/auth/app/token") {
            contentType(ContentType.Application.Json)
            setBody("""{"code":"nope","verifier":"$verifier","redirect":"$redirect"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, wrong.status)
        assertTrue("invalidGrant" in app.lastBody)
        val exchanged = app.request(HttpMethod.Post, "${SyncApi.PREFIX}/auth/app/token") {
            contentType(ContentType.Application.Json)
            setBody("""{"code":"$code","verifier":"$verifier","redirect":"$redirect"}""")
        }
        assertEquals(HttpStatusCode.OK, exchanged.status, app.lastBody)
        val tokens = json(app.lastBody)
        val token = tokens["token"]!!.jsonPrimitive.content
        assertEquals("admin", tokens["user"]!!.jsonObject["username"]!!.jsonPrimitive.content)
        assertEquals(HttpStatusCode.OK, app.bearer(HttpMethod.Get, "${SyncApi.PREFIX}/me", token).status)
        assertEquals("false", json(app.lastBody)["twoFactor"]!!.jsonPrimitive.content)
        val feed = app.feed(bearerToken = token)
        assertEquals(HttpStatusCode.OK, feed.status, "the app syncs with its bearer token")
        val session = app.bearer(HttpMethod.Get, "${SyncApi.PREFIX}/session", token)
        assertEquals("App", json(app.lastBody)["kind"]!!.jsonPrimitive.content, "${session.status}")

        assertEquals(HttpStatusCode.OK, app.bearer(HttpMethod.Post, "${SyncApi.PREFIX}/session/rotate", token).status)
        val rotated = json(app.lastBody)["token"]!!.jsonPrimitive.content
        assertEquals(HttpStatusCode.OK, app.bearer(HttpMethod.Get, "${SyncApi.PREFIX}/me", token).status, "the old token works for 60 s")
        assertEquals(HttpStatusCode.OK, app.feed(bearerToken = rotated).status, "the new token syncs")
        server.clock.advance(61.seconds)
        assertEquals(HttpStatusCode.Unauthorized, app.bearer(HttpMethod.Get, "${SyncApi.PREFIX}/me", token).status)
        assertEquals("possibleTheft", json(app.lastBody)["reason"]!!.jsonPrimitive.content)
        assertEquals(HttpStatusCode.Unauthorized, app.bearer(HttpMethod.Get, "${SyncApi.PREFIX}/me", rotated).status, "the whole session ended")
        assertEquals(HttpStatusCode.Unauthorized, app.feed(bearerToken = rotated).status, "and its workspace routes (A35 suite 8)")
        assertEquals(HttpStatusCode.Unauthorized, app.feed(bearerToken = token).status)
        assertEquals(HttpStatusCode.Gone, browser.get(requestPath).status, "the request was used")
    }

    @Test
    fun theSessionsApiListsAndRevokesOwnSessionsOnly() = hostedTest { server ->
        val admin = browser()
        firstAdminThroughSetup(server, admin)
        val other = browser("192.0.2.70")
        signInThroughLogin(other, "admin")
        admin.request(HttpMethod.Get, "${SyncApi.PREFIX}/sessions")
        val sessions = Json.parseToJsonElement(admin.lastBody).jsonObject["sessions"]!!.toString()
        val otherId = Regex(""""sessionId":"([^"]+)","kind":"Browser","deviceName":"[^"]*","createdAt":\d+,"lastSeenAt":\d+,"ipPrefix":"[^"]*","current":false""").find(sessions)!!.groupValues[1]
        assertEquals(HttpStatusCode.NotFound, admin.request(HttpMethod.Delete, "${SyncApi.PREFIX}/sessions/not-a-session").status)
        assertEquals(HttpStatusCode.OK, admin.request(HttpMethod.Delete, "${SyncApi.PREFIX}/sessions/$otherId").status)
        assertEquals(HttpStatusCode.Unauthorized, other.feed().status)
        signInThroughLogin(other, "admin")
        assertEquals(HttpStatusCode.OK, admin.request(HttpMethod.Post, "${SyncApi.PREFIX}/sessions/revoke-others").status)
        assertEquals(1, json(admin.lastBody)["revoked"]!!.jsonPrimitive.int)
        assertEquals(HttpStatusCode.OK, admin.request(HttpMethod.Post, "${SyncApi.PREFIX}/session/logout").status)
        assertEquals(HttpStatusCode.Unauthorized, admin.feed().status)
        assertEquals(HttpStatusCode.Unauthorized, browser("192.0.2.71").request(HttpMethod.Get, "${SyncApi.PREFIX}/me").status, "no credential")
    }

    @Test
    fun aUserWithoutTheWorkspaceGetsNotFound() = hostedTest { server ->
        val adminBrowser = browser()
        firstAdminThroughSetup(server, adminBrowser)
        val adminWorkspace = assertNotNull(adminBrowser.firstWorkspaceId())
        val accounts = server.accounts(this)
        val admin = accounts.userByUsername("admin")!!
        val invite = (accounts.admin.createInvite(InvitePayload(), actor = Actor.Person(admin.id, null)) as AdminResult.Done).value
        val newcomer = browser("192.0.2.80")
        newcomer.get(invite.path)
        val joined = newcomer.post(invite.path, mapOf("username" to "felix", "displayName" to "Felix", "password" to GOOD_PASSWORD, "confirm" to GOOD_PASSWORD))
        assertEquals("/account/2fa?flow=join", joined.headers[HttpHeaders.Location])
        assertEquals(HttpStatusCode.NotFound, newcomer.feed(adminWorkspace).status, "404, never 403 (A4, proposal (93))")
        val ownWorkspace = assertNotNull(newcomer.firstWorkspaceId(), "every user gets a personal workspace (A9)")
        assertTrue(ownWorkspace != adminWorkspace)
        assertEquals(HttpStatusCode.OK, newcomer.feed(ownWorkspace).status)
        assertEquals(HttpStatusCode.OK, newcomer.request(HttpMethod.Get, "${SyncApi.PREFIX}/me").status, "but the account works")
    }

    @Test
    fun dangerousPagesAskForThePasswordAgainAfterTenMinutes() = hostedTest { server ->
        val browser = browser()
        firstAdminThroughSetup(server, browser)
        server.clock.advance(11.minutes)
        val sent = browser.get("/account/2fa")
        assertEquals("/reauth?next=%2Faccount%2F2fa", sent.headers[HttpHeaders.Location])
        browser.follow(sent)
        assertEquals(HttpStatusCode.Unauthorized, browser.post("/reauth", mapOf("password" to "not my password", "next" to "/account/2fa")).status)
        val confirmed = browser.post("/reauth", mapOf("password" to GOOD_PASSWORD, "next" to "/account/2fa"))
        assertEquals("/account/2fa", confirmed.headers[HttpHeaders.Location])
        assertEquals(HttpStatusCode.OK, browser.get("/account/2fa").status)
        assertTrue("id=\"totpkey\"" in browser.lastBody)
    }

    @Test
    fun resetSignupAndInvitePagesRefuseWhatTheyShould() = hostedTest { server ->
        firstAdminThroughSetup(server, browser())
        val accounts = server.accounts(this)
        val admin = accounts.userByUsername("admin")!!
        val actor = Actor.Person(admin.id, null)
        val reset = (accounts.admin.createResetLink(admin.id, actor) as AdminResult.Done).value
        val visitor = browser("192.0.2.90")
        assertEquals(HttpStatusCode.OK, visitor.get(reset.path).status)
        assertEquals(HttpStatusCode.UnprocessableEntity, visitor.post(reset.path, mapOf("password" to "a fresh long passphrase", "confirm" to "something else")).status)
        assertTrue("The passwords don’t match" in visitor.lastBody)
        val done = visitor.post(reset.path, mapOf("password" to "a fresh long passphrase", "confirm" to "a fresh long passphrase"))
        assertEquals("/login?m=passwordReset&login_hint=admin", done.headers[HttpHeaders.Location])
        assertEquals(HttpStatusCode.NotFound, visitor.get(reset.path).status)
        assertEquals(HttpStatusCode.NotFound, visitor.get("/invite/not-a-token").status)
        assertEquals(HttpStatusCode.NotFound, visitor.get("/signup").status, "sign-up is off: the generic 404")
        accounts.admin.updateSettings(actor, signupOpen = true)
        assertEquals(HttpStatusCode.OK, visitor.get("/signup").status)
        val taken = visitor.post("/signup", mapOf("username" to "admin", "displayName" to "Me", "password" to GOOD_PASSWORD, "confirm" to GOOD_PASSWORD))
        assertEquals(HttpStatusCode.Conflict, taken.status)
        assertTrue("That username is taken<" in visitor.lastBody)
    }

    @Test
    fun servedPagesCarryTheirSecurityHeadersAndOnlyTheHashedScript() = hostedTest { server ->
        val browser = browser()
        firstAdminThroughSetup(server, browser)
        for (path in listOf("/account", "/account/password", "/account/2fa?flow=setup", "/setup/server", "/setup/done", "/welcome")) {
            val response = browser.get(path)
            assertEquals(HttpStatusCode.OK, response.status, path)
            val policy = response.headers["Content-Security-Policy"]!!
            val imageSources = if (path == "/setup/server") "img-src 'self' blob:" else "img-src 'self';"
            assertEquals(
                "default-src 'none'; script-src ${AuthAssets.scriptSource}; style-src 'self'; font-src 'self'; ${imageSources.removeSuffix(";")}; " +
                    "form-action 'self'; frame-ancestors 'none'; base-uri 'none'",
                policy, path,
            )
            assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
            assertEquals("DENY", response.headers["X-Frame-Options"])
            val scripts = Regex("<script[^>]*>").findAll(browser.lastBody).map { it.value }.toList()
            assertEquals(listOf("""<script src="${AuthAssets.script.path}" integrity="${AuthAssets.scriptIntegrity}">"""), scripts, "one script, by hash, nothing inline")
            assertFalse(Regex("""\sstyle=""").containsMatchIn(browser.lastBody), "no inline styles ($path)")
            assertFalse(Regex("""\son[a-z]+=""").containsMatchIn(browser.lastBody), "no inline handlers ($path)")
        }
        val anonymous = browser("192.0.2.95")
        assertEquals("/login?next=%2Faccount", anonymous.get("/account").headers[HttpHeaders.Location])
        assertEquals("/login", anonymous.get("/").headers[HttpHeaders.Location])
    }

    @Test
    fun localModeHasNoAccountRoutes() = testApplication {
        val local = TestServer()
        application { hikiModule(local.config) }
        val client = testClient(local)
        val health = Json.parseToJsonElement(client.get(SyncApi.HEALTH_PATH).bodyAsText()).jsonObject
        assertEquals("local", health["mode"]!!.jsonPrimitive.content)
        assertNull(health["name"])
        assertEquals(HttpStatusCode.NotFound, client.get("${SyncApi.PREFIX}/me").status)
        assertEquals(HttpStatusCode.NotFound, client.get("/setup/anything").status)
    }
}
