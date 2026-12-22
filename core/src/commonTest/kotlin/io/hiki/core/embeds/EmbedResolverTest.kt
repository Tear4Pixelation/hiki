package io.hiki.core.embeds

import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.ordering.FractionalIndex
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/** docs/embeds.md §2.2 (every row of the table), §6.6 cycles and depth, §6.7 limits, §3.3 source states. */
class EmbedResolverTest {
    private fun id(prefix: String, number: Int) = "00000000-0000-7000-$prefix-" + number.toString(16).padStart(12, '0')

    private val source = PageId(id("8000", 1))
    private val otherPage = PageId(id("8000", 2))
    private val host = PageId(id("8000", 3))

    private fun blockId(number: Int) = BlockId(id("b000", number))

    private fun block(number: Int, position: String, pageId: PageId = source, deleted: Boolean = false) =
        Block(blockId(number), pageId, FractionalIndex(position), "block $number", deleted = deleted)

    /** A page "a0".."a5" (blocks 0..5) with the embed covering blocks 1..3 as select mode makes it. */
    private val page = listOf(block(0, "a0"), block(1, "a1"), block(2, "a2"), block(3, "a3"), block(4, "a4"), block(5, "a5"))
    private val range = BlockRange.ofSelection(page, 1, 3)
    private val config = EmbedConfig(EmbedSource.of(source, range))

    private class Replica(
        var blocks: List<Block>,
        val statuses: Map<PageId, EmbedPageStatus> = emptyMap(),
    ) : EmbedSourceLookup {
        override fun page(pageId: PageId): EmbedPageStatus = statuses[pageId] ?: EmbedPageStatus.Visible

        override fun liveBlocks(pageId: PageId): List<Block> = blocks.filter { it.pageId == pageId }
    }

    private fun resolvedIds(blocks: List<Block>, embed: EmbedConfig = config): List<Int> {
        val resolution = EmbedResolver.resolve(embed, Replica(blocks))
        if (resolution == EmbedResolution.Empty) return emptyList()
        return assertIs<EmbedResolution.Blocks>(resolution).blocks.map { block -> block.id.value.takeLast(12).toInt(16) }
    }

    private fun List<Block>.replace(number: Int, change: (Block) -> Block) = map { if (it.id == blockId(number)) change(it) else it }

    @Test
    fun aSelectionRunsFromTheFirstBlockToTheOneAfterTheLast() {
        assertEquals(RangeBound(FractionalIndex("a1"), blockId(1)), range.from)
        assertEquals(RangeBound(FractionalIndex("a4"), blockId(4)), range.until)
        assertEquals(BlockRange(RangeBound.of(page[4]), null), BlockRange.ofSelection(page, 4, 5), "ending at the last block: open end")
        assertEquals(listOf(1, 2, 3), resolvedIds(page))
        assertFailsWith<IllegalArgumentException> { BlockRange.ofSelection(page, 3, 1) }
    }

    @Test
    fun aBlockInsertedBetweenAppears() {
        assertEquals(listOf(1, 10, 2, 3), resolvedIds(page + block(10, "a1V")))
    }

    @Test
    fun enterAtTheEndOfTheLastBlockStaysIn() {
        // block.split of block 3 creates its tail between it and block 4, before the until bound.
        val split = FractionalIndex.between(FractionalIndex("a3"), FractionalIndex("a4"))
        assertEquals(listOf(1, 2, 3, 11), resolvedIds(page + block(11, split.key)))
    }

    @Test
    fun aBlockInsertedRightBeforeTheFirstStaysOut() {
        val before = FractionalIndex.between(FractionalIndex("a0"), FractionalIndex("a1"))
        assertEquals(listOf(1, 2, 3), resolvedIds(page + block(12, before.key)))
    }

    @Test
    fun deletingTheFirstBlockStartsTheRangeAtTheNext() {
        assertEquals(listOf(2, 3), resolvedIds(page.replace(1) { it.copy(deleted = true) }))
    }

    @Test
    fun theFirstBlockMovedElsewhereLeavesAndTheRangeStays() {
        assertEquals(listOf(2, 3), resolvedIds(page.replace(1) { it.copy(position = FractionalIndex("a9")) }))
        assertEquals(listOf(2, 3), resolvedIds(page.replace(1) { it.copy(position = FractionalIndex.between(null, FractionalIndex("a0"))) }))
    }

    @Test
    fun aBlockMovedIntoTheStretchAppears() {
        assertEquals(listOf(1, 2, 5, 3), resolvedIds(page.replace(5) { it.copy(position = FractionalIndex("a2V")) }))
    }

    @Test
    fun theUntilBlockDeletedOrMovedChangesNothing() {
        assertEquals(listOf(1, 2, 3), resolvedIds(page.replace(4) { it.copy(deleted = true) }))
        assertEquals(listOf(1, 2, 3), resolvedIds(page.replace(4) { it.copy(position = FractionalIndex("a0V")) }))
        assertEquals(listOf(1, 2, 3), resolvedIds(page.filterNot { it.id == blockId(4) }), "compacted away")
    }

    @Test
    fun everythingDeletedIsEmpty() {
        val deleted = page.map { if (it.id in setOf(blockId(1), blockId(2), blockId(3))) it.copy(deleted = true) else it }
        assertEquals(EmbedResolution.Empty, EmbedResolver.resolve(config, Replica(deleted)))
    }

