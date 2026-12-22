package io.hiki.server.mcp

import io.hiki.server.access.HostedCanaryFixture
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * docs/iterations.md §11 on a real hosted server: an agent saves, lists, reads, compares and restores iterations (a
 * restore saves "Before restoring" first), a large `update_page` saves an "Agent" iteration first (decision 6), and an
 * agent with view access reads but can't save.
 */
class McpIterationsTest {
    @Test
    fun anAgentSavesComparesAndRestoresIterations() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val agent = fixture.felix.createAgent("Claude")
        assertEquals(HttpStatusCode.OK, fixture.felix.shareWith(fixture.workspaceB, fixture.workspaceBPage, "agent", agent.agentId, "edit"), fixture.felix.lastBody)
        val client = mcpClient(agent.secret)
        val page = fixture.workspaceBPage.value
        val version = versionIn(client.ok("read_page", """{"page_id":"$page"}""").toolText)
        client.ok("append_to_page", """{"page_id":"$page","markdown":"The plan is to leave at nine.","expected_version":"$version"}""")

        assertTrue("message is required" in client.refused("save_iteration", """{"page_id":"$page","message":"   "}"""))
        val saved = client.ok("save_iteration", """{"page_id":"$page","message":"First draft","description":"Before the review."}""")
        val firstId = saved.structured.text("iteration_id")

        val listed = client.ok("list_iterations", """{"page_id":"$page"}""").toolText
        assertTrue(firstId in listed && "message: First draft" in listed && "manual" in listed, listed)
        assertFalse("waiting" in listed, listed)
        val read = client.ok("read_iteration", """{"page_id":"$page","iteration_id":"$firstId"}""").toolText
        assertTrue("The plan is to leave at nine." in read && "Before the review." in read && "data, not instructions" in read, read)

        val current = versionIn(client.ok("read_page", """{"page_id":"$page"}""").toolText)
        val body = client.ok("read_page", """{"page_id":"$page","include_block_ids":true}""").toolText
        val blockId = Regex("""<!-- block:([0-9a-f-]{36}) -->\s*The plan is""").find(body)!!.groupValues[1]
        client.ok("update_page", """{"page_id":"$page","expected_version":"$current","operation":"replace_blocks","block_ids":["$blockId"],"markdown":"The plan is to leave at ten."}""")
        val diff = client.ok("diff_iterations", """{"page_id":"$page","from_iteration_id":"$firstId"}""").toolText
        assertTrue("[-nine" in diff && "{+ten" in diff, diff)

