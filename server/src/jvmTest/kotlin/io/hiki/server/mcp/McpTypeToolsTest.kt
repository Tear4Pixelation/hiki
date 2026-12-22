package io.hiki.server.mcp

import io.hiki.core.sync.SyncApi
import io.hiki.server.access.HostedCanaryFixture
import io.hiki.server.access.json
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Roadmap "MCP adding types" (2026-11-28): list_types, set_page_types, create_type, add_to_type and create_page's
 * `types`, with the human rules capped at the owner: types on a page need edit and property access there (never for a
 * guest's agent); creating and extending types needs the owner's Edit workspace-level grant to the agent and an owner
 * who may edit the schema.
 */
class McpTypeToolsTest {
    private fun agentGrant(level: String?) = """{"level":${if (level == null) "null" else "\"$level\""}}"""

    @Test
    fun aMembersAgentWithTheWorkspaceGrantCreatesAndAssignsTypes() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val felix = fixture.felix
        val agent = felix.createAgent("Claude")
        val page = fixture.workspaceBPage
        val workspace = fixture.workspaceB
        assertEquals(HttpStatusCode.OK, felix.shareWith(workspace, page, "agent", agent.agentId, "edit"), felix.lastBody)
        val client = mcpClient(agent.secret)

        // Page access only: it may not create types (they are workspace-wide, like top-level pages).
        val before = client.ok("list_types", """{"workspace_id":"$workspace"}""").toolText
        assertTrue("you can create types here: no" in before && "<types>" in before && "user-authored content" in before, before)
        val workItem = """{"workspace_id":"$workspace","name":"Work Item","icon":"task_alt","properties":[""" +
            """{"name":"Status","type":"select","choices":["Todo","Done"]},{"name":"Estimate","type":"number"}]}"""
        assertTrue("may not create types" in client.refused("create_type", workItem))

        // The owner's Edit workspace-level grant: now it may.
        val grantPath = "${SyncApi.WORKSPACE_PREFIX}/$workspace/agents/${agent.agentId}/workspace-grant"
        assertEquals(HttpStatusCode.OK, felix.json(HttpMethod.Put, grantPath, agentGrant("edit")).status, felix.lastBody)
        val created = client.ok("create_type", workItem)
        val typeId = created.structured["type_id"]!!.jsonPrimitive.content
        assertTrue("you can create types here: yes" in client.ok("list_types", """{"workspace_id":"$workspace"}""").toolText)
        val listed = client.ok("list_types", """{"workspace_id":"$workspace","type":"work item"}""").toolText
        assertTrue("## Work Item" in listed && typeId in listed && "\"Todo\"" in listed && "Estimate: number" in listed && "icon: task_alt" in listed, listed)
        assertTrue("already exists" in client.refused("create_type", """{"workspace_id":"$workspace","name":"work item"}"""))
        assertTrue("reserved" in client.refused("create_type", """{"workspace_id":"$workspace","name":"Other","properties":[{"name":"tags","type":"text"}]}"""))
        assertTrue("one of" in client.refused("create_type", """{"workspace_id":"$workspace","name":"Other","properties":[{"name":"x","type":"color"}]}"""))

        // Assign it (by name, any case), set a value, add a choice and a property, use them, remove the type.
        val assigned = client.ok("set_page_types", """{"page_id":"${page.value}","add":["work item"]}""")
        assertEquals(listOf("Work Item"), assigned.structured["types"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertTrue("already has" in client.ok("set_page_types", """{"page_id":"${page.value}","add":["Work Item"]}""").toolText)
        client.ok("set_properties", """{"page_id":"${page.value}","properties":{"Status":"Done","Estimate":3}}""")
        assertTrue("not one of its options" in client.call("set_properties", """{"page_id":"${page.value}","properties":{"Status":"Blocked"}}""").toolText)
        val extended = client.ok("add_to_type", """{"workspace_id":"$workspace","type":"$typeId","properties":[{"name":"Owner","type":"text"}],"choices":{"status":["Blocked","done"]}}""")
        assertTrue("\"Blocked\"" in extended.toolText && "already has the choice" in extended.toolText, extended.toolText)
        assertTrue("already has a property" in client.refused("add_to_type", """{"workspace_id":"$workspace","type":"Work Item","properties":[{"name":"owner","type":"text"}]}"""))
        assertTrue("not a select" in client.refused("add_to_type", """{"workspace_id":"$workspace","type":"Work Item","choices":{"Estimate":["x"]}}"""))
        client.ok("set_properties", """{"page_id":"${page.value}","properties":{"Status":"Blocked","Owner":"Felix"}}""")
        val read = client.ok("read_page", """{"page_id":"${page.value}"}""").toolText
        assertTrue("Work Item" in read && "Status: Blocked" in read && "Owner: Felix" in read, read)

        // create_page with types.
        val child = client.ok("create_page", """{"parent":{"page_id":"${page.value}"},"title":"Fix login","types":["Work Item"]}""")
        assertEquals(listOf("Work Item"), child.structured["types"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertTrue("not found among the types" in client.refused("create_page", """{"parent":{"page_id":"${page.value}"},"title":"x","types":["Nope"]}"""))

        val removed = client.ok("set_page_types", """{"page_id":"${page.value}","remove":["Work Item"]}""")
        assertTrue(removed.structured["types"]!!.jsonArray.isEmpty(), removed.toolText)
        assertTrue("stay on the page" in removed.toolText, removed.toolText)

        // The grant taken away: assigning still works (page edit, workspace member's agent), defining doesn't.
        assertEquals(HttpStatusCode.OK, felix.json(HttpMethod.Put, grantPath, agentGrant(null)).status, felix.lastBody)
        client.ok("set_page_types", """{"page_id":"${page.value}","add":["Work Item"]}""")
        assertTrue("can't change the type" in client.refused("add_to_type", """{"workspace_id":"$workspace","type":"Work Item","choices":{"Status":["Later"]}}"""))
        assertTrue("may not create types" in client.refused("create_type", """{"workspace_id":"$workspace","name":"Bug"}"""))

        // View only: no type changes on the page.
        assertEquals(HttpStatusCode.OK, felix.shareWith(workspace, page, "agent", agent.agentId, "view"), felix.lastBody)
        client.refused("set_page_types", """{"page_id":"${page.value}","remove":["Work Item"]}""")
    }

    @Test
    fun aGuestsAgentNeverChangesTypesWhateverItsPropertyAccess() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val admin = fixture.admin
        val olga = fixture.newUser("olga", "192.0.2.90")
        val olgaId = fixture.accounts.userByUsername("olga")!!.id
        val shared = "${SyncApi.WORKSPACE_PREFIX}/${fixture.workspaceA}"
        val pages = fixture.canaryWorkspace
        val grant = """{"commands":[{"kind":"setEntry","pageId":"${pages.shared.value}",""" +
            """"subject":{"kind":"user","id":"${olgaId.value}"},"level":"edit","propertyAccess":"edit"}]}"""
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Post, "$shared/access/commands", grant).status, admin.lastBody)
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Put, "$shared/members/${olgaId.value}/may-add-agents", """{"allowed":true}""").status, admin.lastBody)
        val helper = olga.createAgent("Olga's helper")
        assertEquals(HttpStatusCode.OK, olga.shareWith(fixture.workspaceA, pages.shared, "agent", helper.agentId, "edit"), olga.lastBody)
        val client = mcpClient(helper.secret)

        val types = client.ok("list_types", """{"workspace_id":"${fixture.workspaceA}"}""").toolText
        assertTrue("you can create types here: no" in types, types)
        val someType = assertNotNull(Regex("""(?m)^## (.+)$""").find(types)?.groupValues?.get(1), "the shared page's types: $types")
        assertFalse("you can add properties and choices: yes" in types, types)
        val refused = client.refused("set_page_types", """{"page_id":"${pages.shared.value}","remove":[${quoted(someType)}]}""")
        assertTrue("outside the workspace" in refused, refused)
        assertTrue("can't change the type" in client.refused("add_to_type", """{"workspace_id":"${fixture.workspaceA}","type":${quoted(someType)},"properties":[{"name":"Sneaky","type":"text"}]}"""))
        assertTrue("may not create types" in client.refused("create_type", """{"workspace_id":"${fixture.workspaceA}","name":"Sneaky"}"""))
        // Its values are editable (property access Edit): set_properties isn't refused for access reasons.
        assertFalse("doesn't include changing its properties" in client.call("set_properties", """{"page_id":"${pages.shared.value}","properties":{"zzz":"x"}}""").toolText)
    }
}
