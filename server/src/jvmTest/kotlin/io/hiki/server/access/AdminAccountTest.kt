package io.hiki.server.access

import io.hiki.core.access.OrgId
import io.hiki.core.access.OrgRole
import io.hiki.core.accounts.AgentLimits
import io.hiki.core.model.PageId
import io.hiki.core.sync.SyncApi
import io.hiki.server.AgentRoutes
import io.hiki.server.AgentServiceKey
import io.hiki.server.HOSTED_ADMIN_COOKIE
import io.hiki.server.HOSTED_SESSION_COOKIE
import io.hiki.server.SchemaFixtureTest
import io.hiki.server.accounts.ADMIN_ACCOUNT
import io.hiki.server.accounts.AccountKind
import io.hiki.server.accounts.Actor
import io.hiki.server.accounts.AdminAccountPaths
import io.hiki.server.accounts.AdminResult
import io.hiki.server.accounts.AdminViewer
import io.hiki.server.accounts.AdminViewers
import io.hiki.server.accounts.AuthRefusal
import io.hiki.server.accounts.Browser
import io.hiki.server.accounts.GOOD_PASSWORD
import io.hiki.server.accounts.HostedServer
import io.hiki.server.accounts.ServerRole
import io.hiki.server.accounts.TEST_HOST
import io.hiki.server.accounts.browser
import io.hiki.server.accounts.signInAsAdminAccount
import io.hiki.server.accounts.signInThroughLogin
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.header
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * M9.7 (accounts.md item 19, ui-admin-merged.md): the admin account runs the server and reaches nothing else; today's
 * admins keep the server role until it exists; Owners are never fewer than one; the agents overview.
 */