    @Test
    fun aBlockMovedToAnotherPageLeaves() {
        assertEquals(listOf(1, 3), resolvedIds(page.replace(2) { it.copy(pageId = otherPage) }))
    }

    @Test
    fun equalPositionsAreOrderedById() {
        // Two devices inserted at the same key: both at "a2", ordered by id like blockOrder.
        val concurrent = page + block(21, "a2") + block(20, "a1")
        assertEquals(listOf(1, 20, 2, 21, 3), resolvedIds(concurrent))
        // A bound with the same position as a block is decided by the id: block 0x15 at "a4" sorts after block 4's key.
        val atUntil = page + Block(BlockId(id("b000", 0x0)), source, FractionalIndex("a4"), "low id at a4")
        assertEquals(listOf(1, 2, 3, 0), resolvedIds(atUntil), "an id below the until block's at its position is inside")
        assertEquals(listOf(1, 2, 3), resolvedIds(page + block(22, "a4")))
    }

    @Test
    fun aWholePageEmbedShowsEveryLiveBlockIncludingNewOnesAtTheTop() {
        val whole = EmbedConfig(EmbedSource.of(source, BlockRange.WHOLE_PAGE))
        assertIs<EmbedSource.WholePage>(whole.source)
        assertEquals(listOf(30, 0, 1, 2, 3, 4, 5), resolvedIds(page + block(30, FractionalIndex.between(null, FractionalIndex("a0")).key), whole))
    }

    @Test
    fun atMostFiveHundredBlocksAreShown() {
        val positions = FractionalIndex.nBetween(null, null, 620)
        val many = positions.mapIndexed { i, position -> block(100 + i, position.key) }
        val resolution = assertIs<EmbedResolution.Blocks>(EmbedResolver.resolve(EmbedConfig(EmbedSource.WholePage(source)), Replica(many)))
        assertEquals(EmbedResolver.MAX_BLOCKS, resolution.blocks.size)
        assertEquals(120, resolution.hiddenCount)
        assertEquals(many.take(500).map { it.id }, resolution.blocks.map { it.id })
        assertEquals(0, assertIs<EmbedResolution.Blocks>(EmbedResolver.resolve(config, Replica(page))).hiddenCount)
    }

    @Test
    fun sourceStatusesComeBeforeEverythingElse() {
        fun resolveWith(status: EmbedPageStatus) = EmbedResolver.resolve(config, Replica(page, mapOf(source to status)), stack = List(5) { EmbedSource.WholePage(source) })
        assertEquals(EmbedResolution.NoAccess, resolveWith(EmbedPageStatus.NotVisible))
        assertEquals(EmbedResolution.SourceInTrash, resolveWith(EmbedPageStatus.InTrash))
        assertEquals(EmbedResolution.SourceDeleted, resolveWith(EmbedPageStatus.Purged))
        assertEquals(EmbedResolution.OtherWorkspace, resolveWith(EmbedPageStatus.OtherWorkspace))
    }

    @Test
    fun anEmbedOverlappingOneOnTheStackIsACycle() {
        val replica = Replica(page)
        // A embeds B embeds A: each alone resolves; the inner repetition is cut.
        assertIs<EmbedResolution.Blocks>(EmbedResolver.resolve(config, replica))
        assertEquals(EmbedResolution.Cycle, EmbedResolver.resolve(config, replica, EmbedResolver.nested(emptyList(), config.source)))
        // Overlapping ranges of the same page are a cycle; disjoint ones aren't; a whole page overlaps any range of it.
        val overlapping = EmbedSource.of(source, BlockRange.ofSelection(page, 3, 4))
        val disjoint = EmbedSource.of(source, BlockRange.ofSelection(page, 4, 5))
        assertEquals(EmbedResolution.Cycle, EmbedResolver.resolve(config, replica, listOf(overlapping)))
        assertIs<EmbedResolution.Blocks>(EmbedResolver.resolve(config, replica, listOf(disjoint)))
        assertEquals(EmbedResolution.Cycle, EmbedResolver.resolve(config, replica, listOf(EmbedSource.WholePage(source))))
        assertIs<EmbedResolution.Blocks>(EmbedResolver.resolve(config, replica, listOf(EmbedSource.WholePage(otherPage))))
    }

    @Test
    fun nestingStopsAtDepthThree() {
        val replica = Replica(page + block(40, "a0", pageId = otherPage) + block(41, "a0", pageId = host))
        val outer = EmbedSource.WholePage(otherPage)
        val middle = EmbedSource.WholePage(host)
        assertIs<EmbedResolution.Blocks>(EmbedResolver.resolve(config, replica, emptyList()), "depth 1")
        assertIs<EmbedResolution.Blocks>(EmbedResolver.resolve(config, replica, listOf(outer)), "depth 2")
        assertIs<EmbedResolution.Blocks>(EmbedResolver.resolve(config, replica, listOf(outer, middle)), "depth 3")
        val tooDeep = listOf(outer, middle, EmbedSource.WholePage(PageId(id("8000", 9))))
        assertEquals(EmbedResolution.TooDeep(source), EmbedResolver.resolve(config, replica, tooDeep))
    }
}
