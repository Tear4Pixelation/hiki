package io.hiki.core.editing

import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.CompoundEdits
import io.hiki.core.ordering.FractionalIndex
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Found by MultiEditorFuzzTest (docs/rtc.md §8): two people press Enter at the end of the same block at the same time.
 * `FractionalIndex.between` is deterministic, so both new blocks get the same key; Enter (or a paste) in the first of
 * them then asked for a key between two equal keys and the editor crashed ("Keys out of order").
 */
class EqualPositionsTest {
    private val pageId = PageId.generate()
    private val first = FractionalIndex("a0")
    private val twin = FractionalIndex.between(first, null)
    private val blocks = listOf(
        Block(BlockId.generate(), pageId, first, "one"),
        Block(BlockId.generate(), pageId, twin, "mine"),
        Block(BlockId.generate(), pageId, twin, "theirs"),
    )

    @Test
    fun enterBetweenTwoBlocksWithTheSameKeyGoesAfterBoth() {
        val result = CompoundEdits.enter(blocks, 1, 4, 4, BlockId.generate()).result
        val created = result.blocks[2]
        assertTrue(created.position > twin, "after both equal keys: ${created.position}")
    }

    @Test
    fun pastingSeveralBlocksThereWorksToo() {
        val result = BlockEditing.insertText(blocks, Caret(blocks[1].id, 4), "a\n\nb\n\nc", BlockId::generate)
        val created = result.blocks.filter { block -> blocks.none { it.id == block.id } }
        assertEquals(2, created.size)
        assertTrue(created.all { it.position > twin }, "after both equal keys: ${created.map { it.position }}")
    }

    /** Callouts, Duplicate block and container moves (master, merged into RTC) place blocks next to the equal keys too. */
    @Test
    fun containerEditsNextToEqualKeysNeverThrow() {
        val duplicated = ContainerEditing.duplicate(blocks, 1, BlockId::generate).blocks.filter { block -> blocks.none { it.id == block.id } }
        assertTrue(duplicated.single().position > twin, "after both equal keys: ${duplicated.map { it.position }}")
        val callout = ContainerEditing.insertCallout(blocks, 1, io.hiki.core.markdown.CalloutType.Note, BlockId.generate(), BlockId.generate())
        val calloutKeys = callout.blocks.filter { block -> blocks.none { it.id == block.id } }.map { it.position }
        assertTrue(calloutKeys.all { it > twin } && calloutKeys == calloutKeys.sorted(), "after both equal keys: $calloutKeys")
        val wrapped = ContainerEditing.wrap(blocks, 2..2, io.hiki.core.markdown.CalloutType.Note, BlockId.generate())
        val header = wrapped.blocks.single { block -> blocks.none { it.id == block.id } }
        assertTrue(header.position > first && header.position < twin, "before both equal keys: ${header.position}")
        val moved = ContainerEditing.move(blocks, 0, 2)!!
        assertEquals(3, moved.size)
        assertTrue(moved.single { it.id == blocks[0].id }.position < twin, "before both equal keys")
    }

    @Test
    fun theHelpersSkipEqualKeys() {
        val keys = blocks.map { it.position }
        assertEquals(FractionalIndex.between(twin, null), FractionalIndex.after(keys, 1))
        assertEquals(FractionalIndex.between(first, twin), FractionalIndex.at(keys, 2), "before both equal keys")
        assertEquals(FractionalIndex.between(null, first), FractionalIndex.at(keys, 0))
        assertEquals(FractionalIndex.between(twin, null), FractionalIndex.at(keys, 3))
        val ordinary = listOf(FractionalIndex("a0"), FractionalIndex("a2"))
        assertEquals(FractionalIndex.between(ordinary[0], ordinary[1]), FractionalIndex.after(ordinary, 0))
    }
}
