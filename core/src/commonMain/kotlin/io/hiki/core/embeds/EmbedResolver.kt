package io.hiki.core.embeds

import io.hiki.core.model.Block
import io.hiki.core.model.PageId
import io.hiki.core.model.blockOrder

/**
 * How the source page of an embed stands for the viewer (docs/embeds.md §3.3, §4.2), as the viewer's own replica sees
 * it. The app derives it like this (a pure function of the replica and `AccessPolicy`):
 *
 * - [Visible]: the page row is present, not deleted, no ancestor deleted, and the viewer can view it.
 * - [InTrash]: the page row is present and the viewer can view it, but it or an ancestor is deleted (in the trash).
 * - [Purged]: the replica knows the page was purged (a purge it received while it held the page). A page the replica
 *   never held is [NotVisible], never [Purged]: telling them apart would leak that a hidden page once existed.
 * - [OtherWorkspace]: the replica knows the page was moved to another workspace (a `moved_out` forwarding the viewer
 *   may see, move-across-workspaces.md §3.3). Embeds across workspaces are not resolved in v1 (§6.4).
 * - [NotVisible]: anything else: no access, or an id the replica doesn't know. Both read the same (A23).
 */
sealed interface EmbedPageStatus {
    data object Visible : EmbedPageStatus

    /** No access or unknown: indistinguishable on purpose. */
    data object NotVisible : EmbedPageStatus

    data object InTrash : EmbedPageStatus

    data object Purged : EmbedPageStatus

    data object OtherWorkspace : EmbedPageStatus
}

/** What [EmbedResolver] reads: the viewer's replica (the app implements it over its stores). */
interface EmbedSourceLookup {
    fun page(pageId: PageId): EmbedPageStatus

    /**
     * The page's blocks as the replica holds them; deleted ones and blocks of other pages may be included (they are
     * filtered), order doesn't matter. Only asked for a [EmbedPageStatus.Visible] page.
     */
    fun liveBlocks(pageId: PageId): List<Block>
}

/** What one embed shows (docs/embeds.md §3.3). */
sealed interface EmbedResolution {
    /**
     * The embedded [blocks] of [pageId] in block order, at most [EmbedResolver.MAX_BLOCKS]; [hiddenCount] more were cut
     * ("Open *X* to see 120 more blocks").
     */
    data class Blocks(val pageId: PageId, val blocks: List<Block>, val hiddenCount: Int) : EmbedResolution

    /** "You can't see this content": no title, no count, no link. */
    data object NoAccess : EmbedResolution

    /** "The source page is in the trash". */
    data object SourceInTrash : EmbedResolution

    /** "The embedded content was deleted" (the source page was purged). */
    data object SourceDeleted : EmbedResolution

    /** "Moved to another workspace". */
    data object OtherWorkspace : EmbedResolution

    /** "The embedded blocks were deleted": the page is there but no live block is in the range. */
    data object Empty : EmbedResolution

    /** "This embed shows itself" (§6.6). */
    data object Cycle : EmbedResolution

    /** Nested deeper than [EmbedResolver.MAX_DEPTH]: "Open *X* to see more". Only for a visible [pageId]. */
    data class TooDeep(val pageId: PageId) : EmbedResolution
}

/**
 * Resolves embeds against the viewer's replica (docs/embeds.md §2.2, §6.6, §6.7). Pure: every replica holding the same
 * rows resolves the same blocks.
 *
 * Nesting: [resolve] takes the **stack** of sources being resolved around the embed, outermost first; a top-level embed
 * (a block of the page being shown) passes an empty stack. To resolve an embed block found among the [EmbedResolution.Blocks]
 * of an embed whose source is `outer`, pass [nested]`(stack, outer)`:
 * ```
 * val top = EmbedResolver.resolve(config, lookup)                    // stack = []
 * for (block in (top as EmbedResolution.Blocks).blocks) {
 *     val inner = EmbedConfigCodec.parse(block.text) ?: continue
 *     EmbedResolver.resolve(inner, lookup, EmbedResolver.nested(emptyList(), config.source))
 * }
 * ```
 * At most [MAX_EAGER_EMBEDS] embeds of one page are resolved eagerly; the app resolves the rest when they scroll into view.
 */
object EmbedResolver {
    /** Blocks shown per embed (§6.7). */
    const val MAX_BLOCKS: Int = 500

    /** An embed inside an embed inside an embed; deeper is [EmbedResolution.TooDeep] (§6.6). */
    const val MAX_DEPTH: Int = 3

    /** Embeds per page resolved eagerly (§6.7); the app's rule, here as the shared constant. */
    const val MAX_EAGER_EMBEDS: Int = 50

    /**
     * What [config] shows, inside the embeds of [stack] (outermost first). In order: the source page's status (a page
     * the viewer can't see is [EmbedResolution.NoAccess] whatever else holds), a cycle (the source overlaps a source
     * on the stack: same page and a live block in both ranges, or either range the whole page), the depth cap, then
     * the blocks in range.
     */
    fun resolve(config: EmbedConfig, lookup: EmbedSourceLookup, stack: List<EmbedSource> = emptyList()): EmbedResolution {
        val source = config.source
        when (lookup.page(source.pageId)) {
            EmbedPageStatus.Visible -> Unit
            EmbedPageStatus.NotVisible -> return EmbedResolution.NoAccess
            EmbedPageStatus.InTrash -> return EmbedResolution.SourceInTrash
            EmbedPageStatus.Purged -> return EmbedResolution.SourceDeleted
            EmbedPageStatus.OtherWorkspace -> return EmbedResolution.OtherWorkspace
        }
        val pageBlocks = lookup.liveBlocks(source.pageId).filter { !it.deleted && it.pageId == source.pageId }
        if (stack.any { outer -> overlaps(outer, source, pageBlocks) }) return EmbedResolution.Cycle
        if (stack.size >= MAX_DEPTH) return EmbedResolution.TooDeep(source.pageId)
        val inRange = blocksIn(source.range, pageBlocks)
        if (inRange.isEmpty()) return EmbedResolution.Empty
        return EmbedResolution.Blocks(source.pageId, inRange.take(MAX_BLOCKS), (inRange.size - MAX_BLOCKS).coerceAtLeast(0))
    }

    /** The stack for embeds found inside the resolved blocks of [outer], itself resolved inside [stack]. */
    fun nested(stack: List<EmbedSource>, outer: EmbedSource): List<EmbedSource> = stack + outer

    /** The live blocks of [pageBlocks] inside [range], in block order. */
    fun blocksIn(range: BlockRange, pageBlocks: List<Block>): List<Block> =
        pageBlocks.filter { !it.deleted && range.contains(it) }.sortedWith(blockOrder)

    /**
     * Whether two sources show a common block: the same page and either range the whole page, or a live block of
     * [pageBlocks] (that page's blocks) in both.
     */
    fun overlaps(first: EmbedSource, second: EmbedSource, pageBlocks: List<Block>): Boolean {
        if (first.pageId != second.pageId) return false
        if (first.range.isWholePage || second.range.isWholePage) return true
        return pageBlocks.any { !it.deleted && it.pageId == first.pageId && first.range.contains(it) && second.range.contains(it) }
    }
}
