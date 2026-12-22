package io.hiki.server.mcp

import io.hiki.core.embeds.BlockRange
import io.hiki.core.embeds.EmbedConfig
import io.hiki.core.embeds.EmbedConfigCodec
import io.hiki.core.embeds.EmbedSource
import io.hiki.core.embeds.RangeBound
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.sync.SyncApi
import io.hiki.server.TestDevice
import io.hiki.server.access.HostedCanaryFixture
import io.hiki.server.access.json
import io.hiki.server.access.push
import io.hiki.server.accounts.Browser
import io.hiki.server.createBlock
import io.hiki.server.createPage
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Embed blocks in MCP (docs/embeds.md §6.5): `read_page` writes each as a marked region with the source's blocks (their
 * source ids with include_block_ids), resolved with the agent's own access; a source it can't read is one neutral line
 * (no title, no id, no content); a write containing a region is refused.
 */
class McpEmbedTest {
    private val device = TestDevice()

    private suspend fun Browser.pushOk(workspace: String, vararg changes: Change) {
        val response = push(workspace, device, *changes)
        assertEquals(HttpStatusCode.OK, response.status, lastBody)
        assertFalse("rejected" in lastBody.lowercase(), lastBody)
    }

    @Test
    fun readPageShowsEmbedsAsRegionsWithTheAgentsAccess() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val admin = fixture.admin
        val workspace = fixture.workspaceA
        val pages = fixture.canaryWorkspace
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Put, "${SyncApi.WORKSPACE_PREFIX}/$workspace/members/${fixture.mariaId.value}/may-add-agents", """{"allowed":true}""").status, admin.lastBody)
        val helper = fixture.maria.createAgent("Helper")
        assertEquals(HttpStatusCode.OK, fixture.maria.shareWith(workspace, pages.open, "agent", helper.agentId, "edit"), fixture.maria.lastBody)
        val client = mcpClient(helper.secret)

        // The source under the agent's page: three blocks, the embed shows the middle stretch (the first two).
        val source = PageId.generate()
        val sourceBlocks = listOf("Faster sync", "Offline search", "Thanks").mapIndexed { i, text -> Block(BlockId.generate(), source, FractionalIndex("a$i"), text) }
        admin.pushOk(workspace, createPage(source, "Release notes", parentId = pages.open, key = "a7"), *sourceBlocks.map { createBlock(it.id, source, it.text, "a${sourceBlocks.indexOf(it)}") }.toTypedArray())
        val range = BlockRange(RangeBound.of(sourceBlocks[0]), RangeBound.of(sourceBlocks[2]))
        val visibleEmbed = BlockId.generate()
        val hiddenEmbed = BlockId.generate()
        val host = PageId.generate()
        admin.pushOk(
            workspace,
            createPage(host, "Weekly sync", parentId = pages.open, key = "a8"),
            createBlock(BlockId.generate(), host, "Agenda", "a0"),
            createBlock(visibleEmbed, host, EmbedConfigCodec.render(EmbedConfig(EmbedSource.of(source, range))), "a1"),
            createBlock(hiddenEmbed, host, EmbedConfigCodec.render(EmbedConfig(EmbedSource.WholePage(pages.hidden))), "a2"),
        )

        val read = client.ok("read_page", """{"page_id":"${host.value}","include_block_ids":true}""").toolText
        assertTrue("<!-- embed block:${visibleEmbed.value} from page \"Release notes\" (${source.value}) -->" in read, read)
        assertTrue("<!-- block:${sourceBlocks[0].id.value} -->\nFaster sync" in read, "inner blocks carry their source ids: $read")
        assertTrue("Offline search" in read && "<!-- /embed -->" in read, read)
        assertFalse("Thanks" in read, "outside the range")
        assertTrue(McpEmbeds.NOT_VISIBLE in read, read)
        assertFalse(pages.hidden.value in read, "the hidden source's id isn't echoed")
        assertTrue(fixture.leaks(read, pages.oracleForFacts(
            fixture.open(workspace).principals.factsOf("a:${helper.agentId}", fixture.open(workspace).service.accessSnapshot.tree.access, fixture.open(workspace).service.accessSnapshot.tree.settings),
            fixture.open(workspace).service,
            ownerKey = "u:${fixture.adminId.value}",
        )).isEmpty())

        // The region can't be written back through the embedding page.
        val refused = client.refused("append_to_page", """{"page_id":"${host.value}","markdown":"<!-- embed block:x from page \"R\" (y) -->\nFaster sync\n<!-- /embed -->"}""")
        assertTrue("source page" in refused, refused)
    }
}
