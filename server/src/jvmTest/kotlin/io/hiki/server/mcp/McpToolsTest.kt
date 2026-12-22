package io.hiki.server.mcp

import io.hiki.core.model.PageId
import io.hiki.core.model.ValueType
import io.hiki.core.properties.planAddOwnProperty
import io.hiki.core.sql.SqlValue
import io.hiki.server.TestDevice
import io.hiki.server.access.HostedCanaryFixture
import io.hiki.server.access.json
import io.hiki.server.access.push
import io.hiki.server.access.workspaceFeed
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * M9.5's tools on a real hosted server (docs/accounts.md "MCP"): reads as Markdown with untrusted-content framing and
 * signed cursors, writes as ordinary operations through the writer as the agent (attributed to it, converging to the
 * owner's devices through the feed), versions and conflicts, dry runs, request ids, properties, rate limits, audit.
 *
 * Felix's personal workspace B (the fixture's) and his agent, given Edit on B's page.
 */
class McpToolsTest {
    private class Setup(val fixture: HostedCanaryFixture, val agent: CreatedAgent, val client: McpClient) {
        val page: PageId get() = fixture.workspaceBPage
    }

    private suspend fun io.ktor.server.testing.ApplicationTestBuilder.setup(level: String = "edit"): Setup {
        val fixture = HostedCanaryFixture.build(this)
        val agent = fixture.felix.createAgent("Claude")
        assertEquals(HttpStatusCode.OK, fixture.felix.shareWith(fixture.workspaceB, fixture.workspaceBPage, "agent", agent.agentId, level), fixture.felix.lastBody)
        return Setup(fixture, agent, mcpClient(agent.secret))
    }

    @Test
    fun readPageIsFramedMarkdownWithVersionAndAContinuationCursor() = testApplication {
        val setup = setup()
        val client = setup.client
        val access = client.ok("get_access").toolText
        assertTrue(setup.page.value in access && setup.fixture.workspaceB in access, access)
        assertTrue("edit, create subpages" in access, access)

        val read = client.ok("read_page", """{"page_id":"hiki:page/${setup.page.value}"}""").toolText
        assertTrue(setup.fixture.workspaceBCanaries.all { it in read }, "title and text: $read")
        assertTrue("user-authored content" in read && "<page_content>" in read, read)
        assertTrue("- your access: edit" in read, read)
        val version = versionIn(read)

        // A long page: cut at max_chars with a cursor bound to this agent; the rest follows.
        val long = (1..60).joinToString("\n\n") { "Paragraph $it " + "lorem ipsum ".repeat(20) }
        client.ok("append_to_page", """{"page_id":"${setup.page.value}","markdown":${quoted(long)},"expected_version":"$version"}""")
        val first = client.ok("read_page", """{"page_id":"${setup.page.value}","max_chars":1000}""").toolText
        val cursor = Regex("""cursor: (\S+)""").find(first)!!.groupValues[1]
        assertFalse("Paragraph 60" in first)
        var text = first
        var next: String? = cursor
        var reads = 0
        while (next != null && reads++ < 100) {
            text = client.ok("read_page", """{"page_id":"${setup.page.value}","max_chars":5000,"cursor":"$next"}""").toolText
            next = Regex("""cursor: (\S+)""").find(text)?.groupValues?.get(1)
        }
        assertTrue("Paragraph 60" in text, text.takeLast(300))
        // Another agent can't use the cursor; a tampered one is refused.
        val other = setup.fixture.felix.createAgent("Other")
        setup.fixture.felix.shareWith(setup.fixture.workspaceB, setup.page, "agent", other.agentId, "view")
        val otherClient = mcpClient(other.secret, address = "198.51.100.61")
        assertTrue("invalid or expired" in otherClient.refused("read_page", """{"page_id":"${setup.page.value}","cursor":"$cursor"}"""))
        assertTrue("invalid or expired" in client.refused("read_page", """{"page_id":"${setup.page.value}","cursor":"${cursor.dropLast(2)}xx"}"""))
    }

    @Test
    fun readPageShowsCurrentTitlesForDefaultLinksAndKeepsCustomText() = testApplication {
        val setup = setup()
        val client = setup.client
        val page = setup.page.value
        val unknown = "0190a1b2-c3d4-7e5f-8a9b-0c1d2e3f4a5b"
        val version = versionIn(client.ok("read_page", """{"page_id":"$page"}""").toolText)
        val links = "Self [Stale title](hiki:page/$page), mine [My words](hiki:page/$page \"custom\"), gone [Old](hiki:page/$unknown)."
        client.ok("append_to_page", """{"page_id":"$page","markdown":${quoted(links)},"expected_version":"$version"}""")
        val read = client.ok("read_page", """{"page_id":"$page"}""").toolText
        val title = setup.fixture.workspaceBCanaries.first()
        assertTrue("Self [$title](hiki:page/$page)," in read, read)
        assertTrue("mine [My words](hiki:page/$page \"custom\")," in read, read)
        assertTrue("gone [Old](hiki:page/$unknown)." in read, read)
        assertFalse("Stale title" in read, read)
    }

