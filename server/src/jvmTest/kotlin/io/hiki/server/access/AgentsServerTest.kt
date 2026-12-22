package io.hiki.server.access

import io.hiki.core.access.AccessCommand
import io.hiki.core.access.AccessLevel
import io.hiki.core.access.AgentId
import io.hiki.core.access.Subject
import io.hiki.core.accounts.AgentLimits
import io.hiki.core.model.PageId
import io.hiki.core.sync.SyncApi
import io.hiki.server.AgentRoutes
import io.hiki.server.Principal
import io.hiki.server.accounts.Actor
import io.hiki.server.accounts.Browser
import io.hiki.server.accounts.TEST_HOST
import io.hiki.server.accounts.browser
import io.hiki.server.accounts.longOrNull
import io.hiki.server.limitSessionKey
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.header
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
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
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes

/**
 * M9.4 on a real hosted server (docs/accounts.md 17): agents and their keys (shown once, hashed at rest, revoked,
 * expired, a deleted or disabled owner), the agent principal fenced to its one route (never sync, the socket, account,
 * admin, share or member routes), the granting rules (owner only, "may add agents", the Agents row, pages the owner can
 * edit, at most Edit), the owner cap on what an agent reaches, and the cleanup when an agent or its owner goes.
 *
 * The fixture's A is a shared workspace (Maria an Editor, Gina a guest); B is Felix's personal one with canaries.
 */
class AgentsServerTest {
    private fun body(browser: Browser): JsonObject = Json.parseToJsonElement(browser.lastBody).jsonObject

    private fun JsonObject.text(key: String): String? = this[key]?.jsonPrimitive?.content

    private class CreatedAgent(val agentId: String, val secret: String, val keyId: String)

    private suspend fun Browser.createAgent(name: String, expiry: String = "never"): CreatedAgent {
        val response = json(HttpMethod.Post, "/api/v1/account/agents", """{"name":"$name","keyName":"Laptop","keyExpiry":"$expiry"}""")
        assertEquals(HttpStatusCode.Created, response.status, lastBody)
        val created = Json.parseToJsonElement(lastBody).jsonObject
        val secret = created["secret"]!!.jsonPrimitive.content
        assertTrue(secret.startsWith(AgentLimits.KEY_PREFIX), secret.take(12))
        assertTrue(created["mcpUrl"]!!.jsonPrimitive.content.endsWith("/mcp"))
        assertTrue(secret in created["mcpConfig"]!!.jsonPrimitive.content, "the snippet carries the key once")
        return CreatedAgent(created["agent"]!!.jsonObject.text("agentId")!!, secret, created["key"]!!.jsonObject.text("keyId")!!)
    }

    private suspend fun Browser.share(workspace: String, pageId: PageId, kind: String, id: String?, level: String?): HttpStatusCode {
        val subject = if (id == null) """{"kind":"$kind"}""" else """{"kind":"$kind","id":"$id"}"""
        val levelJson = if (level == null) "null" else "\"$level\""
        return json(
            HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/$workspace/access/commands",
            """{"commands":[{"kind":"setEntry","pageId":"${pageId.value}","subject":$subject,"level":$levelJson}]}""",
        ).status
    }

    /** A client of the agent key [secret] (no cookies): what an MCP client sends. */
    private suspend fun Browser.asAgent(method: HttpMethod, path: String, secret: String, json: String? = null) = request(method, path) {
        header(HttpHeaders.Authorization, "Bearer $secret")
        if (json != null) {
            contentType(ContentType.Application.Json)
            setBody(json)
        }
    }

    private suspend fun ApplicationTestBuilder.whoami(secret: String): Pair<HttpStatusCode, String> {
        val agent = browser("198.51.100.40")
        val status = agent.asAgent(HttpMethod.Get, AgentRoutes.ACCESS_PATH, secret).status
        return status to agent.lastBody
    }

    private fun refused(browser: Browser, status: HttpStatusCode, expected: HttpStatusCode, reason: String?) {
        assertEquals(expected, status, browser.lastBody)
        if (reason != null) assertTrue(reason in browser.lastBody, "$reason: ${browser.lastBody}")
    }

