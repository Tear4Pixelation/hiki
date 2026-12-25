package io.hiki.app.outline

import io.hiki.core.markdown.BlockKind
import io.hiki.core.markdown.Container
import io.hiki.core.markdown.DisplayProjection
import io.hiki.core.markdown.InlineParser
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId

/**
 * One heading of a page's outline (docs/ui-outline.md): block [blockId] at [blockIndex] of the editor's blocks, H[level],
 * its text as shown (markers hidden, links as their titles). [foldedCallouts] are the headers of the collapsed callouts
 * around it, outermost first, then the collapsed headings whose sections hold it; picking the entry unfolds them.
 */
data class OutlineEntry(
    val blockId: BlockId,
    val blockIndex: Int,
    val level: Int,
    val text: String,
    val foldedCallouts: List<BlockId> = emptyList(),
) {
    /** Listed with `unfold_more`: the heading is in a folded callout or a collapsed heading's section. */
    val isFolded: Boolean get() = foldedCallouts.isNotEmpty()
}

/** Which headings a page's outline lists, and when it is shown at all (docs/ui-outline.md §2). */
object PageOutline {
    /**
     * The outline (minimap, top-bar button, phone title, Ctrl+Shift+O) is shown only from this many headings on
     * (coordinator decision 2026-11-27); with fewer, everything is hidden and Ctrl+Shift+O says so.
     */
    const val MIN_HEADINGS: Int = 2

    /** The snackbar for Ctrl+Shift+O (and "Page: Outline") on a page with fewer than [MIN_HEADINGS] headings. */
    const val NO_HEADINGS_MESSAGE: String = "This page has no headings"

    fun isShown(entries: List<OutlineEntry>): Boolean = entries.size >= MIN_HEADINGS

    /**
     * The headings (H1–H3, also inside quotes and callouts) of the blocks [texts] with ids [ids], in page order. Callout
     * titles and database blocks are not headings and are not listed; an empty heading is left out. [structure] is the
     * blocks' containers ([io.hiki.core.markdown.Containers.structure]), [isCollapsed] the viewer's folds.
     */
    fun entries(
        ids: List<BlockId>,
        texts: List<String>,
        structure: List<List<Container>>,
        isCollapsed: (Container) -> Boolean,
        pageTitle: (PageId) -> String?,
        /** The collapsed headings whose sections hold block [index] (docs/editor.md §16), outermost first. */
        collapsedHeadingsAround: (index: Int) -> List<BlockId> = { emptyList() },
    ): List<OutlineEntry> {
        val entries = ArrayList<OutlineEntry>()
        for (index in texts.indices) {
            val text = texts[index]
            val parsed = InlineParser.parse(text)
            val level = when (parsed.syntax.kind) {
                BlockKind.Heading1 -> 1
                BlockKind.Heading2 -> 2
                BlockKind.Heading3 -> 3
                else -> continue
            }
            val shown = io.hiki.app.editor.withFileNames(DisplayProjection.project(parsed, pageTitle).text).replace('\n', ' ').trim()
            if (shown.isEmpty()) continue
            val folded = structure.getOrNull(index).orEmpty()
                .filter { container -> container.isCallout && container.start != index && isCollapsed(container) }
                .mapNotNull { container -> ids.getOrNull(container.start) } + collapsedHeadingsAround(index)
            entries += OutlineEntry(ids[index], index, level, shown, folded)
        }
        return entries
    }

    /** The menu's search: entries whose text contains every word of [query], ignoring case. */
    fun matching(entries: List<OutlineEntry>, query: String): List<OutlineEntry> {
        val words = query.trim().split(' ').filter { it.isNotEmpty() }
        if (words.isEmpty()) return entries
        return entries.filter { entry -> words.all { word -> entry.text.contains(word, ignoreCase = true) } }
    }
}
