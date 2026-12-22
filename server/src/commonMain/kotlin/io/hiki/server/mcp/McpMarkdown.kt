package io.hiki.server.mcp

import io.hiki.core.databases.isDatabaseBlockText
import io.hiki.core.editing.BlockEditing
import io.hiki.core.markdown.MarkdownBlocks
import io.hiki.core.model.Block
import io.hiki.core.operations.OperationLimits
import io.hiki.core.search.TextSearch

/**
 * Pages as Markdown for the MCP tools (research/mcp-practices.md §4, §5). Hiki's blocks are Markdown already (the
 * block kind is the start of its text, `BlockSyntax`), so:
 *
 * - **Reading** joins the blocks' own text ([MarkdownBlocks.join]): list items one line apart, everything else a blank
 *   line apart, blocks in quotes and callouts as blockquotes (docs/callouts.md §4; block markers inside them carry the
 *   `> ` too). A database
 *   block (` ```hiki-database `, its JSON configuration) reads as its first view with its rows when they are few
 *   ([McpDatabaseViews.inline]); its JSON is never served.
 * - **Writing** splits Markdown into block texts with the editor's own paste rules ([BlockEditing.pastedBlocks]): a
 *   blank line, or a line that starts a block of its own (heading, list item, to-do, quote, divider, code or math
 *   fence), starts a new block; a fenced code or math block stays one block; blockquotes and `> [!NOTE]` callouts become
 *   container blocks. The `<!-- block:… -->` lines `read_page`
 *   writes are dropped, so a page read with block ids can be written back.
 *
 * An image is a line `![alt](hiki:file/<id>)` of its own (upload_image makes the file). Not supported as such (they
 * arrive as the text they are, in paragraphs): tables, HTML, setext headings,
 * headings deeper than `###`, multi-paragraph list items, tables inside quotes. Database blocks can't be written (refused).
 */
internal object McpMarkdown {
    /** The largest Markdown one write accepts (research/mcp-practices.md §7: 200 KB). */
    const val MAX_MARKDOWN_CHARS: Int = 200_000

    private val markerLine = Regex("""^\s*(?:>\s?)*<!-- block:[0-9A-Za-z-]{1,64} -->\s*$""")

    /** The line `read_page` writes before a block when asked for block ids. */
    fun blockMarker(block: Block): String = "<!-- block:${block.id.value} -->"

    /** What [parse] made of a write's Markdown. */
    sealed interface Parsed {
        data class Blocks(val texts: List<String>) : Parsed

        /** Not written: [message] says what to change. */
        data class Refused(val message: String) : Parsed
    }

    /** [markdown] as block texts (possibly none, for an empty body), or why it can't be written. */
    fun parse(markdown: String): Parsed {
        if (markdown.length > MAX_MARKDOWN_CHARS) {
            return Parsed.Refused("The Markdown is ${markdown.length} characters; at most $MAX_MARKDOWN_CHARS fit in one write. Split it and append the rest with append_to_page.")
        }
        // A read embed region (docs/embeds.md §6.5): its blocks are the source page's, edited there.
        if (McpEmbeds.containsRegion(markdown)) {
            return Parsed.Refused("Embedded content (between <!-- embed … --> and <!-- /embed -->) belongs to its source page and can't be written here. Leave the region out (the embed block stays) or edit the source page with its block ids.")
        }
        val withoutMarkers = markdown.replace("\r\n", "\n").replace('\r', '\n').split('\n').filterNot { markerLine.matches(it) }.joinToString("\n")
        val texts = BlockEditing.pastedBlocks(withoutMarkers).map { it.trimEnd() }.filter { it.isNotBlank() }
        for (text in texts) {
            if (isDatabaseBlockText(text)) return Parsed.Refused("Database blocks (```hiki-database) can't be written through MCP. Leave them out.")
            if (text.length > OperationLimits.MAX_TEXT_LENGTH) {
                return Parsed.Refused("One block is ${text.length} characters; a block holds at most ${OperationLimits.MAX_TEXT_LENGTH}. Break it up with blank lines.")
            }
        }
        return Parsed.Blocks(texts)
    }

    /** True for a database block (not editable through MCP). */
    fun isDatabase(block: Block): Boolean = isDatabaseBlockText(block.text)

    /** One block as a one-line preview shows it (diff summaries); `read_page` renders databases with [render]'s [databases]. */
    fun blockText(block: Block): String =
        if (isDatabase(block)) {
            val names = TextSearch.searchableBlockText(block.text).ifBlank { "untitled view" }
            "[Database: $names] (its setup: get_database; its rows: query_database with a filter; change its views with update_database_view)"
        } else {
            block.text
        }

    /**
     * The page body: [blocks] (live, in page order) as Markdown, each preceded by its marker if [includeBlockIds]. A
     * database block reads as [databases]' text for it (its views and rows, [McpDatabaseViews.inline]), else [blockText].
     */
    fun render(
        blocks: List<Block>,
        includeBlockIds: Boolean,
        databases: Map<io.hiki.core.model.BlockId, String> = emptyMap(),
        /** Embed blocks as their marked regions ([McpEmbeds.inline], docs/embeds.md §6.5). */
        embeds: Map<io.hiki.core.model.BlockId, String> = emptyMap(),
    ): String =
        MarkdownBlocks.join(
            blocks.map { block -> databases[block.id]?.trimEnd() ?: embeds[block.id] ?: blockText(block) },
            tightLists = !includeBlockIds,
            skipBlank = false,
            lineBefore = if (includeBlockIds) { index -> blockMarker(blocks[index]) } else null,
        )

    /** A short one-line preview of [text] for diff summaries and snippets. */
    fun preview(text: String, length: Int = PREVIEW_LENGTH): String {
        val oneLine = text.replace('\n', ' ').trim()
        return if (oneLine.length <= length) oneLine else oneLine.take(length - 1) + "…"
    }

    private const val PREVIEW_LENGTH = 80
}
