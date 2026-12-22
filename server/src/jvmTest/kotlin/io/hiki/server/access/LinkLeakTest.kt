package io.hiki.server.access

import io.hiki.core.access.AccessLevel
import io.hiki.core.access.LinkId
import io.hiki.core.access.PrincipalFacts
import io.hiki.core.access.Subject
import io.hiki.core.access.UserId
import io.hiki.core.access.WorkspaceSettings
import io.hiki.core.access.resolveAll
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.sync.SyncApi
import io.hiki.server.LinkServiceKey
import io.hiki.server.TestDevice
import io.hiki.server.accounts.Browser
import io.hiki.server.accounts.TestClock
import io.hiki.server.accounts.browser
import io.hiki.server.createBlock
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * **Link holders never receive what they may not view** (M8.5; docs/accounts.md A24, A25, A35; the user's top rule).
 * On [HostedCanaryFixture]'s canary workspace A, the owner (`admin`) creates real share links through the API:
 *
 * - an **anonymous view link** (Anyone, View) on `shared`;
 * - an **anonymous edit link with a password** on `sharedChild`;
 * - a **signed-in view link** (Signed-in users) on `shared`, opened by `otto` (no other access) and kept;
 *
 * and every response a holder gets (the gate, the scoped app's JSON, feeds, pushes, every other route, the socket) is
 * searched for every canary core's oracle doesn't allow for exactly that link's subjects. Revoked and expired links
 * stop at once (feeds, the gate, sockets); the gate's throttle holds; View as never shows more than the real principal;
 * tokens appear only in the `/s/<token>` path and the creator's own answers, never in logs, audit events, redirects
 * or cookies.
 */
class LinkLeakTest {
    private class CreatedLink(val linkId: String, val token: String, val url: String)

    private suspend fun Browser.createLink(workspaceId: String, pageId: PageId, audience: String, level: String, password: String? = null, expiresAt: Long? = null): CreatedLink {
        val passwordField = password?.let { ""","password":"$it"""" }.orEmpty()
        val expiryField = expiresAt?.let { ""","expiresAt":$it""" }.orEmpty()
        val response = json(
            HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/$workspaceId/links",
            """{"target":{"kind":"page","id":"${pageId.value}"},"audience":"$audience","level":"$level"$passwordField$expiryField}""",
        )
        assertEquals(HttpStatusCode.Created, response.status, lastBody)
        val body = Json.parseToJsonElement(lastBody).jsonObject
        val url = body["url"]!!.jsonPrimitive.content
        return CreatedLink(body["link"]!!.jsonObject["linkId"]!!.jsonPrimitive.content, url.substringAfterLast("/s/"), url)
    }

    /** A holder of [linkId] (all links here are Anyone links: their property access defaults to hidden, A16 2026-11-21). */
    private fun linkFacts(linkId: String, audience: String = "anyone") = PrincipalFacts(
        setOf(Subject.Link(LinkId(linkId))), null, WorkspaceSettings(),
        linkPropertyDefaults = mapOf(LinkId(linkId) to io.hiki.core.access.defaultLinkPropertyAccess(audience)),
    )

    private fun HostedCanaryFixture.clock(): TestClock = server.clock

    /** Every `/api/v1` route (and `/admin`, `/account`) called by [holder]: only the scoped app's routes may answer data. */
    private suspend fun HostedCanaryFixture.everyOtherRouteRefuses(holder: Browser, linkId: String, mayHave: (io.hiki.core.sync.FeedScope) -> Boolean, problems: MutableList<String>) {
        val allowed = setOf(
            "GET ${SyncApi.WORKSPACE_PREFIX}/{workspaceId}", "GET ${SyncApi.WORKSPACE_PREFIX}/{workspaceId}/icon",
            "GET ${SyncApi.WORKSPACE_PREFIX}/{workspaceId}/feed", "POST ${SyncApi.WORKSPACE_PREFIX}/{workspaceId}/operations",
            "GET /api/v1/link-session", "PATCH /api/v1/link-session", "GET /api/v1/health",
            // M9.7: the admin area's sign-in card is public, like /login.
            "GET /admin/login",
        )
        for (route in routesOf(builder.application)) {
            val (method, template) = route.split(' ', limit = 2)
            if (!(template.startsWith("/api/") || template.startsWith("/admin") || template.startsWith("/account"))) continue
            if (route == "GET ${SyncApi.SYNC_SOCKET_PATH}" || route == "POST /api/v1/session/logout") continue
            val path = template.replace("{workspaceId}", workspaceA).replace("{pageId}", canaryWorkspace.shared.value)
                .replace("{userId}", adminId.value).replace("{linkId}", linkId).replace("{id}", workspaceA).replace("{orgId}", orgId)
                .replace("{typeId}", canaryWorkspace.visibleType.value).replace("{shareId}", linkId).replace("{area}", "users")
                .replace("{file}", "x.css").replace("{token}", "x")
            val response = holder.call(HttpMethod.parse(method), path)
            val body = holder.lastBody
            val leaks = leaks(body, mayHave)
            if (leaks.isNotEmpty()) problems += "link holder $route → canaries $leaks"
            if (route !in allowed && response.status.value in 200..299) problems += "link holder $route → ${response.status}: ${body.take(200)}"
        }
        // Workspace B (the link's isn't): nothing, as for anyone outside it.
        assertEquals(HttpStatusCode.NotFound, holder.workspaceFeed(workspaceB).status, holder.lastBody)
        if (workspaceBCanaries.any { it in holder.lastBody }) problems += "link holder got workspace B's canaries"
    }

    @Test
    fun anAnonymousViewLinkSeesExactlyItsPagesAndRevocationClosesItsSocketAtOnce() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val link = fixture.admin.createLink(fixture.workspaceA, fixture.canaryWorkspace.shared, "anyone", "view")
        assertTrue(link.url.startsWith("http://") || link.url.startsWith("https://"), link.url)
        val visitor = browser("198.51.100.7")

        // The gate: no password, Anyone → a link session and the scoped app's address (never the token).
        val opened = visitor.get("/s/${link.token}")
        assertEquals(HttpStatusCode.SeeOther, opened.status, visitor.lastBody)
        assertEquals("/s/l/${link.linkId}", opened.headers[HttpHeaders.Location])
        assertTrue(visitor.setCookies.none { link.token in it }, "the token is never in a cookie")
        assertEquals("noindex, nofollow", opened.headers["X-Robots-Tag"])
        assertEquals(HttpStatusCode.OK, visitor.get("/s/l/${link.linkId}").status, visitor.lastBody)

        val session = visitor.get("/api/v1/link-session")
        assertEquals(HttpStatusCode.OK, session.status, visitor.lastBody)
        val sessionBody = Json.parseToJsonElement(visitor.lastBody).jsonObject
        assertEquals("link", sessionBody["kind"]!!.jsonPrimitive.content)
        assertEquals(fixture.canaryWorkspace.shared.value, sessionBody["rootPageId"]!!.jsonPrimitive.content)
        assertEquals("view", sessionBody["level"]!!.jsonPrimitive.content)

        // Its feed: exactly the link's pages and their schema closure.
        val oracle = fixture.canaryWorkspace.oracleForFacts(linkFacts(link.linkId), fixture.open(fixture.workspaceA).service, ownerKey = "u:${fixture.adminId.value}")
        assertEquals(HttpStatusCode.OK, visitor.workspaceFeed(fixture.workspaceA).status, visitor.lastBody)
        val feed = visitor.lastBody
        val problems = ArrayList<String>()
        problems += fixture.leaks(feed, oracle)
        assertTrue(fixture.canaryWorkspace.canaries.any { (canary, scope) -> scope.id == fixture.canaryWorkspace.shared.value && canary in feed }, "the shared page arrives")
        // A view link can't write.
        val device = TestDevice()
        visitor.push(fixture.workspaceA, device, createBlock(BlockId.generate(), fixture.canaryWorkspace.shared, "anonymous edit"))
        assertTrue("readOnly" in visitor.lastBody || "notFound" in visitor.lastBody, visitor.lastBody)
        fixture.everyOtherRouteRefuses(visitor, link.linkId, oracle, problems)
        assertTrue(problems.isEmpty(), problems.joinToString("\n"))

        // Revoked while its socket is open: the socket gets the revocation and closes, everything else answers as unknown.
        socketAs(visitor) {
            send(Frame.Text("""{"subscribe":["${fixture.workspaceA}"]}"""))
            nextText()
            assertEquals(HttpStatusCode.OK, fixture.admin.request(HttpMethod.Delete, "${SyncApi.WORKSPACE_PREFIX}/${fixture.workspaceA}/links/${link.linkId}").status, fixture.admin.lastBody)
            val messages = textsWithin(2_000.milliseconds)
            assertTrue(messages.any { "revoked" in it }, "the socket is told: $messages")
            assertTrue(incoming.isClosedForReceive || closeReason.isCompleted, "and closed")
        }
        assertEquals(HttpStatusCode.Unauthorized, visitor.workspaceFeed(fixture.workspaceA).status, visitor.lastBody)
        assertEquals(HttpStatusCode.NotFound, visitor.get("/s/${link.token}").status)
        assertTrue("There’s nothing here, or you don’t have access to it." in visitor.lastBody, visitor.lastBody)
        assertEquals(HttpStatusCode.NotFound, visitor.get("/s/l/${link.linkId}").status)
        // A fresh visitor with the old address: the same generic 404 as an unknown token.
        val stranger = browser("198.51.100.8")
        stranger.get("/s/${link.token}")
        val revokedPage = stranger.lastBody
        stranger.get("/s/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA")
        assertEquals(revokedPage.replace(Regex("""name="csrf" value="[^"]+""""), ""), stranger.lastBody.replace(Regex("""name="csrf" value="[^"]+""""), ""))
    }

    @Test
    fun aPasswordEditLinkUnlocksOnlyWithItsPasswordAndTheGateThrottles() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val link = fixture.admin.createLink(fixture.workspaceA, fixture.canaryWorkspace.sharedChild, "anyone", "edit", password = "correct horse battery")
        val visitor = browser("198.51.100.9")

        // The gate never shows the page, the workspace or who shared it.
        assertEquals(HttpStatusCode.OK, visitor.get("/s/${link.token}").status, visitor.lastBody)
        assertTrue("Enter the password" in visitor.lastBody)
        assertTrue(fixture.leaks(visitor.lastBody, { false }).isEmpty(), "the gate shows no canary")
        assertTrue(visitor.cookies.keys.none { "link" in it }, "no session before the password")
        assertEquals(HttpStatusCode.Unauthorized, visitor.workspaceFeed(fixture.workspaceA).status, "no feed without the password")
        visitor.get("/s/${link.token}")

        // A wrong password: the field's error, no session; it costs exactly one Argon2id, as an unknown token does.
        val hasher = fixture.accounts.hasher
        val before = hasher.hashesComputed
        assertEquals(HttpStatusCode.Unauthorized, visitor.post("/s/${link.token}/unlock", mapOf("password" to "wrong password")).status)
        assertTrue("Wrong password" in visitor.lastBody, visitor.lastBody)
        assertEquals(before + 1, hasher.hashesComputed)
        visitor.get("/s/${link.token}")
        visitor.post("/s/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA/unlock", mapOf("password" to "anything at all"))
        assertEquals(before + 2, hasher.hashesComputed, "an unknown token costs the same")
        assertTrue(visitor.cookies.keys.none { "link" in it })

        // The per-link delay (A4): after 5 failures from anywhere, even the right password waits.
        for (index in 0 until 4) {
            val other = browser("198.51.100.${20 + index}")
            other.get("/s/${link.token}")
            other.post("/s/${link.token}/unlock", mapOf("password" to "wrong $index"))
        }
        visitor.get("/s/${link.token}")
        assertEquals(HttpStatusCode.TooManyRequests, visitor.post("/s/${link.token}/unlock", mapOf("password" to "correct horse battery")).status, visitor.lastBody)
        assertTrue("Too many attempts. Try again after" in visitor.lastBody, visitor.lastBody)
        assertTrue(visitor.cookies.keys.none { "link" in it })

        // The per-network limit (10 a minute): one network trying many tokens is stopped too.
        val prober = browser("198.51.100.99")
        var throttled = false
        repeat(12) {
            prober.get("/s/${link.token}")
            if (prober.post("/s/${link.token}/unlock", mapOf("password" to "guess $it")).status == HttpStatusCode.TooManyRequests) throttled = true
        }
        assertTrue(throttled, "a network is throttled after 10 attempts a minute")

        // After the delay the right password opens a session at the link's level, for exactly its pages.
        fixture.clock().advance(2.hours)
        visitor.get("/s/${link.token}")
        val unlocked = visitor.post("/s/${link.token}/unlock", mapOf("password" to "correct horse battery"))
        assertEquals(HttpStatusCode.SeeOther, unlocked.status, visitor.lastBody)
        assertEquals("/s/l/${link.linkId}", unlocked.headers[HttpHeaders.Location])
        val oracle = fixture.canaryWorkspace.oracleForFacts(linkFacts(link.linkId), fixture.open(fixture.workspaceA).service, ownerKey = "u:${fixture.adminId.value}")
        assertEquals(HttpStatusCode.OK, visitor.workspaceFeed(fixture.workspaceA).status, visitor.lastBody)
        val problems = ArrayList<String>(fixture.leaks(visitor.lastBody, oracle))
        assertTrue(fixture.canaryWorkspace.canaries.any { (canary, scope) -> scope.id == fixture.canaryWorkspace.sharedChild.value && canary in visitor.lastBody })
        assertFalse(fixture.canaryWorkspace.canaries.any { (canary, scope) -> scope.id == fixture.canaryWorkspace.shared.value && canary in visitor.lastBody }, "the parent stays hidden")
        // Edit: on its page, yes; on the parent, no.
        val device = TestDevice()
        visitor.push(fixture.workspaceA, device, createBlock(BlockId.generate(), fixture.canaryWorkspace.sharedChild, "edited through the link"))
        assertTrue("\"applied\"" in visitor.lastBody || "\"accepted\"" in visitor.lastBody || "confirmed" in visitor.lastBody, visitor.lastBody)
        visitor.push(fixture.workspaceA, device, createBlock(BlockId.generate(), fixture.canaryWorkspace.shared, "not here"))
        assertTrue("notFound" in visitor.lastBody, visitor.lastBody)
        fixture.everyOtherRouteRefuses(visitor, link.linkId, oracle, problems)

        // A new password ends every session of the link at once.
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Patch, "${SyncApi.WORKSPACE_PREFIX}/${fixture.workspaceA}/links/${link.linkId}", """{"password":"another secret one"}""").status, fixture.admin.lastBody)
        assertEquals(HttpStatusCode.Unauthorized, visitor.workspaceFeed(fixture.workspaceA).status, visitor.lastBody)
        assertTrue(problems.isEmpty(), problems.joinToString("\n"))
    }

    @Test
    fun anonymousEditorsArePushLimited() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val link = fixture.admin.createLink(fixture.workspaceA, fixture.canaryWorkspace.sharedChild, "anyone", "edit")
        val visitor = browser("198.51.100.50")
        assertEquals(HttpStatusCode.SeeOther, visitor.get("/s/${link.token}").status)
        val device = TestDevice()
        var limited = false
        var accepted = 0
        repeat(125) {
            if (!limited) {
                val pushed = visitor.push(fixture.workspaceA, device, createBlock(BlockId.generate(), fixture.canaryWorkspace.sharedChild, "edit $it"))
                if (pushed.status == HttpStatusCode.TooManyRequests) limited = true else accepted++
            }
        }
        assertTrue(limited, "the 121st operation within a minute is refused")
        assertEquals(120, accepted)
        // A minute later the session may push again.
        fixture.clock().advance(1.minutes)
        assertEquals(HttpStatusCode.OK, visitor.push(fixture.workspaceA, device, createBlock(BlockId.generate(), fixture.canaryWorkspace.sharedChild, "later")).status, visitor.lastBody)
    }

    /**
     * A link may carry Can comment (docs/comments.md §5): it is stored as such, while an anonymous holder's session
     * still reads "view" (no account to comment as). Full stays refused for links (A24).
     */
    @Test
    fun aCommentLinkIsStoredAtCanCommentAndAnonymousHoldersOnlyRead() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val link = fixture.admin.createLink(fixture.workspaceA, fixture.canaryWorkspace.shared, "anyone", "comment")
        assertEquals("comment", Json.parseToJsonElement(fixture.admin.lastBody).jsonObject["link"]!!.jsonObject["level"]!!.jsonPrimitive.content)
        val visitor = browser("198.51.100.9")
        assertEquals(HttpStatusCode.SeeOther, visitor.get("/s/${link.token}").status, visitor.lastBody)
        assertEquals(HttpStatusCode.OK, visitor.get("/api/v1/link-session").status, visitor.lastBody)
        assertEquals("view", Json.parseToJsonElement(visitor.lastBody).jsonObject["level"]!!.jsonPrimitive.content)
        assertFailsWith<AssertionError> { fixture.admin.createLink(fixture.workspaceA, fixture.canaryWorkspace.shared, "anyone", "full") }
    }

    @Test
    fun resettingALinkKeepsWhoSavedItButTheOldAddressDies() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val otto = fixture.newUser("otto", "192.0.2.87")
        val link = fixture.admin.createLink(fixture.workspaceA, fixture.canaryWorkspace.shared, "signedIn", "view")
        assertEquals(HttpStatusCode.SeeOther, otto.get("/s/${link.token}").status, otto.lastBody)

        assertEquals(HttpStatusCode.OK, fixture.admin.request(HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/${fixture.workspaceA}/links/${link.linkId}/reset").status, fixture.admin.lastBody)

        // The signed-in person who saved the page keeps it (user, 2026-11-30); the old address opens nothing.
        assertEquals(HttpStatusCode.OK, otto.get("/api/v1/shared-with-me").status)
        assertTrue(link.linkId in otto.lastBody, "a reset keeps the kept link of a signed-in person")
        assertEquals(HttpStatusCode.OK, otto.get("/s/l/${link.linkId}").status, otto.lastBody)
        assertEquals(HttpStatusCode.NotFound, browser("198.51.100.32").get("/s/${link.token}").status)
    }

    @Test
    fun aSignedInLinkIsKeptAndExpiryAndRevocationRemoveItEverywhere() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val otto = fixture.newUser("otto", "192.0.2.86")
        val ottoId = fixture.accounts.userByUsername("otto")!!.id
        val now = fixture.clock().now()
        val link = fixture.admin.createLink(fixture.workspaceA, fixture.canaryWorkspace.shared, "signedIn", "view", expiresAt = (now + 3.hours).toEpochMilliseconds())

        // Signed out: the pending link and sign-in, no token in the redirect.
        val stranger = browser("198.51.100.30")
        val pending = stranger.get("/s/${link.token}")
        assertEquals(HttpStatusCode.SeeOther, pending.status)
        assertEquals("/login?next=%2Fs%2Fcontinue", pending.headers[HttpHeaders.Location])
        assertTrue(stranger.setCookies.none { link.token in it })
        stranger.get("/login?next=%2Fs%2Fcontinue")
        assertTrue("Sign in to open the page shared with you." in stranger.lastBody)

        // Signed in: kept, no new session; it opens the app on it.
        val kept = otto.get("/s/${link.token}")
        assertEquals(HttpStatusCode.SeeOther, kept.status, otto.lastBody)
        assertEquals("/s/l/${link.linkId}", kept.headers[HttpHeaders.Location])
        assertEquals(HttpStatusCode.OK, otto.get("/s/l/${link.linkId}").status)
        assertEquals(HttpStatusCode.OK, otto.get("/api/v1/shared-with-me").status)
        assertTrue(link.linkId in otto.lastBody)
        assertTrue(fixture.workspaceA in otto.workspaceIds(), "A is listed for Otto as a guest through the kept link")
        val ottoFacts = PrincipalFacts(setOf(Subject.User(ottoId), Subject.Link(LinkId(link.linkId))), null, WorkspaceSettings())
        val oracle = fixture.canaryWorkspace.oracleForFacts(ottoFacts, fixture.open(fixture.workspaceA).service, ownerKey = "u:${fixture.adminId.value}")
        assertEquals(HttpStatusCode.OK, otto.workspaceFeed(fixture.workspaceA).status, otto.lastBody)
        val problems = ArrayList<String>(fixture.leaks(otto.lastBody, oracle))
        assertTrue(fixture.canaryWorkspace.canaries.any { (canary, scope) -> scope.id == fixture.canaryWorkspace.shared.value && canary in otto.lastBody })

        // Expired: at its time, without anyone touching it, Otto's feed loses it and the gate says not found.
        fixture.clock().advance(4.hours)
        fixture.builder.application.attributes[LinkServiceKey].wake()
        var gone = false
        repeat(50) {
            if (!gone) {
                val status = otto.workspaceFeed(fixture.workspaceA).status
                gone = status == HttpStatusCode.NotFound || fixture.canaryWorkspace.canaries.none { (canary, scope) -> scope.id == fixture.canaryWorkspace.shared.value && canary in otto.lastBody }
                if (!gone) delay(20)
            }
        }
        assertTrue(gone, "an expired link gives nothing: ${otto.lastBody.take(300)}")
        problems += fixture.leaks(otto.lastBody, { false })
        assertEquals(HttpStatusCode.NotFound, browser("198.51.100.31").get("/s/${link.token}").status)
        otto.get("/api/v1/shared-with-me")
        assertFalse(link.linkId in otto.lastBody, "an expired kept link isn't listed")
        // The share dialog lists the expired link for a Full holder, tagged; its former holder gets no dialog at all,
        // and a caller without Full (Gina views the page) no links.
        val dialogPath = "${SyncApi.WORKSPACE_PREFIX}/${fixture.workspaceA}/pages/${fixture.canaryWorkspace.shared.value}/share"
        assertEquals(HttpStatusCode.OK, fixture.admin.get(dialogPath).status, fixture.admin.lastBody)
        val listed = Json.parseToJsonElement(fixture.admin.lastBody).jsonObject["links"]!!.jsonArray.map { it.jsonObject }
        assertEquals("expired", listed.single { it["linkId"]!!.jsonPrimitive.content == link.linkId }["status"]!!.jsonPrimitive.content)
        assertEquals(HttpStatusCode.NotFound, otto.get(dialogPath).status, "the expired link's holder can't open the dialog")
        assertFalse(link.linkId in otto.lastBody)
        fixture.gina.get(dialogPath)
        assertFalse(link.linkId in fixture.gina.lastBody, "no expired link for a caller without Full")

        // A second link, revoked: the same at once.
        val second = fixture.admin.createLink(fixture.workspaceA, fixture.canaryWorkspace.shared, "signedIn", "view")
        assertEquals(HttpStatusCode.SeeOther, otto.get("/s/${second.token}").status)
        assertTrue(fixture.canaryWorkspace.canaries.any { (canary, scope) -> scope.id == fixture.canaryWorkspace.shared.value && canary in otto.workspaceFeed(fixture.workspaceA).let { otto.lastBody } })
        fixture.admin.request(HttpMethod.Delete, "${SyncApi.WORKSPACE_PREFIX}/${fixture.workspaceA}/links/${second.linkId}")
        val afterRevoke = otto.workspaceFeed(fixture.workspaceA)
        assertTrue(afterRevoke.status == HttpStatusCode.NotFound || fixture.canaryWorkspace.canaries.none { (canary, scope) -> scope.id == fixture.canaryWorkspace.shared.value && canary in otto.lastBody }, otto.lastBody.take(300))
        fixture.admin.get(dialogPath)
        assertFalse(second.linkId in fixture.admin.lastBody, "a revoked link stays out of the dialog")
        assertTrue(link.linkId in fixture.admin.lastBody, "the expired one is still listed")
        assertTrue(problems.isEmpty(), problems.joinToString("\n"))
    }

    @Test
    fun viewAsNeverShowsMoreThanTheRealPrincipalAndStaysWithinTheCallersPages() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspace = fixture.workspaceA
        val previewPath = "${SyncApi.WORKSPACE_PREFIX}/$workspace/access/preview"
        // A real Viewer member, and the synthetic "a viewer in A".
        val vera = fixture.newUser("vera", "192.0.2.87")
        val veraId = fixture.accounts.userByUsername("vera")!!.id
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Post, SyncApi.workspaceMembersPath(workspace), """{"username":"vera","role":"viewer"}""").status, fixture.admin.lastBody)
        val page = fixture.canaryWorkspace.open
        fun levels(body: String): Map<String, String> =
            Json.parseToJsonElement(body).jsonObject["levels"]!!.jsonArray.associate { it.jsonObject["pageId"]!!.jsonPrimitive.content to it.jsonObject["level"]!!.jsonPrimitive.content }
        assertEquals(HttpStatusCode.OK, fixture.admin.get("$previewPath?pageId=${page.value}&subject=role:viewer").status, fixture.admin.lastBody)
        val synthetic = levels(fixture.admin.lastBody)
        assertEquals(HttpStatusCode.OK, fixture.admin.get("$previewPath?pageId=${page.value}&subject=user:${veraId.value}").status, fixture.admin.lastBody)
        val real = levels(fixture.admin.lastBody)
        val rank = listOf("none", "view", "comment", "edit", "full")
        for ((pageId, level) in synthetic) {
            val theirs = real[pageId]
            assertNotNull(theirs, "the synthetic viewer sees $pageId, the real one doesn't")
            assertTrue(rank.indexOf(level) <= rank.indexOf(theirs), "synthetic $level > real $theirs on $pageId")
        }

        // A link: exactly what the link resolves to.
        val link = fixture.admin.createLink(workspace, fixture.canaryWorkspace.shared, "anyone", "view")
        assertEquals(HttpStatusCode.OK, fixture.admin.get("$previewPath?pageId=${fixture.canaryWorkspace.shared.value}&subject=link:${link.linkId}").status, fixture.admin.lastBody)
        val linkLevels = levels(fixture.admin.lastBody)
        val tree = fixture.open(workspace).service.accessSnapshot.tree
        val expected = resolveAll(linkFacts(link.linkId), tree).visiblePages.filter { tree.descriptionOf(it) == null }.map { it.value }.toSet()
        assertEquals(expected, linkLevels.keys)

        // A guest with Full on one subtree previews "a viewer": only within her own pages, never the rest of A.
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Put, pageAccessPath(workspace, fixture.canaryWorkspace.shared, fixture.ginaId), """{"level":"full"}""").status, fixture.admin.lastBody)
        val gina = fixture.gina
        assertEquals(HttpStatusCode.OK, gina.get("$previewPath?pageId=${fixture.canaryWorkspace.shared.value}&subject=role:viewer").status, gina.lastBody)
        val ginaOracle = fixture.oracleFor(fixture.ginaId)
        val problems = ArrayList<String>(fixture.leaks(gina.lastBody, ginaOracle))
        val ginaVisible = resolveAll(PrincipalFacts(setOf(Subject.User(fixture.ginaId)), null, WorkspaceSettings()), tree).visiblePages.map { it.value }.toSet()
        for (pageId in levels(gina.lastBody).keys) if (pageId !in ginaVisible) problems += "View as shows Gina a page she can't see: $pageId"
        if (fixture.canaryWorkspace.open.value in gina.lastBody) problems += "View as names a page outside Gina's visibility"
        // Without Full, no View as; a person who can't see the page isn't previewable.
        assertEquals(HttpStatusCode.Forbidden, vera.get("$previewPath?pageId=${page.value}&subject=role:viewer").status, vera.lastBody)
        assertEquals(HttpStatusCode.NotFound, gina.get("$previewPath?pageId=${fixture.canaryWorkspace.shared.value}&subject=user:${fixture.mariaId.value}").status, gina.lastBody)
        assertTrue(problems.isEmpty(), problems.joinToString("\n"))
    }

    @Test
    fun tokensAppearOnlyInTheLinkPathNeverInLogsAuditEventsRedirectsOrCookies() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val captured = ArrayList<String>()
        fixture.accounts.database.auditSink = { line -> captured += line }
        val anonymous = fixture.admin.createLink(fixture.workspaceA, fixture.canaryWorkspace.shared, "anyone", "view")
        val protected = fixture.admin.createLink(fixture.workspaceA, fixture.canaryWorkspace.sharedChild, "anyone", "edit", password = "a long password")
        val tokens = mutableListOf(anonymous.token, protected.token)
        val responses = ArrayList<HttpResponse>()
        val visitor = browser("198.51.100.40")
        responses += visitor.get("/s/${anonymous.token}")
        responses += visitor.get("/s/${protected.token}")
        responses += visitor.post("/s/${protected.token}/unlock", mapOf("password" to "a long password"))
        // Reset: a new token; Copy link any time (G-SH1) returns the current one to the creator only.
        assertEquals(HttpStatusCode.OK, fixture.admin.request(HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/${fixture.workspaceA}/links/${anonymous.linkId}/reset").status, fixture.admin.lastBody)
        val reset = Json.parseToJsonElement(fixture.admin.lastBody).jsonObject["url"]!!.jsonPrimitive.content.substringAfterLast("/s/")
        tokens += reset
        assertEquals(HttpStatusCode.OK, fixture.admin.get("${SyncApi.WORKSPACE_PREFIX}/${fixture.workspaceA}/links/${anonymous.linkId}/address").status)
        assertTrue(reset in fixture.admin.lastBody, "Copy link answers the current address")
        assertEquals(HttpStatusCode.NotFound, fixture.gina.get("${SyncApi.WORKSPACE_PREFIX}/${fixture.workspaceA}/links/${anonymous.linkId}/address").status, "a guest without Full can't copy it")
        assertEquals(HttpStatusCode.NotFound, browser("198.51.100.41").get("/s/${anonymous.token}").status, "the old address stops working")
        responses += visitor.get("/s/$reset")
        // Lists and the dialog never carry tokens.
        fixture.admin.get("${SyncApi.WORKSPACE_PREFIX}/${fixture.workspaceA}/links")
        val listBody = fixture.admin.lastBody
        fixture.admin.get("${SyncApi.WORKSPACE_PREFIX}/${fixture.workspaceA}/pages/${fixture.canaryWorkspace.shared.value}/share")
        val dialogBody = fixture.admin.lastBody
        val problems = ArrayList<String>()
        for (token in tokens) {
            if (token in listBody || token in dialogBody) problems += "a list or the dialog carries a token"
            if (captured.any { token in it }) problems += "an audit line carries a token"
            for (response in responses) {
                if (response.headers.getAll(HttpHeaders.Location).orEmpty().any { token in it }) problems += "a redirect carries a token"
                if (response.headers.getAll(HttpHeaders.SetCookie).orEmpty().any { token in it }) problems += "a cookie carries a token"
            }
        }
        val audit = fixture.accounts.database.transaction { query("SELECT action, target_id, detail_json FROM audit_events") { "${it.text(0)} ${it.textOrNull(1)} ${it.text(2)}" } }
        for (token in tokens) if (audit.any { token in it }) problems += "the audit table carries a token"
        val stored = fixture.accounts.database.transaction { query("SELECT token_hash, token_sealed FROM links") { "${it.text(0)} ${it.textOrNull(1)}" } }
        for (token in tokens) if (stored.any { token in it }) problems += "a token is stored in clear"
        assertTrue(audit.count { it.startsWith("link.") } >= 3, "link actions are audited: $audit")
        assertTrue(problems.isEmpty(), problems.joinToString("\n"))
    }
}
