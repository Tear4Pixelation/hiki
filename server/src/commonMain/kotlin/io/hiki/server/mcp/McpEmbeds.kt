package io.hiki.server.mcp

import io.hiki.core.embeds.EmbedConfigCodec
import io.hiki.core.embeds.EmbedContent
import io.hiki.core.embeds.EmbedResolution
import io.hiki.core.embeds.EmbedResolver
import io.hiki.core.embeds.EmbedSource
import io.hiki.core.markdown.BlockSyntax
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.sql.SqlStateView

/**
 * Embed blocks in `read_page` (docs/embeds.md §6.5): each reads as a marked region with the source's blocks as Markdown,
 * resolved with the agent's own access (capped at its owner's):
 *
 * ```
 * <!-- embed block:<embedId> from page "Release notes" (<pageId>) -->
 * …the embedded blocks (with include_block_ids: their source ids, so update_page on the source can edit them)…
 * <!-- /embed -->
 * ```
 *
 * A source the agent can't read: `<!-- embed: content not visible -->` (no title, no id). The inner blocks can't be
 * written through the embedding page ([McpMarkdown.parse] refuses the region).
 */
internal object McpEmbeds {
    const val END_MARKER = "<!-- /embed -->"
    const val NOT_VISIBLE = "<!-- embed: content not visible -->"

    /** The text each embed block of [blocks] reads as, by block id; [stack]: the embeds around them (cycles, depth). */
    suspend fun inline(place: McpPlace, view: SqlStateView, blocks: List<Block>, includeBlockIds: Boolean, stack: List<EmbedSource> = emptyList()): Map<BlockId, String> {
        val result = HashMap<BlockId, String>()
        for (block in blocks) {
            if (!BlockSyntax.of(block.text).isEmbed) continue
            val config = EmbedConfigCodec.parse(block.text) ?: continue
            val resolution = EmbedContent.resolve(config, view, canView = { page -> place.isReadable(view, page) }, stack = stack)
            result[block.id] = when (resolution) {
                is EmbedResolution.Blocks -> {
                    val title = view.page(resolution.pageId)?.title?.ifBlank { "Untitled" } ?: "Untitled"
                    val nested = inline(place, view, resolution.blocks, includeBlockIds, EmbedResolver.nested(stack, config.source))
                    val body = McpMarkdown.render(resolution.blocks, includeBlockIds, embeds = nested)
                    val more = if (resolution.hiddenCount > 0) "\n(${resolution.hiddenCount} more blocks: read_page on the source page)" else ""
                    "<!-- embed block:${block.id.value} from page \"${commentSafe(title)}\" (${resolution.pageId.value}) -->\n$body$more\n$END_MARKER"
                }
                EmbedResolution.NoAccess -> NOT_VISIBLE
                else -> "<!-- embed block:${block.id.value}: ${stateText(resolution)} -->"
            }
        }
        return result
    }

    private fun stateText(resolution: EmbedResolution): String = when (resolution) {
        EmbedResolution.Empty -> "the embedded blocks were deleted"
        EmbedResolution.SourceInTrash -> "the source page is in the trash"
        EmbedResolution.SourceDeleted -> "the embedded content was deleted"
        EmbedResolution.OtherWorkspace -> "moved to another workspace"
        EmbedResolution.Cycle -> "this embed shows itself"
        is EmbedResolution.TooDeep -> "nested too deep; read_page on page ${resolution.pageId.value}"
        else -> "content not visible"
    }

    /** A title inside an HTML comment: no `--` (it would end the comment early), no `"` (it ends the quoted title). */
    private fun commentSafe(title: String): String = title.replace("--", "—").replace('"', '\'').replace('\n', ' ')

    /** Whether written Markdown holds a read embed region (its blocks belong to the source page, not this one). */
    fun containsRegion(markdown: String): Boolean = markdown.contains("<!-- embed") || markdown.contains(END_MARKER)
}