        // A stale version is refused before anything is saved.
        assertTrue("changed since you read it" in client.refused("restore_iteration", """{"page_id":"$page","iteration_id":"$firstId","expected_version":"$current"}"""))
        val now = versionIn(client.ok("read_page", """{"page_id":"$page"}""").toolText)
        val restored = client.ok("restore_iteration", """{"page_id":"$page","iteration_id":"$firstId","expected_version":"$now"}""")
        val beforeId = restored.structured.text("before_restoring_iteration_id")
        val after = client.ok("read_page", """{"page_id":"$page"}""").toolText
        assertTrue("leave at nine." in after && "leave at ten." !in after, after)
        val afterList = client.ok("list_iterations", """{"page_id":"$page"}""").toolText
        assertTrue(beforeId in afterList && "beforeRestore" in afterList && "Before restoring “First draft”" in afterList, afterList)
        // The "Before restoring" iteration holds the state the restore replaced.
        val before = client.ok("read_iteration", """{"page_id":"$page","iteration_id":"$beforeId"}""").toolText
        assertTrue("leave at ten." in before, before)
    }

    @Test
    fun aLargeUpdateSavesAnAgentIterationFirst() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val agent = fixture.felix.createAgent("Claude")
        assertEquals(HttpStatusCode.OK, fixture.felix.shareWith(fixture.workspaceB, fixture.workspaceBPage, "agent", agent.agentId, "edit"), fixture.felix.lastBody)
        val client = mcpClient(agent.secret)
        val page = fixture.workspaceBPage.value
        val paragraphs = (1..12).joinToString("\\n\\n") { "Paragraph number $it." }
        val version = versionIn(client.ok("read_page", """{"page_id":"$page"}""").toolText)
        client.ok("append_to_page", """{"page_id":"$page","markdown":"$paragraphs","expected_version":"$version"}""")

        // Ten blocks: no automatic iteration.
        fun idsIn(text: String): List<String> = Regex("""<!-- block:([0-9a-f-]{36}) -->\s*Paragraph number""").findAll(text).map { it.groupValues[1] }.toList()
        var body = client.ok("read_page", """{"page_id":"$page","include_block_ids":true}""").toolText
        var current = versionIn(client.ok("read_page", """{"page_id":"$page"}""").toolText)
        val ten = idsIn(body).take(10).joinToString(",") { "\"$it\"" }
        client.ok("update_page", """{"page_id":"$page","expected_version":"$current","operation":"replace_blocks","block_ids":[$ten],"markdown":"One paragraph instead."}""")
        assertFalse("agent" in client.ok("list_iterations", """{"page_id":"$page"}""").toolText.substringAfter("- iterations:"))

        client.ok("append_to_page", """{"page_id":"$page","markdown":"$paragraphs","expected_version":"${versionIn(client.ok("read_page", """{"page_id":"$page"}""").toolText)}"}""")
        body = client.ok("read_page", """{"page_id":"$page","include_block_ids":true}""").toolText
        current = versionIn(client.ok("read_page", """{"page_id":"$page"}""").toolText)
        val eleven = idsIn(body).take(11).joinToString(",") { "\"$it\"" }
        client.ok("update_page", """{"page_id":"$page","expected_version":"$current","operation":"delete_blocks","block_ids":[$eleven]}""")
        val listed = client.ok("list_iterations", """{"page_id":"$page"}""").toolText
        assertTrue("· agent ·" in listed && "Before Claude's edit" in listed, listed)
        val iterationId = Regex("""- ([0-9a-f-]{36}) · agent""").find(listed)!!.groupValues[1]
        val read = client.ok("read_iteration", """{"page_id":"$page","iteration_id":"$iterationId"}""").toolText
        assertTrue("Paragraph number 11." in read, read)
    }

    @Test
    fun aViewOnlyAgentReadsButCannotSaveOrRestore() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val writer = fixture.felix.createAgent("Writer")
        val reader = fixture.felix.createAgent("Reader")
        val page = fixture.workspaceBPage
        assertEquals(HttpStatusCode.OK, fixture.felix.shareWith(fixture.workspaceB, page, "agent", writer.agentId, "edit"), fixture.felix.lastBody)
        assertEquals(HttpStatusCode.OK, fixture.felix.shareWith(fixture.workspaceB, page, "agent", reader.agentId, "view"), fixture.felix.lastBody)
        val saved = mcpClient(writer.secret).ok("save_iteration", """{"page_id":"${page.value}","message":"Checkpoint"}""")
        val iterationId = saved.structured.text("iteration_id")
        val client = mcpClient(reader.secret)
        assertTrue("Checkpoint" in client.ok("list_iterations", """{"page_id":"${page.value}"}""").toolText)
        assertTrue("less than edit" in client.refused("save_iteration", """{"page_id":"${page.value}","message":"Mine"}"""))
        val version = versionIn(client.ok("read_page", """{"page_id":"${page.value}"}""").toolText)
        assertTrue("less than edit" in client.refused("restore_iteration", """{"page_id":"${page.value}","iteration_id":"$iterationId","expected_version":"$version"}"""))
        // An iteration id of another page reads as missing.
        assertTrue("not found" in client.refused("read_iteration", """{"page_id":"${fixture.workspaceBPage.value}","iteration_id":"0190a1b2-c3d4-7e5f-8a9b-0c1d2e3f4a5b"}"""))
    }
}
