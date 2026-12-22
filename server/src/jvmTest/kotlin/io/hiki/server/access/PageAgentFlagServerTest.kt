package io.hiki.server.access

import io.hiki.core.access.AccessLevel
import io.hiki.core.access.Subject
import io.hiki.core.model.PageId
import io.hiki.core.sync.SyncApi
import io.hiki.server.AccessIndex
import io.hiki.server.AgentRoutes
import io.hiki.server.accounts.Browser
import io.hiki.server.accounts.browser
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Page-level "May add agents" on a hosted server (docs/accounts.md 17, decided 2026-11-30): Full holders set it on a
 * person's share (`setEntry`'s `mayAddAgents`); a guest with it adds their own agent on that page and below, capped at
 * their own level; level changes keep it; it is stored (workspace schema 24), audited, shown in the share dialog, and
 * never given to links. The fixture's A is a shared organization workspace: Maria an Editor, Gina a guest with View on
 * `shared` (and its subpage `sharedChild`).
 */
class PageAgentFlagServerTest {
    private fun body(browser: Browser): JsonObject = Json.parseToJsonElement(browser.lastBody).jsonObject

    private fun JsonObject.text(key: String): String? = this[key]?.jsonPrimitive?.content

    private suspend fun Browser.createAgent(name: String): Pair<String, String> {
        assertEquals(HttpStatusCode.Created, json(HttpMethod.Post, "/api/v1/account/agents", """{"name":"$name","keyName":"Laptop"}""").status, lastBody)
        val created = Json.parseToJsonElement(lastBody).jsonObject
        return created["agent"]!!.jsonObject.text("agentId")!! to created["secret"]!!.jsonPrimitive.content
    }

    private suspend fun Browser.command(workspace: String, pageId: PageId, kind: String, id: String?, level: String?, mayAddAgents: Boolean? = null): HttpStatusCode {
        val subject = if (id == null) """{"kind":"$kind"}""" else """{"kind":"$kind","id":"$id"}"""
        val levelJson = if (level == null) "null" else "\"$level\""
        val flag = if (mayAddAgents == null) "" else ""","mayAddAgents":$mayAddAgents"""
        return json(
            HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/$workspace/access/commands",
            """{"commands":[{"kind":"setEntry","pageId":"${pageId.value}","subject":$subject,"level":$levelJson$flag}]}""",
        ).status
    }

    private suspend fun ApplicationTestBuilder.whoami(secret: String): String {
        val agent = browser("198.51.100.41")
        assertEquals(HttpStatusCode.OK, agent.request(HttpMethod.Get, AgentRoutes.ACCESS_PATH) { header(HttpHeaders.Authorization, "Bearer $secret") }.status, agent.lastBody)
        return agent.lastBody
    }

    private fun refused(browser: Browser, status: HttpStatusCode, expected: HttpStatusCode, reason: String) {
        assertEquals(expected, status, browser.lastBody)
        assertTrue(reason in browser.lastBody, "$reason: ${browser.lastBody}")
    }

    @Test
    fun aGuestGivenTheFlagOnAShareAddsTheirAgentThereAndBelow() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val admin = fixture.admin
        val gina = fixture.gina
        val workspace = fixture.workspaceA
        val shared = fixture.canaryWorkspace.shared
        val child = fixture.canaryWorkspace.sharedChild
        val ginaId = fixture.ginaId.value
        val (agentId, secret) = gina.createAgent("Gina bot")

        // Without the flag: refused, and the dialog says so.
        refused(gina, gina.command(workspace, shared, "agent", agentId, "view"), HttpStatusCode.Forbidden, "mayNotAddAgents")
        assertEquals(HttpStatusCode.OK, gina.get("${SyncApi.WORKSPACE_PREFIX}/$workspace/pages/${shared.value}/share").status, gina.lastBody)
        assertEquals(false, body(gina)["mayAddAgents"]!!.jsonPrimitive.boolean)
        assertEquals(false, body(gina)["canSetAgentFlags"]!!.jsonPrimitive.boolean)

        // Only the share right sets it: Gina (View) can't give it to herself; never on a link or the members row.
        refused(gina, gina.command(workspace, shared, "user", ginaId, "view", mayAddAgents = true), HttpStatusCode.Forbidden, "needsFullAccess")
        refused(admin, admin.command(workspace, shared, "workspaceMembers", null, "view", mayAddAgents = true), HttpStatusCode.Conflict, "notAnAgentSubject")

        // An Admin turns it on for Gina's share; the level is unchanged.
        assertEquals(HttpStatusCode.OK, admin.command(workspace, shared, "user", ginaId, "view", mayAddAgents = true), admin.lastBody)
        assertEquals(HttpStatusCode.OK, admin.get("${SyncApi.WORKSPACE_PREFIX}/$workspace/pages/${shared.value}/share").status, admin.lastBody)
        val adminDialog = body(admin)
        assertEquals(true, adminDialog["canSetAgentFlags"]!!.jsonPrimitive.boolean)
        val ginaRow = adminDialog["people"]!!.jsonArray.map { it.jsonObject }.single { it["subject"]!!.jsonObject.text("id") == ginaId }
        assertEquals(true, ginaRow["mayAddAgents"]!!.jsonPrimitive.boolean)
        assertEquals(false, ginaRow["mayAddAgentsInWorkspace"]!!.jsonPrimitive.boolean)
        assertEquals("view", ginaRow.text("level"))

