package io.hiki.core.operations

import io.hiki.core.model.BlockId
import io.hiki.core.model.DeviceId
import io.hiki.core.text.BlockText
import io.hiki.core.text.CharId
import io.hiki.core.text.RemovedSpan
import io.hiki.core.text.TextDelta
import io.hiki.core.text.TextDeleteRange
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/** Selective text undo's bookkeeping of re-typed characters (docs/rtc.md §4.4, [TextReplacement]). */
class TextUndoReplacementTest {
    private val device = DeviceId("00000000-0000-7000-8000-0000000000d1")
    private val other = DeviceId("00000000-0000-7000-8000-0000000000d2")
    private val target = TextTarget.OfBlock(BlockId("00000000-0000-7000-8000-0000000000b1"))

    @Test
    fun aRemovedSpanIsSplitByATombstoneAndByIdsThatDoNotFollowEachOther() {
        val state = BlockText.seed("", 1)
        state.insert(device, 0, "abcd")
        // "XY" typed between b and c, then deleted: its tombstones sit between b and c.
        val typedInside = state.insert(device, 2, "XY")
        state.applyDelta(TextDelta(deletes = typedInside.inserts.map { TextDeleteRange(it.id.replica, it.id.clock, it.text.length) }))
        state.insert(other, 4, "e")
        val everything = (0 until state.length).map { index -> state.idAt(index) }.map { TextDeleteRange(it.replica, it.clock, 1) }
        val spans = state.removedSpans(everything)
        assertEquals(listOf("ab", "cd", "e"), spans.map { it.text })
        // Each span's characters end at its anchor with consecutive clocks.
        assertEquals(listOf(CharId(device, 1), CharId(device, 3), CharId(other, 0)), spans.map(RemovedSpan::anchor))
    }

    @Test
    fun aReplacementMovesOnlyTheIdsItCovers() {
        val replacement = TextReplacement(target, old = CharId(device, 10), new = CharId(other, 50), length = 3)
        assertEquals(
            listOf(TextDeleteRange(device, 8, 2), TextDeleteRange(other, 50, 3), TextDeleteRange(device, 13, 2)),
            replacement.applyTo(TextDeleteRange(device, 8, 7)),
        )
        assertEquals(listOf(TextDeleteRange(other, 51, 1)), replacement.applyTo(TextDeleteRange(device, 11, 1)))
        assertEquals(listOf(TextDeleteRange(device, 13, 4)), replacement.applyTo(TextDeleteRange(device, 13, 4)))
        assertEquals(listOf(TextDeleteRange(other, 10, 3)), replacement.applyTo(TextDeleteRange(other, 10, 3)))
    }

    @Test
    fun onlyUndoChangesOfTheSameTargetAreTranslated() {
        val replacement = TextReplacement(target, old = CharId(device, 0), new = CharId(other, 7), length = 2)
        val undoDeletes = Change.BlockTextDelta(target.blockId, TextDelta(seed = null, deletes = listOf(TextDeleteRange(device, 0, 2))))
        assertEquals(
            Change.BlockTextDelta(target.blockId, TextDelta(seed = null, deletes = listOf(TextDeleteRange(other, 7, 2)))),
            TextUndo.translated(undoDeletes, listOf(replacement)),
        )
        val elsewhere = Change.BlockTextDelta(BlockId("00000000-0000-7000-8000-0000000000b2"), undoDeletes.delta)
        assertSame(elsewhere, TextUndo.translated(elsewhere, listOf(replacement)))
        // A delta with a seed is someone's edit, never an undo step: it is left alone.
        val typed = Change.BlockTextDelta(target.blockId, TextDelta(seed = 1, deletes = listOf(TextDeleteRange(device, 0, 2))))
        assertSame(typed, TextUndo.translated(typed, listOf(replacement)))
    }
}
