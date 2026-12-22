package io.hiki.app.editor

import io.hiki.core.embeds.BlockRange
import io.hiki.core.embeds.EmbedSource
import io.hiki.core.model.Block
import io.hiki.core.model.PageId

/**
 * Hiki's clipboard flavour for copied blocks (docs/embeds.md §1.3): beside the Markdown on the system clipboard, the
 * page and range it was copied from, so a paste of exactly that Markdown can offer **Paste as Embed**. Like
 * [CutClipboard] it lives in the workspace session ([PageEditing]): a paste in another workspace (or another app, or
 * after anything else was copied) finds nothing, and the person copied it from a page they could view.
 *
 * Two records: the last explicit copy (select mode's Copy) and the current cross-block text selection, whose Markdown
 * the platform copies by itself (the editor can't see that copy, only the selection that would be copied).
 */
class BlockRangeClipboard {
    /** Blocks of [source] whose Markdown was (or would be) copied as [markdown]. */
    class Copied(val source: EmbedSource.Range, val markdown: String) {
        val pageId: PageId get() = source.pageId
    }

    internal var lastCopy: Copied? = null
        private set
    internal var selection: Copied? = null
        private set

    /** Select mode copied blocks [firstIndex]..[lastIndex] of [orderedBlocks] (page [pageId]) as [markdown]. */
    fun recordCopy(pageId: PageId, orderedBlocks: List<Block>, firstIndex: Int, lastIndex: Int, markdown: String) {
        lastCopy = copiedOf(pageId, orderedBlocks, firstIndex, lastIndex, markdown)
    }

    /** A cross-block selection of blocks [firstIndex]..[lastIndex] is shown as [markdown] (what a Ctrl+C copies). */
    fun recordSelection(pageId: PageId, orderedBlocks: List<Block>, firstIndex: Int, lastIndex: Int, markdown: String) {
        selection = copiedOf(pageId, orderedBlocks, firstIndex, lastIndex, markdown)
    }

    /** The copied range that [pasted] is the Markdown of, or null (other text: a plain paste, no menu). */
    fun match(pasted: String): Copied? {
        val wanted = pasted.trim()
        if (wanted.isEmpty()) return null
        return listOfNotNull(lastCopy, selection).firstOrNull { copied -> copied.markdown.trim() == wanted }
    }

    private fun copiedOf(pageId: PageId, orderedBlocks: List<Block>, firstIndex: Int, lastIndex: Int, markdown: String): Copied? {
        if (firstIndex !in orderedBlocks.indices || lastIndex !in firstIndex until orderedBlocks.size) return null
        return Copied(EmbedSource.Range(pageId, BlockRange.ofSelection(orderedBlocks, firstIndex, lastIndex)), markdown)
    }
}