class AdminAccountTest {
    /**
     * Deny by default (like M9.4's agent fencing): the admin account's session secret, wherever it is presented outside
     * `/admin` (its own cookie, the session cookie, a bearer header), gets exactly what no credential gets, and nothing
     * of any workspace. The socket and MCP refuse it too.
     */
    @Test
    fun theAdminAccountReachesNothingOutsideAdmin() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val secret = assertNotNull(fixture.adminAccount.cookies[HOSTED_ADMIN_COOKIE], "the setup browser holds the admin cookie")
        val problems = ArrayList<String>()
        var index = 0
        for (route in routesOf(application)) {
            val (method, template) = route.split(' ', limit = 2)
            if (method == "ANY" || route == "GET ${SyncApi.SYNC_SOCKET_PATH}" || template.startsWith("/admin")) continue
            // Signing out ends a session: no difference to see there.
            if (route == "POST /logout" || route == "POST /api/v1/session/logout") continue
            val path = template.replace("{workspaceId}", fixture.workspaceA).replace("{pageId}", fixture.canaryWorkspace.shared.value)
                .replace("{userId}", fixture.adminId.value).replace("{orgId}", fixture.orgId).replace("{groupId}", fixture.orgGroupId)
                .replace("{id}", fixture.workspaceA).replace("{file}", "x.css").replace("{token}", "x")
                .replace(Regex("""\{[^}]+}"""), "00000000-0000-7000-8000-000000000001")
            val httpMethod = HttpMethod.parse(method)
            index++
            val anonymous = browser("203.0.113.${index % 250 + 1}")
            val withoutCredential = anonymous.send(httpMethod, path).status
            val presented = listOf(
                "its own cookie" to browser("198.18.${index / 250}.${index % 250 + 1}").also { it.cookies[HOSTED_ADMIN_COOKIE] = secret },
                "the session cookie" to browser("198.19.${index / 250}.${index % 250 + 1}").also { it.cookies[HOSTED_SESSION_COOKIE] = secret },
            )
            for ((how, caller) in presented) {
                val status = caller.send(httpMethod, path).status
                if (status != withoutCredential) problems += "$route with $how: $status, anonymous $withoutCredential: ${caller.lastBody.take(160)}"
                if (fixture.leaks(caller.lastBody, { false }).isNotEmpty()) problems += "$route with $how: canaries"
            }
            val bearer = browser("198.20.${index / 250}.${index % 250 + 1}")
            val bearerStatus = bearer.send(httpMethod, path, bearerSecret = secret).status
            if (bearerStatus.value in 200..299 && withoutCredential.value !in 200..299) problems += "$route as a bearer: $bearerStatus"
            if (fixture.leaks(bearer.lastBody, { false }).isNotEmpty()) problems += "$route as a bearer: canaries"
        }
        assertEquals(emptyList(), problems)
        // The API names the reason; the web app shows it signed out.
        val smuggled = browser("198.51.100.60").also { it.cookies[HOSTED_SESSION_COOKIE] = secret }
        assertEquals(HttpStatusCode.Unauthorized, smuggled.get(SyncApi.WORKSPACES_PATH).status)
        assertTrue(AuthRefusal.AdminAccountOnly.code in smuggled.lastBody, smuggled.lastBody)
        // MCP: agent keys only.
        val mcp = browser("198.51.100.61")
        assertEquals(HttpStatusCode.Unauthorized, mcp.send(HttpMethod.Post, AgentRoutes.MCP_PATH, bearerSecret = secret).status)
        // The socket: neither the cookie nor the first message opens it.
        val client = createClient { install(WebSockets) }
        client.webSocket(SyncApi.SYNC_SOCKET_PATH, request = {
            header(HttpHeaders.Host, TEST_HOST)
            header(HttpHeaders.Cookie, "$HOSTED_SESSION_COOKIE=$secret; $HOSTED_ADMIN_COOKIE=$secret")
        }) {
            send(Frame.Text("""{"token":"$secret"}"""))
            val frame = incoming.receiveCatching().getOrNull()
            assertTrue(frame == null || frame is Frame.Close, "closed: $frame")
        }
        // Signing the admin account in for the app (/login/app's next) ends on the card, never an app session.
        val app = browser("198.51.100.62")
        val signedIn = signInThroughLogin(app, ADMIN_ACCOUNT, next = "/login/app?request=x")
        assertEquals(AdminAccountPaths.NO_WORKSPACES, signedIn.headers[HttpHeaders.Location])
        assertTrue(app.setCookies.none { it.startsWith("$HOSTED_SESSION_COOKIE=") && "Max-Age=0" !in it }, "no session cookie for the admin account")
        assertEquals(HttpStatusCode.OK, app.get(AdminAccountPaths.NO_WORKSPACES).status)
        assertTrue("The admin account has no workspaces" in app.lastBody, app.lastBody)
    }

    /**
     * Its own cookie, scoped to `/admin`: signing the admin account in where a person is signed in keeps the person's
     * session, and signing it out leaves the person signed in.
     */
    @Test
    fun theAdminAccountsCookieLeavesThePersonsSessionAlone() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val browser = browser("198.51.100.70")
        assertEquals(HttpStatusCode.SeeOther, signInThroughLogin(browser, "felix").status)
        val personCookie = assertNotNull(browser.cookies[HOSTED_SESSION_COOKIE])
        browser.get(AdminAccountPaths.LOGIN)
        assertTrue("Server administration" in browser.lastBody, "the card's overline: ${browser.lastBody.take(400)}")
        val admin = signInAsAdminAccount(browser)
        assertEquals("/admin", admin.headers[HttpHeaders.Location])
        val adminCookie = assertNotNull(admin.headers.getAll(HttpHeaders.SetCookie)!!.firstOrNull { it.startsWith("$HOSTED_ADMIN_COOKIE=") })
        assertTrue("Path=/admin" in adminCookie, adminCookie)
        assertEquals(personCookie, browser.cookies[HOSTED_SESSION_COOKIE], "the person's session stays")
        assertEquals(HttpStatusCode.OK, browser.workspaceFeed(fixture.workspaceB).status, "Felix still syncs in this browser")
        // The admin pages see the admin account; the viewer function says so.
        assertEquals(HttpStatusCode.OK, browser.get("/admin").status, browser.lastBody.take(300))
        browser.get(AdminAccountPaths.LOGIN)
        assertEquals("/admin", browser.get(AdminAccountPaths.LOGIN).headers[HttpHeaders.Location], "already signed in")
        // Sign out of the admin account only (its form lives on its own pages).
        browser.get(AdminAccountPaths.NO_WORKSPACES)
        val out = browser.post(AdminAccountPaths.LOGOUT, emptyMap())
        assertEquals(HttpStatusCode.SeeOther, out.status, browser.lastBody)
        assertNull(browser.cookies[HOSTED_ADMIN_COOKIE])
        assertEquals(HttpStatusCode.OK, browser.workspaceFeed(fixture.workspaceB).status, "Felix is still signed in")
        // A Member opening /admin gets the generic "nothing here" (the admin pages' answer for Nobody).
        val viewer = AdminViewers.of(fixture.accounts, fixture.accounts.sessions.authenticate(personCookie, io.hiki.server.accounts.SessionKind.Browser, io.hiki.server.accounts.ClientAddress.UNKNOWN)
            .let { assertIs<io.hiki.server.accounts.SessionLookup.Valid>(it).authenticated })
        assertIs<AdminViewer.Nobody>(viewer)
    }

    /**
     * The transition (ui-admin-merged.md §4) on a data directory of the previous schema (accounts.db 6): its admin is a
     * person with the server role, Owner and member. After the update they keep everything, the role included, until
     * they create the admin account ("Not now" keeps it); then their account has no server role and keeps its
     * workspace, membership and Owner role.
     */
    @Test
    fun aServerFromBeforeTheAdminAccountKeepsItsAdminUntilTheAdminAccountExists() = testApplication {
        val fixture = SchemaFixtureTest.fixtureDirectories().single { it.name == "server14-accounts6" }
        val dataDirectory = SchemaFixtureTest.loadFixture(fixture)
        val server = HostedServer(dataDirectory = dataDirectory.path)
        server.install(this)
        startApplication()
        val accounts = server.accounts(this)
        val before = assertNotNull(accounts.userByUsername(SchemaFixtureTest.FIXTURE_ADMIN))
        assertEquals(AccountKind.Person, before.kind)
        assertEquals(ServerRole.Admin, before.serverRole, "the role stays until the admin account exists")
        val orgId = assertNotNull(accounts.organizations.serverOrganization()).id
        assertEquals(OrgRole.Owner, accounts.organizations.roleOf(orgId, before.id))
        assertNull(accounts.adminAccount())

        val jan = browser("198.51.100.80")
        assertEquals(HttpStatusCode.SeeOther, signInThroughLogin(jan, SchemaFixtureTest.FIXTURE_ADMIN, SchemaFixtureTest.FIXTURE_PASSWORD).status)
        val workspaces = jan.workspaceIds()
        assertEquals(1, workspaces.size)
        // Opening /admin: the transition card.
        assertEquals(AdminAccountPaths.TRANSITION, jan.get("/admin").headers[HttpHeaders.Location])
        jan.get(AdminAccountPaths.TRANSITION)
        assertTrue("Server administration now has its own account" in jan.lastBody && "hiki-server admin setup-link" in jan.lastBody, jan.lastBody)
        assertTrue("keeps its workspaces and its Owner role" in jan.lastBody)
        // Not now: the old role stays, /admin opens as before (a transitional server admin) with the warning.
        val later = jan.post(AdminAccountPaths.TRANSITION_LATER, emptyMap())
        assertEquals("/admin", later.headers[HttpHeaders.Location])
        assertEquals(HttpStatusCode.OK, jan.get("/admin").status, jan.lastBody.take(300))
        jan.get("/admin/overview")
        assertTrue("This server has no admin account yet." in jan.lastBody && "Create admin account" in jan.lastBody, jan.lastBody)
        assertTrue("href=\"${AdminAccountPaths.TRANSITION}\"" in jan.lastBody && "hiki-server admin setup-link" in jan.lastBody)
        assertTrue("""action="/logout"""" in jan.lastBody, "their own account signs out as a person")
        assertEquals(ServerRole.Admin, accounts.userByUsername(SchemaFixtureTest.FIXTURE_ADMIN)!!.serverRole)
        // Create it: errors first (a username that is taken), then the account.
        jan.get(AdminAccountPaths.TRANSITION)
        val taken = jan.post(AdminAccountPaths.TRANSITION, mapOf("username" to SchemaFixtureTest.FIXTURE_ADMIN, "password" to GOOD_PASSWORD, "confirm" to GOOD_PASSWORD))
        assertEquals(HttpStatusCode.Conflict, taken.status)
        val created = jan.post(AdminAccountPaths.TRANSITION, mapOf("username" to "root", "password" to GOOD_PASSWORD, "confirm" to GOOD_PASSWORD))
        assertEquals("${AdminAccountPaths.TWO_FACTOR}?flow=admin-transition", created.headers[HttpHeaders.Location], jan.lastBody)
        jan.get("${AdminAccountPaths.TWO_FACTOR}?flow=admin-transition")
        assertTrue("Step 2 of 2" in jan.lastBody && "href=\"${AdminAccountPaths.READY}\"" in jan.lastBody, "Skip goes to the ready card")
        jan.get(AdminAccountPaths.READY)
        assertTrue("The admin account is ready" in jan.lastBody && "keeps its workspaces and the Owner role" in jan.lastBody, jan.lastBody)
        // The person: no server role, the rest unchanged; the admin account: no membership, no workspace.
        val after = assertNotNull(accounts.userByUsername(SchemaFixtureTest.FIXTURE_ADMIN))
        assertEquals(ServerRole.User, after.serverRole)
        assertEquals(OrgRole.Owner, accounts.organizations.roleOf(orgId, after.id))
        assertEquals(workspaces, jan.workspaceIds(), "the workspace stays")
        val admin = assertNotNull(accounts.adminAccount())
        assertNull(accounts.organizations.roleOf(orgId, admin.id))
        assertNull(accounts.userByUsername("root"), "never found where people are looked up")
        assertTrue(accounts.admin.auditEvents(actionPrefix = "adminAccount.").any { it.action == "adminAccount.created" })
        // The CLI alternative is spent; the person can't make another.
        assertNull(accounts.enrolment.newFirstAdminSetupLink(Actor.Cli))
        assertEquals(HttpStatusCode.SeeOther, jan.get(AdminAccountPaths.TRANSITION).status)
        // In this browser /admin is the admin account's now (its cookie first): the server's sections, its own Sign out.
        jan.get("/admin/overview")
        assertTrue("""action="${AdminAccountPaths.LOGOUT}"""" in jan.lastBody && "no admin account yet" !in jan.lastBody, jan.lastBody.take(600))
        // Their own account, elsewhere: the organization's sections, with where the server pages went until "Got it".
        val own = browser("198.51.100.81")
        signInThroughLogin(own, SchemaFixtureTest.FIXTURE_ADMIN, SchemaFixtureTest.FIXTURE_PASSWORD)
        assertEquals(HttpStatusCode.OK, own.get("/admin").status, own.lastBody.take(300))
        assertTrue("moved to the admin account" in own.lastBody && "href=\"${AdminAccountPaths.LOGIN}\"" in own.lastBody && "Got it" in own.lastBody, own.lastBody)
        assertEquals(HttpStatusCode.NotFound, own.get("/admin/backups").status, "the server's pages aren't the Owner's")
        own.get("/admin")
        val dismissed = own.post("/admin/notices/moved/dismiss", emptyMap())
        assertEquals("/admin", dismissed.headers[HttpHeaders.Location])
        own.get("/admin")
        assertFalse("moved to the admin account" in own.lastBody, "dismissed in this browser")
    }

    /**
     * Owners (accounts.md item 19): made and removed by Owners (re-auth to make one) and by the admin account; never
     * fewer than one: the last active Owner can't be removed, disabled or deleted ("Make someone else Owner first").
     */
    @Test
    fun ownersAreNeverFewerThanOne() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val accounts = fixture.accounts
        val owners = "${SyncApi.PREFIX}/orgs/${fixture.orgId}/owners"
        val orgId = OrgId(fixture.orgId)
        assertEquals(HttpStatusCode.Conflict, fixture.admin.request(HttpMethod.Delete, "$owners/${fixture.adminId.value}").status)
        assertTrue("lastOwner" in fixture.admin.lastBody, fixture.admin.lastBody)
        val adminActor = Actor.Person(fixture.adminId, null)
        assertEquals(AdminResult.Failed(AuthRefusal.LastOwner), accounts.admin.setDisabled(fixture.adminId, true, Actor.Cli))
        assertEquals(AdminResult.Failed(AuthRefusal.LastOwner), accounts.admin.deleteUser(fixture.adminId, Actor.Cli))
        assertTrue(accounts.admin.listUsers().single { it.user.id == fixture.adminId }.isLastOwner)
        // A Member can't make Owners; the Owner can (signed in a minute ago: no re-auth needed yet).
        assertEquals(HttpStatusCode.Forbidden, fixture.felix.json(HttpMethod.Post, "$owners/${fixture.mariaId.value}", "{}").status)
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Post, "$owners/${fixture.felixId.value}", "{}").status, fixture.admin.lastBody)
        assertEquals(OrgRole.Owner, accounts.organizations.roleOf(orgId, fixture.felixId))
        // Two Owners: the first steps down (stays an Admin), then Felix is the last one.
        assertEquals(HttpStatusCode.OK, fixture.admin.request(HttpMethod.Delete, "$owners/${fixture.adminId.value}").status, fixture.admin.lastBody)
        assertEquals(OrgRole.Admin, accounts.organizations.roleOf(orgId, fixture.adminId))
        assertEquals(AdminResult.Failed(AuthRefusal.LastOwner), accounts.admin.setDisabled(fixture.felixId, true, adminActor))
        // Making an Owner asks for "Confirm it's you" after ten minutes.
        fixture.server.clock.advance(kotlin.time.Duration.parse("11m"))
        val stale = fixture.felix.json(HttpMethod.Post, "$owners/${fixture.mariaId.value}", "{}")
        assertEquals(HttpStatusCode.Forbidden, stale.status)
        assertTrue("reauthRequired" in fixture.felix.lastBody, fixture.felix.lastBody)
        // The admin account makes an Owner without reading content (the organization service, as its pages call it).
        val organizations = application.attributes[io.hiki.server.OrganizationsKey]
        val adminAccount = assertNotNull(accounts.adminAccount())
        val made = organizations.makeOwner(orgId, Actor.Person(adminAccount.id, null), fixture.adminId, asServerAdmin = true)
        assertIs<io.hiki.server.workspaces.OrgResult.Done<*>>(made)
        assertEquals(OrgRole.Owner, accounts.organizations.roleOf(orgId, fixture.adminId))
        // The admin account itself is the server's administrator: it can't be disabled, deleted or demoted.
        assertEquals(AdminResult.Failed(AuthRefusal.LastAdmin), accounts.admin.setDisabled(adminAccount.id, true, Actor.Cli))
        assertEquals(AdminResult.Failed(AuthRefusal.LastAdmin), accounts.admin.deleteUser(adminAccount.id, Actor.Cli))
        assertEquals(AdminResult.Failed(AuthRefusal.LastAdmin), accounts.admin.setServerRole(adminAccount.id, ServerRole.User, Actor.Cli))
        // ...and people's accounts don't get the server role any more.
        assertEquals(AdminResult.Failed(AuthRefusal.NotPossible), accounts.admin.setServerRole(fixture.felixId, ServerRole.Admin, Actor.Cli))
    }

    /** Owners set the server's name (the organization's name is the same value); the admin account can't. */
    @Test
    fun ownersNameTheServer() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val accounts = fixture.accounts
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Patch, "${SyncApi.PREFIX}/orgs/${fixture.orgId}", """{"name":"Ontic"}""").status, fixture.admin.lastBody)
        assertEquals("Ontic", accounts.admin.serverName())
        val adminAccount = assertNotNull(accounts.adminAccount())
        assertIs<AdminResult.Failed>(accounts.admin.updateSettings(Actor.Person(adminAccount.id, null), serverName = "Renamed"))
        assertEquals("Ontic", accounts.admin.serverName())
        assertIs<AdminResult.Done<*>>(accounts.admin.updateSettings(Actor.Person(fixture.adminId, null), serverName = "Ontic GmbH"))
        assertEquals("Ontic GmbH", assertNotNull(accounts.organizations.serverOrganization()).name)
    }

    /**
     * The agents overview (ui-admin-merged.md §3) for Owners and Admins: every agent of the organization's people with
     * counts only; revoking one agent's keys, a person's, and (the admin account) every key on the server. Audited.
     */
    @Test
    fun ownersAndAdminsSeeEveryAgentByCountsAndRevokeKeys() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val created = fixture.felix.json(HttpMethod.Post, "/api/v1/account/agents", """{"name":"Claude","keyName":"Laptop","keyExpiry":"never"}""")
        assertEquals(HttpStatusCode.Created, created.status, fixture.felix.lastBody)
        val agent = Json.parseToJsonElement(fixture.felix.lastBody).jsonObject
        val agentId = agent["agent"]!!.jsonObject["agentId"]!!.jsonPrimitive.content
        val secret = agent["secret"]!!.jsonPrimitive.content
        assertTrue(secret.startsWith(AgentLimits.KEY_PREFIX))
        val share = fixture.felix.json(
            HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/${fixture.workspaceB}/access/commands",
            """{"commands":[{"kind":"setEntry","pageId":"${fixture.workspaceBPage.value}","subject":{"kind":"agent","id":"$agentId"},"level":"view"}]}""",
        )
        assertEquals(HttpStatusCode.OK, share.status, fixture.felix.lastBody)
        val overview = "${SyncApi.PREFIX}/orgs/${fixture.orgId}/agents"
        assertEquals(HttpStatusCode.OK, fixture.admin.get(overview).status, fixture.admin.lastBody)
        val row = Json.parseToJsonElement(fixture.admin.lastBody).jsonObject["agents"]!!.jsonArray.single().jsonObject
        assertEquals("felix", row["ownerUsername"]!!.jsonPrimitive.content)
        assertEquals(1, row["keyCount"]!!.jsonPrimitive.int)
        assertEquals(1, row["workspaceCount"]!!.jsonPrimitive.int)
        assertEquals(1, row["pageCount"]!!.jsonPrimitive.int)
        assertEquals(emptyList(), fixture.leaks(fixture.admin.lastBody, { false }), "counts only, no titles")
        assertFalse(fixture.workspaceB in fixture.admin.lastBody, "no workspace ids either")
        // The served overview (§3): page counts per agent, its menu leads to Who has access with the agent picked.
        assertEquals(HttpStatusCode.OK, fixture.admin.get("/admin/agents").status, fixture.admin.lastBody.take(300))
        val agentsPage = fixture.admin.lastBody
        assertTrue("1 page in 1 workspace" in agentsPage && "Who has access: this agent" in agentsPage && "/admin/access?agent=$agentId" in agentsPage, agentsPage)
        assertEquals(emptyList(), fixture.leaks(agentsPage, { false }), "counts only, no titles")
        assertEquals(HttpStatusCode.OK, fixture.admin.get("/admin/access?agent=$agentId").status)
        val agentAccess = fixture.admin.lastBody
        assertTrue("Claude can’t reach any shared workspace." in agentAccess, "Felix's personal workspace isn't listed: $agentAccess")
        assertFalse("(@${ADMIN_ACCOUNT})" in agentAccess, "the admin account is nobody's person to pick")
        assertEquals(emptyList(), fixture.leaks(agentAccess, { false }), "nothing of a personal workspace")
        // A Member: 403; outside the organization: 404.
        assertEquals(HttpStatusCode.Forbidden, fixture.maria.get(overview).status)
        assertEquals(HttpStatusCode.NotFound, fixture.gina.get(overview).status)
        // Revoke this agent's keys: it stops at once.
        val whoami = browser("198.51.100.90")
        suspend fun agentWorks(): Boolean = whoami.send(HttpMethod.Get, AgentRoutes.ACCESS_PATH, bearerSecret = secret).status == HttpStatusCode.OK
        assertTrue(agentWorks())
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Post, "$overview/$agentId/revoke-keys", "{}").status, fixture.admin.lastBody)
        assertEquals(1, Json.parseToJsonElement(fixture.admin.lastBody).jsonObject["revoked"]!!.jsonPrimitive.int)
        assertFalse(agentWorks())
        // A form body is never applied (JSON only).
        assertEquals(HttpStatusCode.UnsupportedMediaType, fixture.admin.send(HttpMethod.Post, "${SyncApi.PREFIX}/orgs/${fixture.orgId}/members/${fixture.felixId.value}/revoke-agent-keys", form = true).status)
        // A new key, then all of Felix's keys; then a new key and every key on the server (the admin account's action).
        val key2 = fixture.felix.json(HttpMethod.Post, "/api/v1/account/agents/$agentId/keys", """{"name":"Desktop","expiry":"never"}""")
        assertEquals(HttpStatusCode.Created, key2.status, fixture.felix.lastBody)
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Post, "${SyncApi.PREFIX}/orgs/${fixture.orgId}/members/${fixture.felixId.value}/revoke-agent-keys", "{}").status)
        assertEquals(1, Json.parseToJsonElement(fixture.admin.lastBody).jsonObject["revoked"]!!.jsonPrimitive.int)
        fixture.felix.json(HttpMethod.Post, "/api/v1/account/agents/$agentId/keys", """{"name":"Phone","expiry":"never"}""")
        val adminAccount = assertNotNull(fixture.accounts.adminAccount())
        assertEquals(1, application.attributes[AgentServiceKey].revokeAllAgentKeys(Actor.Person(adminAccount.id, null)))
        val events = fixture.accounts.admin.auditEvents(actionPrefix = "agentKeys.").map { it.targetKind }
        assertEquals(listOf("server", "user", "agent"), events, "one summary event per revocation, newest first")
    }
}

/** A request as a client that sends no cookie but [bearerSecret], or a browser request; JSON `{}` (or an empty form) for writes. */
private suspend fun Browser.send(method: HttpMethod, path: String, bearerSecret: String? = null, form: Boolean = false) = request(method, path) {
    if (bearerSecret != null) header(HttpHeaders.Authorization, "Bearer $bearerSecret")
    if (method != HttpMethod.Get && method != HttpMethod.Head) {
        if (form) {
            setBody(io.ktor.client.request.forms.FormDataContent(io.ktor.http.Parameters.Empty))
        } else {
            contentType(ContentType.Application.Json)
            setBody("{}")
        }
    }
}
