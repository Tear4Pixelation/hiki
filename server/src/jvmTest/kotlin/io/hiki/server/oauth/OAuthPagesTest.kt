package io.hiki.server.oauth

import io.hiki.core.access.AgentId
import io.hiki.core.accounts.AgentKeyExpiries
import io.hiki.server.access.HostedCanaryFixture
import io.hiki.server.accounts.Actor
import io.hiki.server.accounts.Browser
import io.hiki.server.accounts.AuthPages
import io.hiki.server.accounts.ConsentWorkspace
import io.hiki.server.accounts.OAuthPages
import io.hiki.server.accounts.TEST_HOST
import io.hiki.server.accounts.browser
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * The approved consent page and its siblings (ui-oauth.md screens 1–5, decisions 1–7), as served: every part of the
 * consent, the unusual clients, signed out, Connected / Not connected, and the errors. Works without script: the
 * assertions read the served HTML only.
 */
class OAuthPagesTest {
    /** Opens an authorization request as Felix and loads its consent page; answers the consent path. */
    private suspend fun openConsent(
        fixture: HostedCanaryFixture,
        clientId: String,
        redirectUri: String = CLAUDE_CALLBACK,
        scope: String = "hiki:read hiki:write offline_access",
        person: Browser = fixture.felix,
    ): String {
        val opened = person.get(authorizePath(clientId, Pkce(), redirectUri = redirectUri, scope = scope))
        assertEquals(HttpStatusCode.SeeOther, opened.status, person.lastBody.take(400))
        val consentPath = assertNotNull(opened.headers[HttpHeaders.Location])
        assertEquals(HttpStatusCode.OK, person.get(consentPath).status, person.lastBody.take(400))
        return consentPath
    }

