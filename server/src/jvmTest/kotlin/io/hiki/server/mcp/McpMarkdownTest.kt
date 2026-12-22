package io.hiki.server.mcp

import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.ordering.FractionalIndex
import kotlin.test.Test
import kotlin.test.assertEquals

/** Callouts and nested quotes through MCP reads and writes (docs/callouts.md §4). */
class McpMarkdownTest {
    private val pageId = PageId("0193a5c4-7e2b-7c3d-8e4f-123456789abc")

    private fun blocks(vararg texts: String): List<Block> {
        val positions = FractionalIndex.nBetween(null, null, texts.size)
        return texts.mapIndexed { index, text -> Block(BlockId("b$index"), pageId, positions[index], text) }
    }

    private val texts = listOf("Intro", "> [!NOTE]- Title", "> - a", "> - b", "> > nested", "after")

    @Test
    fun readsCalloutsAsBlockquotes() {
        assertEquals(
            "Intro\n\n> [!NOTE]- Title\n> - a\n> - b\n>\n> > nested\n\nafter",
            McpMarkdown.render(blocks(*texts.toTypedArray()), includeBlockIds = false),
        )
    }

    @Test
    fun blockMarkersSitInsideTheQuoteAndAreDroppedOnWrite() {
        val markdown = McpMarkdown.render(blocks(*texts.toTypedArray()), includeBlockIds = true)
        assertEquals(
            "<!-- block:b0 -->\nIntro\n\n<!-- block:b1 -->\n> [!NOTE]- Title\n> <!-- block:b2 -->\n> - a\n>\n> <!-- block:b3 -->\n> - b\n>\n" +
                "> > <!-- block:b4 -->\n> > nested\n\n<!-- block:b5 -->\nafter",
            markdown,
        )
        assertEquals(McpMarkdown.Parsed.Blocks(texts), McpMarkdown.parse(markdown))
    }

    @Test
    fun writesGithubAlerts() {
        assertEquals(
            McpMarkdown.Parsed.Blocks(listOf("> [!WARNING] Careful", "> Do not.", "> [!TIP]", "> ```sh\nls\n```")),
            McpMarkdown.parse("> [!Warning]- Careful\n> Do not.\n\n> [!tip]\n> ```sh\n> ls\n> ```"),
        )
    }
}
