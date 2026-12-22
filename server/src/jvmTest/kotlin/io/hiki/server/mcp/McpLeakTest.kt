package io.hiki.server.mcp

import io.hiki.core.model.PageId
import io.hiki.core.model.isValidUuid
import io.hiki.core.sync.SyncApi
import io.hiki.server.access.HostedCanaryFixture
import io.hiki.server.access.json
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * What an agent reads and writes through MCP is exactly what its access allows (docs/accounts.md 17, M9.5): checked
 * against the canary workspace and the M8.1 oracle for the agent's own facts (its grants and the Agents rows, capped at
 * its owner's access and at Edit). A page it can't see answers exactly like a page that doesn't exist; the owner cap,
 * the Agents row and the owner leaving take effect on the next call.
 *
 * Workspace A of the fixture (shared): Maria, an Editor given "may add agents", adds her agent "Helper" at Edit on
 * `open`. Workspace B (Felix's) holds canaries no one else may get.
 */
class McpLeakTest {
    private fun normalized(text: String, vararg ids: String): String = ids.fold(text) { result, id -> result.replace(id, "<id>") }

    @Test
    fun anAgentReadsWritesAndSearchesOnlyWhatItsAccessAllows() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val admin = fixture.admin
        val maria = fixture.maria
        val shared = "${SyncApi.WORKSPACE_PREFIX}/${fixture.workspaceA}"
        val pages = fixture.canaryWorkspace
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Put, "$shared/members/${fixture.mariaId.value}/may-add-agents", """{"allowed":true}""").status, admin.lastBody)
        val helper = maria.createAgent("Helper")
        assertEquals(HttpStatusCode.OK, maria.shareWith(fixture.workspaceA, pages.open, "agent", helper.agentId, "edit"), maria.lastBody)
        val client = mcpClient(helper.secret)

        // The oracle: core's resolution for the agent's facts over A's whole state (independent of the MCP code).
        val workspaceA = fixture.open(fixture.workspaceA)
        val snapshot = workspaceA.service.accessSnapshot.tree
        val facts = workspaceA.principals.factsOf("a:${helper.agentId}", snapshot.access, snapshot.settings)
        val oracle = pages.oracleForFacts(facts, workspaceA.service, ownerKey = "u:${fixture.adminId.value}")

        val outputs = ArrayList<String>()
        outputs += client.ok("get_access").toolText
        val opened = client.ok("read_page", """{"page_id":"${pages.open.value}","include_block_ids":true}""").toolText
        outputs += opened
        for (query in listOf("CANARY", "canary", "x", "Z", "a")) outputs += client.call("search", """{"query":"$query","limit":25}""").toolText
        val probe = PageId.generate().value
        val notFound = normalized(client.refused("read_page", """{"page_id":"$probe"}"""), probe)
        for (pageId in pages.canaries.keys.filter { isValidUuid(it) }) {
            val answer = client.call("read_page", """{"page_id":"$pageId"}""")
            // A refusal only echoes the id it was asked about, in the one not-found sentence.
            if (answer.isError) assertEquals(notFound, normalized(answer.toolText, pageId)) else outputs += answer.toolText
        }
        val leaks = outputs.flatMap { fixture.leaks(it, oracle) }
        assertEquals(emptyList(), leaks)

        // A hidden page and a page that doesn't exist read the same, for reads and writes alike.
        val nowhere = PageId.generate().value
        for ((tool, arguments) in listOf(
            "read_page" to """{"page_id":"%s"}""",
            "append_to_page" to """{"page_id":"%s","markdown":"x"}""",
            "update_page" to """{"page_id":"%s","expected_version":"v1","operation":"replace_all","markdown":"x"}""",
            "set_properties" to """{"page_id":"%s","properties":{"a":"b"}}""",
            "create_page" to """{"parent":{"page_id":"%s"},"title":"x"}""",
        )) {
            val hidden = client.refused(tool, arguments.format(pages.hidden.value))
            val missing = client.refused(tool, arguments.format(nowhere))
            assertEquals(normalized(missing, nowhere), normalized(hidden, pages.hidden.value), tool)
        }
        // Felix's workspace: not one of the agent's, and none of its canaries anywhere.
        assertTrue(client.refused("read_page", """{"page_id":"${fixture.workspaceBPage.value}"}""").startsWith("Page"))
        assertTrue(client.refused("search", """{"query":"CANARY","workspace_id":"${fixture.workspaceB}"}""").contains("not found"))

        // It can write where it may: the writer authorizes the agent's operation.
        val written = client.ok("append_to_page", """{"page_id":"${pages.open.value}","markdown":"From the helper"}""")
        assertTrue(written.structured.text("version").startsWith("v"))

        // The Agents row at View: reads go on, writes are refused as read-only.
        assertEquals(HttpStatusCode.OK, admin.shareWith(fixture.workspaceA, pages.open, "agents", null, "view"), admin.lastBody)
        assertTrue("view only" in client.refused("append_to_page", """{"page_id":"${pages.open.value}","markdown":"refused"}"""))
        client.ok("read_page", """{"page_id":"${pages.open.value}"}""")
        // The Agents row at No access: the page is gone for the agent (not found, like any hidden page).
        assertEquals(HttpStatusCode.OK, admin.shareWith(fixture.workspaceA, pages.open, "agents", null, "none"), admin.lastBody)
        assertTrue(client.refused("read_page", """{"page_id":"${pages.open.value}"}""").startsWith("Page"))
        assertFalse(fixture.workspaceA in client.ok("get_access").toolText)
        assertEquals(HttpStatusCode.OK, admin.shareWith(fixture.workspaceA, pages.open, "agents", null, null), admin.lastBody)
        client.ok("append_to_page", """{"page_id":"${pages.open.value}","markdown":"Back again"}""")

        // The owner cap: Maria becomes a Viewer, so her agent can only read, whatever its own entry says.
        assertEquals(
            HttpStatusCode.OK,
            admin.json(HttpMethod.Post, "$shared/members/set", """{"changes":[{"kind":"user","id":"${fixture.mariaId.value}","role":"viewer","mayAddAgents":true}]}""").status,
            admin.lastBody,
        )
        assertTrue("view only" in client.refused("append_to_page", """{"page_id":"${pages.open.value}","markdown":"capped"}"""))
        assertTrue("- your access: view" in client.ok("read_page", """{"page_id":"${pages.open.value}"}""").toolText)
        // Adding needs only "may add agents" and access to the page (accounts.md 17, 2026-11-19): a Viewer adds her
        // other agent at Can view, never above her own level.
        val second = maria.createAgent("Second")
        assertEquals(HttpStatusCode.OK, maria.shareWith(fixture.workspaceA, pages.open, "agent", second.agentId, "view"), maria.lastBody)
        assertNotEquals(HttpStatusCode.OK, maria.shareWith(fixture.workspaceA, pages.open, "agent", second.agentId, "edit"))
        assertTrue("agentAboveOwner" in maria.lastBody, maria.lastBody)

        // The owner leaves A: the agent sees nothing there at once.
        assertEquals(
            HttpStatusCode.OK,
            admin.json(HttpMethod.Post, "$shared/members/set", """{"changes":[{"kind":"user","id":"${fixture.mariaId.value}","role":null,"mayAddAgents":false}]}""").status,
            admin.lastBody,
        )
        assertTrue(client.refused("read_page", """{"page_id":"${pages.open.value}"}""").startsWith("Page"))
        val search = client.call("search", """{"query":"CANARY"}""").toolText
        assertTrue("No page" in search || "not found" in search, search)
        assertFalse(fixture.workspaceA in client.ok("get_access").toolText)
    }
}