    /** The class of the submit button with [value] (`allow`, `cancel`). */
    private fun buttonClass(page: String, value: String): String =
        assertNotNull(Regex("""<button type="submit" class="([^"]*)"[^>]*value="$value"""").find(page), "no $value button").groupValues[1]

    private fun requestOf(consentPath: String): String = queryOf(consentPath).getValue("request")

    @Test
    fun theConsentPageHasEveryPartOfScreenOne() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val client = oauthClient()
        val clientId = client.register()
        val consentPath = openConsent(fixture, clientId)
        val page = fixture.felix.lastBody
        // The client (no logo: its initial), its checked domain, the promise, Acts as, what it may do.
        assertTrue("Connect Claude?" in page && "<span class=\"lead sq t\">C</span>" in page && ">claude.ai<" in page, page)
        assertTrue("Claude will act for you as an agent. It gets only what you share with it, never more than you can, never more than edit." in page)
        assertTrue("Acts as" in page && "@felix · $TEST_HOST" in page && "Use another account" in page && "form=\"otheraccount\"" in page)
        assertTrue("Search and read the pages it can reach" in page && "name=\"allowWrite\" value=\"true\" checked" in page, "Edit, which the person can turn off")
        // Decision 4: claude.ai is a known app: no First time, no banner; the filled Allow.
        assertFalse("First time" in page || "Not verified" in page || "class=\"banner" in page, page)
        assertTrue("filled" in buttonClass(page, "allow") && "text" in buttonClass(page, "cancel"))
        // Decision 1: one line, the new agent named after the client; no Change without agents to change to.
        assertTrue("New agent: Claude" in page && "Shown as “Claude · Felix’s agent” where it has access" in page && "data-agent-change" !in page, page)
        // Decision 2, variant C: Nothing yet (chosen) or Whole workspaces, whose picks CSS shows.
        assertTrue("name=\"accessmode\" value=\"none\" checked" in page && "name=\"accessmode\" value=\"pick\"" in page && "class=\"wspicks\"" in page, page)
        assertTrue("name=\"access:${fixture.workspaceB}\" value=\"edit\"" in page, "Felix may give edit in his own workspace")
        // Phone: the actions again in the pinned bottom column, posting the step's form.
        assertTrue(Regex("""class="form-actions column-actions"><button type="submit" class="btn text state" name="action" value="cancel" form="stepform"""").containsMatchIn(page), page)

        // Decision 3: with an agent called Claude, the new one is "Claude (claude.ai)"; Change appears.
        val created = fixture.accounts.agents.create(fixture.felixId, "Claude", "Laptop", AgentKeyExpiries.NEVER, Actor.Person(fixture.felixId, null))
        assertTrue(created is io.hiki.server.accounts.AgentChange.Done<*>)
        fixture.felix.get(consentPath)
        val named = fixture.felix.lastBody
        assertTrue("New agent: Claude (claude.ai)" in named && "data-agent-change" in named, named)
        // Without script, Change is a link to the same page with the agents listed; the hidden list's radios are off.
        assertTrue("href=\"$consentPath&amp;agent=choose\"" in named && Regex("""id="agentlist" hidden""").containsMatchIn(named), named)
        assertTrue(Regex("""name="agent" value="new" checked disabled""").containsMatchIn(named), named)
        fixture.felix.get("$consentPath&agent=choose")
        val listed = fixture.felix.lastBody
        assertTrue("id=\"agentline\"" !in listed && "New agent “Claude (claude.ai)”" in listed && "Your agent · keeps its access" in listed, listed)
        assertTrue(Regex("""type="radio" class="rb" name="agent" value="new" checked>""").containsMatchIn(listed), listed)
        assertTrue("class=\"access-keep\"" in listed && "Keeps its access" in listed, "an existing agent keeps its own access")

        // Allow with "Nothing yet": its workspace picks are ignored; the Connected page goes back to claude.ai.
        fixture.felix.post(
            "/oauth/authorize",
            mapOf(
                "request" to requestOf(consentPath), "action" to "allow", "agent" to "new", "agentName" to "Claude (claude.ai)", "allowWrite" to "true",
                "accessmode" to "none", "access:${fixture.workspaceB}" to "edit",
            ),
        )
        val done = fixture.felix.lastBody
        assertTrue("Connected" in done && "Returning to Claude…" in done && "New agent · No access yet" in done && "Return to claude.ai" in done, done)
        assertTrue(returnUrlOf(done).startsWith("$CLAUDE_CALLBACK?code="))
        val agent = fixture.accounts.agents.agentsOf(fixture.felixId).single { it.name == "Claude (claude.ai)" }
        assertTrue(fixture.accounts.agents.workspacesOf(agent.id).isEmpty(), "Nothing yet means no workspace")
    }

    @Test
    fun wholeWorkspacesAndAReadOnlyRequest() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val client = oauthClient()
        val clientId = client.register()
        val consentPath = openConsent(fixture, clientId, scope = "hiki:read")
        val page = fixture.felix.lastBody
        // A read-only request: no Edit row, and Can edit is disabled with the reason.
        assertFalse("name=\"allowWrite\"" in page)
        assertTrue(Regex("""<label data-why="Claude asked to read only" title="Claude asked to read only"><input type="radio" name="access:${fixture.workspaceB}" value="edit" disabled""").containsMatchIn(page), page)
        fixture.felix.post(
            "/oauth/authorize",
            mapOf("request" to requestOf(consentPath), "action" to "allow", "agent" to "new", "agentName" to "Reader", "accessmode" to "pick", "access:${fixture.workspaceB}" to "view"),
        )
        val done = fixture.felix.lastBody
        assertTrue("Connected" in done && "Can view on" in done && "(whole workspace)" in done, done)
        val agent = fixture.accounts.agents.agentsOf(fixture.felixId).single { it.name == "Reader" }
        assertEquals(listOf(fixture.workspaceB), fixture.accounts.agents.workspacesOf(agent.id))
    }

    @Test
    fun aWorkspaceWhereThePersonMayNotAddAgentsIsGreyedOut() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val client = oauthClient()
        val clientId = client.register()
        val consentPath = openConsent(fixture, clientId)
        val accounts = fixture.accounts
        val request = assertNotNull(accounts.oauth.request(requestOf(consentPath)))
        val view = accounts.oauth.consentView(request, accounts.user(fixture.felixId)!!)
        val blocked = view.copy(workspaces = view.workspaces + ConsentWorkspace("ws-board", "Board", personal = false, maxLevel = null))
        val page = OAuthPages.consent(AuthPages.Context("Hiki", true, TEST_HOST, null), "csrf", blocked).html
        assertTrue("You can’t add agents in <b>Board</b>: its Admins decide who may. You can connect Claude, but you can’t share pages there with it." in page, page)
        assertTrue(Regex("""<div class="citem tall dis"><span class="lead sq">B</span><div class="body"><div class="headline">Board</div><div class="support">Admins decide who may add agents here""").containsMatchIn(page), page)
        assertFalse("access:ws-board" in page, "no level to pick there")
    }

    @Test
    fun unusualClientsFirstTimeLocalUnverifiedAndMismatched() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val network = FakeMetadataTransport()
        fixture.accounts.oauth.clients.transport = network
        val client = oauthClient()

        // An unknown, checked domain: First time and the info banner, until it has connected once.
        val notes = "https://notes-helper.app/oauth/client.json"
        network.publish(notes, listOf("https://notes-helper.app/callback"), name = "Notes Helper")
        openConsent(fixture, notes, redirectUri = "https://notes-helper.app/callback")
        val firstTime = fixture.felix.lastBody
        assertTrue("First time" in firstTime && "You haven’t connected <b>notes-helper.app</b> before." in firstTime && "filled" in buttonClass(firstTime, "allow"), firstTime)
        connect(fixture, fixture.felix, client, notes, fields = mapOf("agent" to "new", "agentName" to "Notes Helper"), redirectUri = "https://notes-helper.app/callback")
        openConsent(fixture, notes, redirectUri = "https://notes-helper.app/callback")
        assertFalse("First time" in fixture.felix.lastBody, "seen now")
        // Per person: Felix's connection tells Maria nothing; for her it's still the first time.
        openConsent(fixture, notes, redirectUri = "https://notes-helper.app/callback", person = fixture.maria)
        assertTrue("First time" in fixture.maria.lastBody, "another person's connection doesn't count")

        // Decision 4 by metadata document: chatgpt.com is known.
        val chatgpt = "https://chatgpt.com/oauth/mcp-client.json"
        network.publish(chatgpt, listOf("https://chatgpt.com/connector_platform_oauth_redirect"), name = "ChatGPT")
        openConsent(fixture, chatgpt, redirectUri = "https://chatgpt.com/connector_platform_oauth_redirect")
        val known = fixture.felix.lastBody
        assertTrue("Connect ChatGPT?" in known && "First time" !in known && "class=\"banner" !in known, known)

        // Decision 5: a known app's name from another domain: the warning tone, the name in quotes, the tonal Allow.
        val lookalike = "https://gpt-tools.example/client.json"
        network.publish(lookalike, listOf("https://gpt-tools.example/callback"), name = "ChatGPT")
        openConsent(fixture, lookalike, redirectUri = "https://gpt-tools.example/callback")
        val mismatched = fixture.felix.lastBody
        assertTrue("Connect “ChatGPT”?" in mismatched && "Name doesn’t match" in mismatched && "but it connects from <b>gpt-tools.example</b>, not from chatgpt.com" in mismatched, mismatched)
        assertTrue("tonal" in buttonClass(mismatched, "allow"))

        // A local tool by metadata document (Claude Code): allowed, a row saying it returns to this computer.
        val claudeCode = "https://claude.ai/oauth/claude-code-client-metadata"
        network.publish(claudeCode, listOf("http://localhost/callback"), name = "Claude Code")
        val localPath = openConsent(fixture, claudeCode, redirectUri = "http://localhost:53682/callback")
        val local = fixture.felix.lastBody
        assertTrue("claude.ai · a tool on your computer" in local && "Returns to this computer" in local && "localhost:53682 · the answer never leaves this computer" in local, local)
        assertFalse("Not verified" in local || "First time" in local)
        fixture.felix.post("/oauth/authorize", mapOf("request" to requestOf(localPath), "action" to "allow", "agent" to "new", "agentName" to "Claude Code", "allowWrite" to "true"))
        val localDone = fixture.felix.lastBody
        assertTrue("Go back to Claude Code. You can close this tab." in localDone && returnUrlOf(localDone).startsWith("http://localhost:53682/callback?code="), localDone)

        // Decision 6: a registration's own claims can't be checked: Not verified, quotes, warning banner, tonal Allow.
        val bridge = client.register("Claude", listOf("https://mcp-bridge.example/callback"))
        openConsent(fixture, bridge, redirectUri = "https://mcp-bridge.example/callback")
        val unverified = fixture.felix.lastBody
        assertTrue("Not verified" in unverified && "mcp-bridge.example · its address couldn’t be checked" in unverified && "Hiki couldn’t check this app." in unverified, unverified)
        assertTrue("Connect “Claude”?" in unverified && "tonal" in buttonClass(unverified, "allow"))
        // A registered loopback tool is unverified too, and still says where it returns.
        val tool = client.register("Some tool", listOf("http://127.0.0.1/callback"))
        openConsent(fixture, tool, redirectUri = "http://127.0.0.1:4000/callback")
        assertTrue("Not verified" in fixture.felix.lastBody && "127.0.0.1:4000 · the answer never leaves this computer" in fixture.felix.lastBody)
    }