        // Gina now adds her agent on the page and its subpage, never above her own View.
        assertEquals(HttpStatusCode.OK, gina.get("${SyncApi.WORKSPACE_PREFIX}/$workspace/pages/${child.value}/share").status, gina.lastBody)
        assertEquals(true, body(gina)["mayAddAgents"]!!.jsonPrimitive.boolean, "inherited by the subpage")
        refused(gina, gina.command(workspace, shared, "agent", agentId, "edit"), HttpStatusCode.Conflict, "agentAboveOwner")
        assertEquals(HttpStatusCode.OK, gina.command(workspace, shared, "agent", agentId, "view"), gina.lastBody)
        assertTrue(shared.value in whoami(secret), "the agent reaches the page")
        // Not on a page she has no flagged share for (she can't see it: unknown).
        refused(gina, gina.command(workspace, fixture.canaryWorkspace.open, "agent", agentId, "view"), HttpStatusCode.NotFound, "notFound")

        // A level change without the field keeps it; the stored state survives a reload of the access tables.
        assertEquals(HttpStatusCode.OK, admin.command(workspace, shared, "user", ginaId, "comment"), admin.lastBody)
        val open = fixture.open(workspace)
        assertTrue(open.service.accessSnapshot.tree.access.mayAddAgentsOf(shared, Subject.User(fixture.ginaId)), "kept on a level change")
        val reloaded = open.service.runOnWriter { executor -> AccessIndex.loadAccessState(executor) }
        assertEquals(open.service.accessSnapshot.tree.access.pageAgentAdders, reloaded.pageAgentAdders)

        // Audited with ids only.
        val audit = fixture.accounts.database.transaction {
            query("SELECT target_id || ' ' || detail_json FROM audit_events WHERE action = 'page.agentsAllowedSet'") { it.text(0) }
        }
        assertEquals(1, audit.size, "$audit")
        assertTrue(shared.value in audit.single() && "user:$ginaId" in audit.single() && "true" in audit.single(), audit.single())

        // Taken back: new agents are refused again; the agent already there stays, capped at Gina's level as always.
        assertEquals(HttpStatusCode.OK, admin.command(workspace, shared, "user", ginaId, "comment", mayAddAgents = false), admin.lastBody)
        refused(gina, gina.command(workspace, child, "agent", agentId, "edit"), HttpStatusCode.Forbidden, "mayNotAddAgents")
        assertFalse(open.service.accessSnapshot.tree.access.mayAddAgentsOf(shared, Subject.User(fixture.ginaId)))
        // Removing her share removes it with the entry.
        assertEquals(HttpStatusCode.OK, admin.command(workspace, shared, "user", ginaId, "view", mayAddAgents = true), admin.lastBody)
        assertEquals(HttpStatusCode.OK, admin.command(workspace, shared, "user", ginaId, null), admin.lastBody)
        assertTrue(open.service.accessSnapshot.tree.access.pageAgentAdders.isEmpty())
        assertEquals(AccessLevel.None, open.service.accessSnapshot.tree.access.entriesOf(shared)[Subject.User(fixture.ginaId)] ?: AccessLevel.None)
    }
    /**
     * The older `PUT …/pages/{pageId}/access/{userId}` behaves like `setEntry` (the user, 2026-11-30): without
     * `mayAddAgents` it keeps what the person has on that page, own **or inherited**, so a new share on a subpage copies
     * an inherited flag and a level change keeps it; an explicit value still sets it.
     */
    @Test
    fun thePageAccessEndpointKeepsAnInheritedFlagLikeSetEntry() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val admin = fixture.admin
        val workspace = fixture.workspaceA
        val shared = fixture.canaryWorkspace.shared
        val child = fixture.canaryWorkspace.sharedChild
        val gina = Subject.User(fixture.ginaId)
        suspend fun put(pageId: PageId, body: String): HttpStatusCode =
            admin.json(HttpMethod.Put, "${SyncApi.WORKSPACE_PREFIX}/$workspace/pages/${pageId.value}/access/${fixture.ginaId.value}", body).status

        assertEquals(HttpStatusCode.OK, admin.command(workspace, shared, "user", fixture.ginaId.value, "view", mayAddAgents = true), admin.lastBody)
        val open = fixture.open(workspace)
        // A new own share on the subpage, without the field: the inherited flag is copied onto it.
        assertEquals(HttpStatusCode.OK, put(child, """{"level":"comment"}"""), admin.lastBody)
        assertEquals(AccessLevel.Comment, open.service.accessSnapshot.tree.access.entriesOf(child)[gina])
        assertTrue(open.service.accessSnapshot.tree.access.mayAddAgentsOf(child, gina), "inherited flag copied")
        // A level change on the parent without the field keeps its own flag.
        assertEquals(HttpStatusCode.OK, put(shared, """{"level":"comment"}"""), admin.lastBody)
        assertTrue(open.service.accessSnapshot.tree.access.mayAddAgentsOf(shared, gina), "own flag kept")
        // An explicit false turns it off on that page only.
        assertEquals(HttpStatusCode.OK, put(child, """{"level":"comment","mayAddAgents":false}"""), admin.lastBody)
        assertFalse(open.service.accessSnapshot.tree.access.mayAddAgentsOf(child, gina))
        assertTrue(open.service.accessSnapshot.tree.access.mayAddAgentsOf(shared, gina))
    }
}