    @Test
    fun writesAreTheAgentsOperationsAndReachTheOwnersDevices() = testApplication {
        val setup = setup()
        val client = setup.client
        val fixture = setup.fixture
        val workspace = fixture.open(fixture.workspaceB).service
        val before = workspace.latestSequence()
        val markdown = "# Plan\n\nIntro with **bold**.\n- one\n- two\n  - nested\n- [ ] a to-do\n\n```kotlin\nval answer = 42\n\nprintln(answer)\n```\n\n---\n\n> a quote"
        val created = client.ok("create_page", """{"parent":{"page_id":"${setup.page.value}"},"title":"Agent notes","markdown":${quoted(markdown)},"request_id":"r-1"}""")
        val pageId = created.structured.text("page_id")
        assertEquals(9, created.structured["block_ids"]!!.jsonArray.size, created.toolText)
        assertEquals(false, created.structured["already_existed"]!!.jsonPrimitive.boolean)

        // In the log: the agent is the author, from its own device; the owner's feed brings the page (convergence).
        val log = workspace.operationLog(before, 100)
        assertTrue(log.isNotEmpty())
        val authors = fixture.open(fixture.workspaceB).service.readState { _, executor ->
            executor.queryBlocking("SELECT DISTINCT author_id FROM operations WHERE server_sequence > ?", listOf(SqlValue.Integer(before))) { it.text(0) }
        }
        assertEquals(listOf("a:${setup.agent.agentId}"), authors)
        assertTrue(log.all { it.operation.deviceId == McpTools.deviceOf(io.hiki.core.access.AgentId(setup.agent.agentId)) })
        val feed = fixture.felix.workspaceFeed(fixture.workspaceB)
        assertEquals(HttpStatusCode.OK, feed.status)
        assertTrue("Agent notes" in fixture.felix.lastBody && "val answer = 42" in fixture.felix.lastBody, "Felix's devices get the agent's page")

        // Read back: the blocks round-trip.
        val read = client.ok("read_page", """{"page_id":"$pageId","include_block_ids":true}""").toolText
        assertTrue("# Plan" in read && "  - nested" in read && "- [ ] a to-do" in read && "println(answer)" in read && "> a quote" in read, read)
        val blockIds = Regex("""<!-- block:([0-9a-f-]{36}) -->""").findAll(read).map { it.groupValues[1] }.toList()
        assertEquals(9, blockIds.size)
        val version = versionIn(read)

        // A stale version is refused with the current one; nothing changes.
        val stale = client.refused("update_page", """{"page_id":"$pageId","expected_version":"vstale","operation":"delete_blocks","block_ids":["${blockIds[1]}"]}""")
        assertTrue(version in stale && "re-read" in stale.lowercase(), stale)

        // A dry run writes nothing.
        val sequence = workspace.latestSequence()
        val dry = client.ok("update_page", """{"page_id":"$pageId","expected_version":"$version","operation":"replace_blocks","block_ids":["${blockIds[1]}"],"markdown":"Intro, rewritten.","dry_run":true}""")
        assertTrue("Dry run" in dry.toolText && "Intro, rewritten." in dry.toolText, dry.toolText)
        assertEquals(true, dry.structured["dry_run"]!!.jsonPrimitive.boolean)
        assertEquals(sequence, workspace.latestSequence(), "a dry run writes nothing")
        assertEquals(version, versionIn(client.ok("read_page", """{"page_id":"$pageId"}""").toolText))

        // replace_blocks edits in place (the block keeps its id); the version moves on.
        val replaced = client.ok("update_page", """{"page_id":"$pageId","expected_version":"$version","operation":"replace_blocks","block_ids":["${blockIds[1]}"],"markdown":"Intro, rewritten.\n\nAnd a new paragraph."}""")
        assertEquals(1, replaced.structured["edited"]!!.jsonPrimitive.content.toInt())
        assertEquals(1, replaced.structured["added"]!!.jsonPrimitive.content.toInt())
        val afterReplace = replaced.structured.text("version")
        assertNotEquals(version, afterReplace)
        val reread = client.ok("read_page", """{"page_id":"$pageId","include_block_ids":true}""").toolText
        assertTrue("<!-- block:${blockIds[1]} -->\nIntro, rewritten." in reread, reread)
        assertTrue(reread.indexOf("Intro, rewritten.") < reread.indexOf("And a new paragraph.") && reread.indexOf("And a new paragraph.") < reread.indexOf("- one"), reread)
        // Non-consecutive blocks are refused for replace_blocks.
        val gap = client.refused("update_page", """{"page_id":"$pageId","expected_version":"$afterReplace","operation":"replace_blocks","block_ids":["${blockIds[0]}","${blockIds[3]}"],"markdown":"x"}""")
        assertTrue("consecutive" in gap, gap)

        // delete_blocks: soft deletes (restorable), never a purge.
        val deleted = client.ok("update_page", """{"page_id":"$pageId","expected_version":"$afterReplace","operation":"delete_blocks","block_ids":["${blockIds[8]}"]}""")
        assertEquals(1, deleted.structured["deleted"]!!.jsonPrimitive.content.toInt())
        val stored = workspace.readState { view, _ -> view.block(io.hiki.core.model.BlockId(blockIds[8])) }
        assertTrue(stored != null && stored.deleted, "the block is in the page's history, not gone")

        // replace_all keeps unchanged blocks and their ids.
        val current = deleted.structured.text("version")
        val all = client.ok("update_page", """{"page_id":"$pageId","expected_version":"$current","operation":"replace_all","markdown":"# Plan\n\nOnly this now."}""")
        assertEquals(1, all.structured["edited"]!!.jsonPrimitive.content.toInt(), all.toolText)
        assertEquals(7, all.structured["deleted"]!!.jsonPrimitive.content.toInt(), all.toolText)
        val final = client.ok("read_page", """{"page_id":"$pageId","include_block_ids":true}""").toolText
        assertTrue("<!-- block:${blockIds[0]} -->\n# Plan" in final && "Only this now." in final && "- one" !in final, final)

        // append_to_page after a block; database fences are refused.
        val appended = client.ok("append_to_page", """{"page_id":"$pageId","markdown":"Between.","after_block_id":"${blockIds[0]}"}""")
        assertEquals(1, appended.structured["block_ids"]!!.jsonArray.size)
        val withBetween = client.ok("read_page", """{"page_id":"$pageId"}""").toolText
        assertTrue(withBetween.indexOf("# Plan") < withBetween.indexOf("Between.") && withBetween.indexOf("Between.") < withBetween.indexOf("Only this now."), withBetween)
        assertTrue("Database blocks" in client.refused("append_to_page", """{"page_id":"$pageId","markdown":"```hiki-database\n{}\n```"}"""))

        // One audit event per call, the agent as the actor; never the key or content.
        val audit = fixture.accounts.database.transaction {
            query("SELECT actor_kind, actor_user_id, action, detail_json FROM audit_events WHERE action = 'mcp.toolCall'") { listOf(it.text(0), it.text(1), it.text(2), it.text(3)) }
        }
        assertTrue(audit.size >= 12, "${audit.size}")
        assertTrue(audit.all { it[0] == "agent" && it[1] == fixture.felixId.value }, "$audit")
        assertTrue(audit.none { row -> setup.agent.secret in row[3] || "Agent notes" in row[3] || "Intro" in row[3] }, "no key or content in the audit log")
        assertTrue(audit.any { "\"tool\":\"update_page\"" in it[3] && "\"outcome\":\"refused\"" in it[3] })
    }

