package io.hiki.core.embeds

import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.model.blockOrder

/** One embed block: the page and block hosting it, and what it shows. */
data class EmbedReference(val hostPageId: PageId, val hostBlockId: BlockId, val source: EmbedSource)

/**
 * One gutter bracket on a source page (docs/embeds.md §3.3): a contiguous stretch of its live blocks, from
 * [firstBlockId] to [lastBlockId], embedded by exactly the same embeds, hosted on [hostPageIds] (distinct, in the
 * order of the references given).
 */
data class EmbedBracket(val firstBlockId: BlockId, val lastBlockId: BlockId, val hostPageIds: List<PageId>)

/**
 * "Embedded in" (docs/embeds.md §6.2): computed per replica from embed configs, a map source page → the embed blocks
 * that show it. The caller lists only host pages the viewer can see (no count of the others: counts leak too).
 */
object EmbeddedIn {
    /** The embed blocks among [blocks] by source page; deleted blocks and unreadable configs are left out. */
    fun index(blocks: Sequence<Block>): Map<PageId, List<EmbedReference>> {
        val bySource = LinkedHashMap<PageId, MutableList<EmbedReference>>()
        for (block in blocks) {
            if (block.deleted || !EmbedConfigCodec.isEmbedText(block.text)) continue
            val config = EmbedConfigCodec.parse(block.text) ?: continue
            bySource.getOrPut(config.source.pageId) { ArrayList() } += EmbedReference(block.pageId, block.id, config.source)
        }
        return bySource
    }

    fun index(blocks: List<Block>): Map<PageId, List<EmbedReference>> = index(blocks.asSequence())

    /**
     * The brackets of a source page: [sourceBlocks] are its blocks (deleted ones and other pages' are ignored, any
     * order), [references] the embeds of it ([index]'s entry; references to other pages are ignored). A new bracket
     * starts wherever the set of embeds covering a block changes, so each bracket's hosts are exact.
     */
    fun bracketRanges(sourceBlocks: List<Block>, references: List<EmbedReference>): List<EmbedBracket> {
        val live = sourceBlocks.filter { !it.deleted }.sortedWith(blockOrder)
        if (live.isEmpty() || references.isEmpty()) return emptyList()
        val pageId = live.first().pageId
        val relevant = references.filter { it.source.pageId == pageId }
        val brackets = ArrayList<EmbedBracket>()
        var runStart: Block? = null
        var runEnd: Block? = null
        var runCovering: List<EmbedReference> = emptyList()
        fun closeRun() {
            val first = runStart ?: return
            brackets += EmbedBracket(first.id, runEnd!!.id, runCovering.map { it.hostPageId }.distinct())
            runStart = null
        }
        for (block in live) {
            if (block.pageId != pageId) continue
            val covering = relevant.filter { it.source.range.contains(block) }
            if (covering != runCovering) {
                closeRun()
                runCovering = covering
                if (covering.isNotEmpty()) runStart = block
            }
            if (covering.isNotEmpty()) runEnd = block
        }
        closeRun()
        return brackets
    }
}