    @Test
    fun aKeyIsShownOnceStoredHashedAndStopsWhenRevokedExpiredOrItsOwnerGoes() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val felix = fixture.felix
        val claude = felix.createAgent("Claude")
        // Listed without any secret; keys without secrets.
        assertEquals(HttpStatusCode.OK, felix.get("/api/v1/account/agents").status)
        assertFalse(claude.secret in felix.lastBody)
        val listed = body(felix)["agents"]!!.jsonArray.single().jsonObject
        assertEquals("Claude", listed.text("name"))
        assertEquals(1, listed["keyCount"]!!.jsonPrimitive.int)
        assertEquals(HttpStatusCode.OK, felix.get("/api/v1/account/agents/${claude.agentId}/keys").status)
        assertFalse(claude.secret in felix.lastBody)
        // Nobody else manages Felix's agents: 404.
        assertEquals(HttpStatusCode.NotFound, fixture.maria.get("/api/v1/account/agents/${claude.agentId}/keys").status)
        assertEquals(HttpStatusCode.NotFound, fixture.maria.request(HttpMethod.Delete, "/api/v1/account/agents/${claude.agentId}").status)
        assertEquals(HttpStatusCode.OK, fixture.maria.get("/api/v1/account/agents").status)
        assertEquals(0, body(fixture.maria)["agents"]!!.jsonArray.size)
        // At rest: the hash only; the audit log never holds the key.
        val accounts = fixture.accounts
        val stored = accounts.database.transaction { query("SELECT secret_hash FROM agent_keys") { it.text(0) } }
        assertEquals(1, stored.size)
        assertEquals(io.hiki.server.accounts.hashSecret(claude.secret), stored.single())
        val audit = accounts.database.transaction { query("SELECT action || detail_json || COALESCE(target_id, '') FROM audit_events") { it.text(0) } }
        assertTrue(audit.none { claude.secret in it || claude.secret.removePrefix(AgentLimits.KEY_PREFIX) in it }, "no key in the audit log")
        assertTrue(audit.any { it.startsWith("agent.created") } && audit.any { it.startsWith("agentKey.created") })

        // The key works (its own route), and records its use at most once a minute.
        assertEquals(HttpStatusCode.OK, whoami(claude.secret).first)
        val firstUse = accounts.database.transaction { queryOne("SELECT last_used_at FROM agent_keys") { it.longOrNull(0) } }
        assertNotNull(firstUse)
        // A wrong key, a key without the prefix, a truncated key: nothing.
        assertEquals(HttpStatusCode.Unauthorized, whoami(claude.secret.dropLast(1) + "x").first)
        assertEquals(HttpStatusCode.Unauthorized, whoami(claude.secret.removePrefix(AgentLimits.KEY_PREFIX)).first)

        // A second key with 30 days: works, then expires.
        assertEquals(HttpStatusCode.Created, felix.json(HttpMethod.Post, "/api/v1/account/agents/${claude.agentId}/keys", """{"name":"CI","expiry":"30d"}""").status, felix.lastBody)
        val ciSecret = body(felix).text("secret")!!
        assertNotNull(body(felix)["key"]!!.jsonObject.text("expiresAt"))
        assertEquals(HttpStatusCode.OK, whoami(ciSecret).first)
        fixture.server.clock.advance(31.days)
        assertEquals(HttpStatusCode.Unauthorized, whoami(ciSecret).first, "expired")
        assertEquals(HttpStatusCode.OK, whoami(claude.secret).first, "a key without expiry still works")
        // (Felix's browser session ended with the 31 days; the directory answers what the keys route would.)
        val now = fixture.server.clock.now()
        assertEquals(listOf("active", "expired"), accounts.agents.keysOf(fixture.felixId, AgentId(claude.agentId))!!.map { it.status(now) })
        val felixAgain = browser("192.0.2.31")
        io.hiki.server.accounts.signInThroughLogin(felixAgain, "felix", io.hiki.server.accounts.GOOD_PASSWORD)

        // Revoked: at once (the cache is evicted).
        assertEquals(HttpStatusCode.OK, felixAgain.request(HttpMethod.Delete, "/api/v1/account/agents/${claude.agentId}/keys/${claude.keyId}").status, felixAgain.lastBody)
        assertEquals("revoked", body(felixAgain).text("status"))
        assertEquals(HttpStatusCode.Unauthorized, whoami(claude.secret).first, "revoked")

