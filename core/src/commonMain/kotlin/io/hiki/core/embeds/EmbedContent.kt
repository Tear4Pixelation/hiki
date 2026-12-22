package io.hiki.core.embeds

import io.hiki.core.model.Block
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.model.blockOrder
import io.hiki.core.operations.TreeReader

/**
 * An embed's content read straight from a state view (docs/embeds.md §6.3 export and publish, §6.5 MCP), where the
 * editor's live replica isn't there: the source's status for a reader ([canView]: their access; a client replica holds
 * only what its user may view, so it passes `{ true }`) and its blocks, resolved by [EmbedResolver] with [stack] (the
 * embeds around this one: cycles and the depth cap).
 */
object EmbedContent {
    suspend fun resolve(
        config: EmbedConfig,
        view: TreeReader,
        canView: suspend (Page) -> Boolean = { true },
        stack: List<EmbedSource> = emptyList(),
    ): EmbedResolution {
        val pageId = config.source.pageId
        val status = statusOf(pageId, view, canView)
        val blocks = if (status == EmbedPageStatus.Visible) view.blocksOfPage(pageId).filter { !it.deleted }.sortedWith(blockOrder) else emptyList()
        val lookup = object : EmbedSourceLookup {
            override fun page(pageId: PageId): EmbedPageStatus = if (pageId == config.source.pageId) status else EmbedPageStatus.NotVisible

            override fun liveBlocks(pageId: PageId): List<Block> = if (pageId == config.source.pageId) blocks else emptyList()
        }
        return EmbedResolver.resolve(config, lookup, stack)
    }

    /** [pageId] for a reader: missing, a type description or not viewable read the same (A23); deleted or under a deleted page: in the trash. */
    suspend fun statusOf(pageId: PageId, view: TreeReader, canView: suspend (Page) -> Boolean = { true }): EmbedPageStatus {
        val page = view.page(pageId) ?: return EmbedPageStatus.NotVisible
        if (page.isTypeDescription) return EmbedPageStatus.NotVisible
        // [canView] may refuse pages in the trash itself (MCP's readable pages): they then read as not visible.
        if (!canView(page)) return EmbedPageStatus.NotVisible
        val inTrash = page.deleted || view.parentChain(pageId).any { ancestor -> view.page(ancestor)?.deleted == true }
        return if (inTrash) EmbedPageStatus.InTrash else EmbedPageStatus.Visible
    }
}