    @Test
    fun stepUpSignedOutExpiredAndErrors() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val client = oauthClient()
        val clientId = client.register()
        // Decision 7: read first, then the client asks to edit: the step-up page, then "Claude can edit now".
        val reader = connect(fixture, fixture.felix, client, clientId, fields = mapOf("agent" to "new", "agentName" to "Claude"), scope = "hiki:read")
        val stepPath = openConsent(fixture, clientId)
        val stepUp = fixture.felix.lastBody
        assertTrue("Claude wants to edit too" in stepUp && "Allow editing" in stepUp && "Not now" in stepUp && "name=\"agent\" value=\"${reader.agentId}\"" in stepUp, stepUp)
        // The page's own hidden fields: the connected agent, and writing.
        fixture.felix.post("/oauth/authorize", mapOf("request" to requestOf(stepPath), "action" to "allow", "agent" to reader.agentId, "allowWrite" to "true"))
        assertTrue("Claude can edit now" in fixture.felix.lastBody && "Your agent · can now read and edit" in fixture.felix.lastBody, fixture.felix.lastBody)

        // Screen 3: signed out, the normal sign-in names the client.
        val stranger = browser("192.0.2.140")
        val opened = stranger.get(authorizePath(clientId, Pkce()))
        val toLogin = stranger.get(opened.headers[HttpHeaders.Location]!!)
        assertEquals(HttpStatusCode.SeeOther, toLogin.status)
        stranger.get(toLogin.headers[HttpHeaders.Location]!!)
        assertTrue("Sign in to connect Claude to Hiki." in stranger.lastBody, stranger.lastBody.take(600))