    @Test
    fun aRequestIdCreatesOnePageAcrossRetries() = testApplication {
        val setup = setup()
        val arguments = """{"parent":{"page_id":"${setup.page.value}"},"title":"Once","markdown":"Body","request_id":"retry-me"}"""
        val first = setup.client.ok("create_page", arguments)
        val second = setup.client.ok("create_page", arguments)
        assertEquals(first.structured.text("page_id"), second.structured.text("page_id"))
        assertEquals(true, second.structured["already_existed"]!!.jsonPrimitive.boolean)
        val pages = setup.fixture.open(setup.fixture.workspaceB).service.readState { _, executor ->
            executor.queryBlocking("SELECT COUNT(*) FROM pages WHERE title = 'Once'") { it.long(0) }.single()
        }
        assertEquals(1, pages)
        // Another agent's identical request id is its own.
        val other = setup.fixture.felix.createAgent("Other")
        setup.fixture.felix.shareWith(setup.fixture.workspaceB, setup.page, "agent", other.agentId, "edit")
        val theirs = mcpClient(other.secret, address = "198.51.100.62").ok("create_page", arguments)
        assertNotEquals(first.structured.text("page_id"), theirs.structured.text("page_id"))
        // Top level needs the workspace-level grant.
        val topLevel = setup.client.refused("create_page", """{"parent":{"workspace_id":"${setup.fixture.workspaceB}"},"title":"Top"}""")
        assertTrue("top-level" in topLevel, topLevel)
        assertEquals(
            HttpStatusCode.OK,
            setup.fixture.felix.json(io.ktor.http.HttpMethod.Put, "/api/v1/w/${setup.fixture.workspaceB}/agents/${setup.agent.agentId}/workspace-grant", """{"level":"edit"}""").status,
        )
        setup.client.ok("create_page", """{"parent":{"workspace_id":"${setup.fixture.workspaceB}"},"title":"Top"}""")
    }