        // A disabled owner's keys end at once and stay revoked when enabled again (guest accounts decision 2026-11-30,
        // for every account); the agent stays and takes a new key. A deleted owner's agents are gone.
        val bot = felixAgain.createAgent("Bot")
        assertEquals(HttpStatusCode.OK, whoami(bot.secret).first)
        val admin = Actor.Person(fixture.adminId, null)
        accounts.admin.setDisabled(fixture.felixId, true, admin)
        assertEquals(HttpStatusCode.Unauthorized, whoami(bot.secret).first, "disabled owner")
        val disabledAt = fixture.server.clock.now()
        assertEquals(listOf("revoked"), accounts.agents.keysOf(fixture.felixId, AgentId(bot.agentId))!!.map { it.status(disabledAt) })
        val auditedRevocations = accounts.database.transaction {
            query("SELECT detail_json FROM audit_events WHERE action = 'agentKey.revoked'") { it.text(0) }
        }
        assertTrue(auditedRevocations.any { "accountDisabled" in it }, "audited: $auditedRevocations")
        accounts.admin.setDisabled(fixture.felixId, false, admin)
        assertEquals(HttpStatusCode.Unauthorized, whoami(bot.secret).first, "enabled again: the old key stays revoked")
        val botAgain = browser("192.0.2.32")
        io.hiki.server.accounts.signInThroughLogin(botAgain, "felix", io.hiki.server.accounts.GOOD_PASSWORD)
        assertEquals(HttpStatusCode.Created, botAgain.json(HttpMethod.Post, "/api/v1/account/agents/${bot.agentId}/keys", """{"name":"Again"}""").status, botAgain.lastBody)
        val newSecret = body(botAgain).text("secret")!!
        assertEquals(HttpStatusCode.OK, whoami(newSecret).first, "a new key works")
        accounts.admin.deleteUser(fixture.felixId, admin)
        assertEquals(HttpStatusCode.Unauthorized, whoami(newSecret).first, "deleted owner")
        val live = accounts.database.transaction { query("SELECT id FROM agents WHERE deleted_at IS NULL") { it.text(0) } }
        assertTrue(live.isEmpty(), "the owner's agents are deleted with the account: $live")
    }

    @Test
    fun anAgentKeyReachesNothingButItsOwnRoute() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val claude = fixture.felix.createAgent("Claude")
        assertEquals(HttpStatusCode.OK, fixture.felix.share(fixture.workspaceB, fixture.workspaceBPage, "agent", claude.agentId, "edit"), fixture.felix.lastBody)
        val problems = ArrayList<String>()
        var index = 0
        for (route in routesOf(builder = this)) {
            val (method, template) = route.split(' ', limit = 2)
            if (!(template.startsWith("/api/") || template.startsWith("/admin") || template.startsWith("/account"))) continue
            if (route == "GET ${SyncApi.SYNC_SOCKET_PATH}" || route == "GET ${AgentRoutes.ACCESS_PATH}" || method == "ANY") continue
            val path = template.replace("{workspaceId}", fixture.workspaceB).replace("{pageId}", fixture.workspaceBPage.value)
                .replace("{userId}", fixture.felixId.value).replace("{agentId}", claude.agentId).replace("{keyId}", claude.keyId)
                .replace("{id}", fixture.workspaceB).replace("{orgId}", fixture.orgId).replace("{groupId}", fixture.orgGroupId)
                .replace("{area}", "users").replace("{file}", "x.css").replace("{token}", "x")
                .replace(Regex("""\{[^}]+}"""), "00000000-0000-7000-8000-000000000001")
            // The same request without any credential and with the agent's key, each from its own address.
            index++
            val anonymous = browser("203.0.113.${index % 250 + 1}")
            val agent = browser("198.18.${index / 250}.${index % 250 + 1}")
            val httpMethod = HttpMethod.parse(method)
            val requestBody = if (httpMethod == HttpMethod.Get || httpMethod == HttpMethod.Delete) null else "{}"
            val withoutKey = anonymous.request(httpMethod, path) { if (requestBody != null) { contentType(ContentType.Application.Json); setBody(requestBody) } }.status
            val withKey = agent.asAgent(httpMethod, path, claude.secret, requestBody).status
            if (withKey != withoutKey) problems += "$route: agent $withKey, anonymous $withoutKey: ${agent.lastBody.take(160)}"
            if (fixture.workspaceBCanaries.any { it in agent.lastBody }) problems += "$route: canaries of B"
        }
        assertEquals(emptyList(), problems)
        // The sync routes explicitly: feed, push, the workspace list.
        val agent = browser("198.51.100.41")
        assertEquals(HttpStatusCode.Unauthorized, agent.asAgent(HttpMethod.Get, SyncApi.workspaceFeedPath(fixture.workspaceB), claude.secret).status)
        assertEquals(HttpStatusCode.Unauthorized, agent.asAgent(HttpMethod.Post, SyncApi.workspaceOperationsPath(fixture.workspaceB), claude.secret, """{"operations":[]}""").status)
        assertEquals(HttpStatusCode.Unauthorized, agent.asAgent(HttpMethod.Get, SyncApi.WORKSPACES_PATH, claude.secret).status)
        assertEquals(HttpStatusCode.Unauthorized, agent.asAgent(HttpMethod.Get, "${SyncApi.PREFIX}/me", claude.secret).status)
        // The socket: neither the upgrade's header nor the first message opens it.
        val client = createClient { install(WebSockets) }
        client.webSocket(SyncApi.SYNC_SOCKET_PATH, request = {
            header(HttpHeaders.Host, TEST_HOST)
            header(HttpHeaders.Authorization, "Bearer ${claude.secret}")
        }) {
            val frame = incoming.receiveCatching().getOrNull()
            assertTrue(frame == null || frame is Frame.Close, "closed: $frame")
        }
        client.webSocket(SyncApi.SYNC_SOCKET_PATH, request = { header(HttpHeaders.Host, TEST_HOST) }) {
            send(Frame.Text("""{"token":"${claude.secret}"}"""))
            val frame = incoming.receiveCatching().getOrNull()
            assertTrue(frame == null || frame is Frame.Close, "closed: $frame")
        }
        // Its own rate-limit key.
        assertEquals("a:${claude.agentId}", Principal.Agent(AgentId(claude.agentId), fixture.felixId, claude.keyId).limitSessionKey)
    }

    private fun routesOf(builder: ApplicationTestBuilder): List<String> = io.hiki.server.access.routesOf(builder.application)

    @Test
    fun onlyTheOwnerAddsTheirAgentWithMayAddAgentsWhereAgentsAreOnAndAtMostTheirLevel() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val admin = fixture.admin
        val maria = fixture.maria
        val shared = "${SyncApi.WORKSPACE_PREFIX}/${fixture.workspaceA}"
        val page = fixture.canaryWorkspace.open
        val helper = maria.createAgent("Helper")
        // No "may add agents" yet (an Editor of a shared workspace).
        refused(maria, maria.share(fixture.workspaceA, page, "agent", helper.agentId, "view"), HttpStatusCode.Forbidden, "mayNotAddAgents")
        assertEquals(HttpStatusCode.OK, maria.get("$shared/pages/${page.value}/share").status, maria.lastBody)
        assertEquals("noPermission", body(maria).text("addAgentRefusal"))
        assertEquals(listOf(helper.agentId), body(maria)["myAgents"]!!.jsonArray.map { it.jsonObject.text("agentId") })
        // An Admin gives her the switch: she adds her agent; never Full.
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Put, "$shared/members/${fixture.mariaId.value}/may-add-agents", """{"allowed":true}""").status, admin.lastBody)
        refused(maria, maria.share(fixture.workspaceA, page, "agent", helper.agentId, "full"), HttpStatusCode.Conflict, "agentAtMostEdit")
        assertEquals(HttpStatusCode.OK, maria.share(fixture.workspaceA, page, "agent", helper.agentId, "edit"), maria.lastBody)
        // Someone else can't add (or raise) her agent; an Admin (Full) may lower and remove it.
        refused(admin, admin.share(fixture.workspaceA, fixture.canaryWorkspace.hidden, "agent", helper.agentId, "view"), HttpStatusCode.Forbidden, "agentGrantNeedsOwner")
        assertEquals(HttpStatusCode.OK, admin.share(fixture.workspaceA, page, "agent", helper.agentId, "view"), admin.lastBody)
        refused(admin, admin.share(fixture.workspaceA, page, "agent", helper.agentId, "edit"), HttpStatusCode.Forbidden, "agentGrantNeedsOwner")
        // Felix's agent (not here) reads as unknown to Maria.
        val felixAgent = fixture.felix.createAgent("Felix bot")
        refused(maria, maria.share(fixture.workspaceA, page, "agent", felixAgent.agentId, "view"), HttpStatusCode.NotFound, null)
        // The share dialog: the row, its real level, the Agents row.
        assertEquals(HttpStatusCode.OK, maria.get("$shared/pages/${page.value}/share").status)
        val dialog = body(maria)
        val row = dialog["agents"]!!.jsonArray.single().jsonObject
        assertEquals("Helper", row.text("name"))
        assertEquals(true, row["yours"]!!.jsonPrimitive.boolean)
        assertEquals("view", row.text("level"))
        assertEquals("view", row.text("effectiveLevel"))
        assertNull(dialog["agentsRow"]!!.jsonObject.text("level"))
        assertEquals(true, dialog["myAgents"]!!.jsonArray.single().jsonObject["here"]!!.jsonPrimitive.boolean)
        assertNull(dialog.text("addAgentRefusal"))
        // The Agents row: Full holders set it; No access refuses new agents and caps the existing one at nothing.
        assertEquals(HttpStatusCode.OK, admin.share(fixture.workspaceA, page, "agents", null, "none"), admin.lastBody)
        refused(maria, maria.share(fixture.workspaceA, fixture.canaryWorkspace.moved, "agent", helper.agentId, "edit"), HttpStatusCode.Forbidden, "agentsOffHere")
        val (status, whoami) = whoami(helper.secret)
        assertEquals(HttpStatusCode.OK, status)
        assertTrue(page.value !in whoami && fixture.workspaceA !in whoami, "capped at nothing: $whoami")
        assertEquals(HttpStatusCode.OK, admin.share(fixture.workspaceA, page, "agents", null, null), admin.lastBody)
        // Raise again (the owner), and the agent reaches the page, editable.
        assertEquals(HttpStatusCode.OK, maria.share(fixture.workspaceA, page, "agent", helper.agentId, "edit"), maria.lastBody)
        val access = Json.parseToJsonElement(whoami(helper.secret).second).jsonObject
        val workspaceA = access["workspaces"]!!.jsonArray.map { it.jsonObject }.single { it.text("workspaceId") == fixture.workspaceA }
        val root = workspaceA["roots"]!!.jsonArray.map { it.jsonObject }.single { it.text("pageId") == page.value }
        assertEquals("edit", root.text("level"))
        assertEquals(true, root["canCreateSubpages"]!!.jsonPrimitive.boolean)
        assertEquals(false, workspaceA["canCreateTopLevel"]!!.jsonPrimitive.boolean)
        // Gina (a guest outside the organization, View on `shared`): a flag written for her counts for nothing (M9.3),
        // and a page she can't see reads as unknown. (Pages the owner can only view: core's AgentAccessTest.)
        fixture.open(fixture.workspaceA).service.applyAccessCommand("u:${fixture.adminId.value}", AccessCommand.SetMayAddAgents(Subject.User(fixture.ginaId), true), preAuthorized = true)
        val ginaAgent = fixture.gina.createAgent("Gina bot")
        refused(fixture.gina, fixture.gina.share(fixture.workspaceA, fixture.canaryWorkspace.shared, "agent", ginaAgent.agentId, "view"), HttpStatusCode.Forbidden, "mayNotAddAgents")
        refused(fixture.gina, fixture.gina.share(fixture.workspaceA, fixture.canaryWorkspace.hidden, "agent", ginaAgent.agentId, "view"), HttpStatusCode.NotFound, null)
        // The members' agents and Who has access name her agent for Admins only.
        assertEquals(HttpStatusCode.OK, admin.get("$shared/members/${fixture.mariaId.value}/agents").status, admin.lastBody)
        assertEquals(listOf("Helper"), body(admin)["agents"]!!.jsonArray.map { it.jsonObject.text("name") })
        assertEquals(HttpStatusCode.NotFound, maria.get("$shared/members/${fixture.mariaId.value}/agents").status)
        assertEquals(HttpStatusCode.OK, admin.get("$shared/access/holders").status)
        val holder = body(admin)["agents"]!!.jsonArray.single().jsonObject
        assertEquals("Maria", holder.text("ownerName"))
        assertEquals(2, holder["editableCount"]!!.jsonPrimitive.int, "open and its subpage moved")
        // The owner loses access: the agent at once too (Maria removed from A).
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Post, "$shared/members/set", """{"changes":[{"kind":"user","id":"${fixture.mariaId.value}","role":null,"mayAddAgents":false}]}""").status, admin.lastBody)
        val after = whoami(helper.secret).second
        assertTrue(fixture.workspaceA !in after && page.value !in after, "the owner left: $after")
    }

    @Test
    fun anAgentNeverSeesWhatItsOwnerCantAndDeletionRemovesItsGrantsEverywhere() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val felix = fixture.felix
        val claude = felix.createAgent("Claude")
        val agentId = AgentId(claude.agentId)
        // A stale grant in A, where Felix sees nothing (written directly, as if left from before): the agent sees nothing.
        val workspaceA = fixture.open(fixture.workspaceA)
        workspaceA.service.applyAccessCommand("u:${fixture.adminId.value}", AccessCommand.SetEntry(fixture.canaryWorkspace.hidden, Subject.Agent(agentId), AccessLevel.Edit), preAuthorized = true)
        workspaceA.service.applyAccessCommand("u:${fixture.adminId.value}", AccessCommand.SetAgentGrant(agentId, AccessLevel.Edit), preAuthorized = true)
        fixture.accounts.agents.recordWorkspace(agentId, fixture.workspaceA)
        // In B: one page, and the workspace-level grant (the personal owner's own agent).
        assertEquals(HttpStatusCode.OK, felix.share(fixture.workspaceB, fixture.workspaceBPage, "agent", claude.agentId, "view"), felix.lastBody)
        assertEquals(HttpStatusCode.OK, felix.json(HttpMethod.Put, "${SyncApi.WORKSPACE_PREFIX}/${fixture.workspaceB}/agents/${claude.agentId}/workspace-grant", """{"level":"edit"}""").status, felix.lastBody)
        val (status, whoami) = whoami(claude.secret)
        assertEquals(HttpStatusCode.OK, status, whoami)
        assertTrue(fixture.workspaceA !in whoami, "A: its owner sees nothing there, so neither does it: $whoami")
        assertEquals(emptyList(), fixture.canaryWorkspace.canaries.keys.filter { it in whoami }, "no canary of A")
        val access = Json.parseToJsonElement(whoami).jsonObject
        val workspaceB = access["workspaces"]!!.jsonArray.single().jsonObject
        assertEquals(fixture.workspaceB, workspaceB.text("workspaceId"))
        assertEquals(true, workspaceB["canCreateTopLevel"]!!.jsonPrimitive.boolean, "the workspace grant in the owner's personal workspace")
        assertEquals("edit", workspaceB["roots"]!!.jsonArray.single().jsonObject.text("level"), "the workspace grant raises its page to Edit")
        // Where it has access, for its owner: B only.
        assertEquals(HttpStatusCode.OK, felix.get("/api/v1/account/agents/${claude.agentId}/access").status)
        assertEquals(listOf(fixture.workspaceB), body(felix)["workspaces"]!!.jsonArray.map { it.jsonObject.text("workspaceId") })
        // Maria can't give her own agent a workspace grant in a workspace she isn't in (404), nor in A without a flag.
        val helper = fixture.maria.createAgent("Helper")
        assertEquals(HttpStatusCode.NotFound, fixture.maria.json(HttpMethod.Put, "${SyncApi.WORKSPACE_PREFIX}/${fixture.workspaceB}/agents/${helper.agentId}/workspace-grant", """{"level":"view"}""").status)
        refused(fixture.maria, fixture.maria.json(HttpMethod.Put, "${SyncApi.WORKSPACE_PREFIX}/${fixture.workspaceA}/agents/${helper.agentId}/workspace-grant", """{"level":"view"}""").status, HttpStatusCode.Forbidden, "mayNotAddAgents")
        // Deleting the agent: its keys stop and its grants leave A and B.
        assertEquals(HttpStatusCode.NoContent, felix.request(HttpMethod.Delete, "/api/v1/account/agents/${claude.agentId}").status, felix.lastBody)
        assertEquals(HttpStatusCode.Unauthorized, whoami(claude.secret).first)
        for (workspaceId in listOf(fixture.workspaceA, fixture.workspaceB)) {
            val state = fixture.open(workspaceId).service.accessSnapshot.tree.access
            assertTrue(state.entries.values.none { Subject.Agent(agentId) in it } && agentId !in state.agentGrants, "$workspaceId: grants removed")
        }
        val listed = fixture.accounts.database.transaction { query("SELECT workspace_id FROM agent_workspaces WHERE agent_id = ?", claude.agentId) { it.text(0) } }
        assertTrue(listed.isEmpty(), "$listed")
        fixture.server.clock.advance(2.minutes)
    }
}