        // Cancel: Not connected, back with access_denied.
        val cancelPath = openConsent(fixture, clientId)
        fixture.felix.post("/oauth/authorize", mapOf("request" to requestOf(cancelPath), "action" to "cancel"))
        assertTrue("Not connected" in fixture.felix.lastBody && "Claude got no access. Returning to Claude…" in fixture.felix.lastBody)
        assertEquals("access_denied", queryOf(returnUrlOf(fixture.felix.lastBody))["error"])

        // Expired: "Back to Claude" with access_denied while the request is still stored.
        val expiredPath = openConsent(fixture, clientId)
        fixture.server.clock.advance(11.minutes)
        assertEquals(HttpStatusCode.Gone, fixture.felix.get(expiredPath).status)
        val expired = fixture.felix.lastBody
        assertTrue("This request expired" in expired && "Connect again from Claude." in expired && "Back to Claude" in expired, expired)
        val back = assertNotNull(Regex("""<a class="btn tonal state" href="([^"]+)">Back to Claude""").find(expired)).groupValues[1].replace("&amp;", "&")
        assertTrue(back.startsWith("$CLAUDE_CALLBACK?error=access_denied"), back)
        // A request that never existed: the plain expired page, no way back anywhere.
        fixture.felix.get("/oauth/authorize?request=unknown")
        assertFalse("Back to" in fixture.felix.lastBody)

        // An invalid or mismatched redirect: one generic page that names no app and links nowhere.
        val invalid = fixture.felix.get(authorizePath(clientId, Pkce(), redirectUri = "https://evil.example/callback"))
        assertEquals(HttpStatusCode.BadRequest, invalid.status)
        val invalidPage = fixture.felix.lastBody
        assertTrue("This request isn’t valid" in invalidPage && "Claude" !in invalidPage && "evil.example" !in invalidPage && "<a " !in invalidPage, invalidPage)

        // The admin account: "It only administers the server", Switch account (signs in with one's own).
        val admin = OAuthPages.notForThisAccount(AuthPages.Context("Hiki", true, TEST_HOST, null), "Claude", "/oauth/authorize?request=abc").html
        assertTrue("This account can’t connect agents" in admin && "It only administers the server." in admin && "Switch account" in admin, admin)
        assertTrue("href=\"/login?next=%2Foauth%2Fauthorize%3Frequest%3Dabc\"" in admin, admin)
        assertTrue(fixture.accounts.oauth.connectionsOf(fixture.felixId, AgentId(reader.agentId))!!.isNotEmpty())
    }
}
