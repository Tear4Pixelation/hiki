package io.hiki.server.mcp

import io.hiki.core.sync.FeedScope
import io.hiki.core.sync.SyncApi
import io.hiki.server.access.HostedCanaryFixture
import io.hiki.server.access.json
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Property access per share (docs/accounts.md A16, 2026-11-21) through MCP: an agent of an organization member outside
 * the workspace is capped at its owner's property access. With Hidden, read_page shows the types and tags but no value; with Read it shows them, and
 * set_properties is refused until Edit.
 */
class McpPropertyAccessTest {
    @Test
    fun anAgentReadsValuesOnlyAsItsNonMemberOwnerMay() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val admin = fixture.admin
        // An organization member outside the workspace (every new account joins the organization, not workspace A).
        val olga = fixture.newUser("olga", "192.0.2.90")
        val olgaId = fixture.accounts.userByUsername("olga")!!.id
        val shared = "${SyncApi.WORKSPACE_PREFIX}/${fixture.workspaceA}"
        val pages = fixture.canaryWorkspace
        fun setOlga(level: String, propertyAccess: String) = """{"commands":[{"kind":"setEntry","pageId":"${pages.shared.value}",""" +
            """"subject":{"kind":"user","id":"${olgaId.value}"},"level":"$level","propertyAccess":"$propertyAccess"}]}"""
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Post, "$shared/access/commands", setOlga("edit", "hidden")).status, admin.lastBody)
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Put, "$shared/members/${olgaId.value}/may-add-agents", """{"allowed":true}""").status, admin.lastBody)
        val helper = olga.createAgent("Olga's helper")
        assertEquals(HttpStatusCode.OK, olga.shareWith(fixture.workspaceA, pages.shared, "agent", helper.agentId, "edit"), olga.lastBody)
        val client = mcpClient(helper.secret)

        val valueCanaries = pages.canaries.filter { (text, scope) ->
            scope == FeedScope.page(pages.shared) && ("xownValueZ" in text || "xtypedValueZ" in text || "xownNameZ" in text)
        }.keys
        assertTrue(valueCanaries.size >= 3, "the fixture has values on shared: $valueCanaries")

        val hidden = client.ok("read_page", """{"page_id":"${pages.shared.value}"}""").toolText
        assertTrue("- types: " in hidden, hidden)
        assertTrue("- properties: hidden" in hidden, hidden)
        for (canary in valueCanaries) assertFalse(canary in hidden, "$canary leaked: $hidden")
        assertTrue(client.refused("set_properties", """{"page_id":"${pages.shared.value}","properties":{"topic":"x"}}""").contains("properties"))

        // Read: the values are there; writing them is still refused.
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Post, "$shared/access/commands", setOlga("edit", "read")).status, admin.lastBody)
        val read = client.ok("read_page", """{"page_id":"${pages.shared.value}"}""").toolText
        assertTrue(valueCanaries.any { it in read }, read)
        assertFalse("- properties: hidden" in read)
        client.refused("set_properties", """{"page_id":"${pages.shared.value}","properties":{"topic":"x"}}""")

        // The share dialog row says how it is set (the UI's property panel).
        val dialog = admin.request(HttpMethod.Get, "$shared/pages/${pages.shared.value}/share").bodyAsText()
        assertTrue("\"propertyAccess\":\"read\"" in dialog && "\"outsideWorkspace\":true" in dialog && "\"fromOrganization\":true" in dialog, dialog)
    }
}