    @Test
    fun setPropertiesWritesTypedValuesAndWarnsAboutUnknownNames() = testApplication {
        val setup = setup()
        val page = setup.page
        val device = TestDevice()
        val status = planAddOwnProperty(page, "Status", ValueType.Text, emptyList())
        val pages = planAddOwnProperty(page, "Pages", ValueType.Number, emptyList())
        val done = planAddOwnProperty(page, "Done", ValueType.Checkbox, emptyList())
        assertEquals(HttpStatusCode.OK, setup.fixture.felix.push(setup.fixture.workspaceB, device, *(status + pages + done).toTypedArray()).status, setup.fixture.felix.lastBody)

        val answer = setup.client.ok("set_properties", """{"page_id":"${page.value}","properties":{"Status":"Reviewed","Pages":"42","done":true,"Satus":"x","Missing":1}}""")
        val values = answer.structured["properties"]!!.jsonObject
        assertEquals("Reviewed", values["Status"]!!.jsonPrimitive.content)
        assertEquals("42", values["Pages"]!!.jsonPrimitive.content)
        assertEquals("true", values["Done"]!!.jsonPrimitive.content)
        val warnings = answer.structured["warnings"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertTrue(warnings.any { "'Satus'" in it && "did you mean 'Status'" in it }, "$warnings")
        assertTrue(warnings.any { "'Missing'" in it }, "$warnings")
        val read = setup.client.ok("read_page", """{"page_id":"${page.value}"}""").toolText
        assertTrue("- Status: Reviewed" in read && "- Pages: 42" in read, read)
        // A wrong kind is a warning, not a write; clearing with null.
        val wrong = setup.client.refused("set_properties", """{"page_id":"${page.value}","properties":{"Pages":"many"}}""")
        assertTrue("number" in wrong, wrong)
        val cleared = setup.client.ok("set_properties", """{"page_id":"${page.value}","properties":{"Status":null}}""")
        assertTrue(cleared.structured["properties"]!!.jsonObject["Status"].toString() == "null", cleared.toolText)
    }

    /** User report 2026-11-28: an agent's value-only write must nudge the owner's open devices (live views follow). */
    @Test
    fun setPropertiesNudgesTheOwnersDevices() = testApplication {
        val setup = setup()
        val page = setup.page
        val status = planAddOwnProperty(page, "Status", ValueType.Text, emptyList())
        assertEquals(HttpStatusCode.OK, setup.fixture.felix.push(setup.fixture.workspaceB, TestDevice(), *status.toTypedArray()).status, setup.fixture.felix.lastBody)
        val nudges = setup.fixture.open(setup.fixture.workspaceB).service.subscribeNudges("u:${setup.fixture.felixId.value}")
        try {
            nudges.poll()
            setup.client.ok("set_properties", """{"page_id":"${page.value}","properties":{"Status":"Testing"}}""")
            assertTrue(nudges.poll(), "the owner is nudged after the agent's set_properties")
        } finally {
            nudges.close()
        }
    }

    @Test
    fun writesAreRateLimitedPerAgent() = testApplication {
        val setup = setup()
        repeat(30) { index -> setup.client.ok("append_to_page", """{"page_id":"${setup.page.value}","markdown":"Line $index"}""") }
        val limited = setup.client.refused("append_to_page", """{"page_id":"${setup.page.value}","markdown":"One too many"}""")
        assertTrue("retry_after" in limited, limited)
        // Reads have their own bucket.
        setup.client.ok("get_access")
        val audit = setup.fixture.accounts.database.transaction {
            query("SELECT detail_json FROM audit_events WHERE action = 'mcp.toolCall'") { it.text(0) }
        }
        assertTrue(audit.any { "\"outcome\":\"rateLimited\"" in it })
    }
}
