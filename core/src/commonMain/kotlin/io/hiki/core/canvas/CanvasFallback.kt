package io.hiki.core.canvas

import io.hiki.core.markdown.BlockSyntax
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId

/**
 * The reading-order fallback of a canvas (docs/canvas.md §7.1): what Markdown, HTML and PDF exports, publishing's
 * reading-order HTML and screen readers get. Frames become `## <title>` headings, each followed by its items' blocks;
 * then the free items, then the unplaced lane.
 */
object CanvasFallback {
    /**
     * The live blocks of a canvas page in reading order; a frame's title block comes back as a level-2 heading (its own
     * heading marker, if any, replaced). Connectors are left out (C2 adds a "Connections" list).
     */
    fun blocksInReadingOrder(blocks: List<Block>): List<Block> {
        val scene = CanvasScene(blocks)
        val content = scene.readingOrder().flatMap { item ->
            if (item.type == CanvasItemType.Frame) {
                listOf(item.head.copy(text = "## " + frameTitle(item.head.text).ifBlank { "Frame" }))
            } else {
                item.blocks
            }
        }
        // C2: a final "Connections" list, one arrow a line (`- Idea A → Idea B: label`), each the arrow's own block.
        val connections = scene.connections()
        if (connections.isEmpty()) return content
        val first = connections.first().connector.head
        val heading = first.copy(id = BlockId(first.id.value + "-connections"), text = "## Connections")
        return content + heading + connections.map { connection -> connection.connector.head.copy(text = "- " + connectionLine(connection)) }
    }

    /** `Idea A → Idea B: label` (↔ for both heads, — for none; a loose end is "…"). */
    fun connectionLine(connection: CanvasConnection): String {
        val arrow = when (connection.heads) {
            ConnectorHeads.End -> "→"
            ConnectorHeads.Both -> "↔"
            ConnectorHeads.None -> "—"
        }
        val line = "${itemName(connection.from)} $arrow ${itemName(connection.to)}"
        return if (connection.label.isBlank()) line else "$line: ${connection.label.lineSequence().first().trim()}"
    }

    /** An item named in one line: a frame's title, a page card's label, "Image", a card's first line without its marker. */
    fun itemName(item: CanvasItem?): String {
        item ?: return "…"
        val name = when (item.type) {
            CanvasItemType.PageCard -> pageCardLabel(item.head.text)
            CanvasItemType.Image -> "Image"
            CanvasItemType.Embed -> "Embed"
            else -> frameTitle(item.head.text.lineSequence().firstOrNull().orEmpty())
        }
        return name?.trim()?.take(80)?.ifBlank { null } ?: if (item.type == CanvasItemType.Frame) "Frame" else "Untitled"
    }

    /** A frame's title as plain text: its block's text without a heading marker. */
    fun frameTitle(text: String): String {
        val syntax = BlockSyntax.of(text)
        return text.substring(syntax.prefixEnd.coerceAtMost(text.length)).trim()
    }
}
