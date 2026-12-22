package io.hiki.app.editor.select

import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BlockSelectStateTest {
    private val ids = MutableList(6) { index -> BlockId("0193a000-0000-7000-8000-00000000000$index") }

    private fun state(
        purpose: SelectPurpose = SelectPurpose.Free,
        unitOf: (Int) -> IntRange = { it..it },
        topLevelOf: (Int) -> IntRange = { it..it },
    ) = BlockSelectState(PageId.generate(), purpose, order = { ids.toList() }, unitOf = unitOf, topLevelOf = topLevelOf)

    @Test
    fun freeClicksToggleAndShiftClickExtendsFromTheAnchor() {
        val select = state()
        select.toggle(ids[1])
        select.toggle(ids[3])
        assertEquals(listOf(ids[1], ids[3]), select.orderedSelection)
        assertFalse(select.isContiguous)
        select.toggle(ids[3])
        assertEquals(listOf(ids[1]), select.orderedSelection)
        // The anchor is the last toggled block (3, though now off): Shift+click selects 3..4.
        select.extendTo(ids[4])
        assertEquals(listOf(ids[1], ids[3], ids[4]), select.orderedSelection)
        select.toggle(ids[1])
        select.toggle(ids[1])
        select.extendTo(ids[4])
        assertEquals(ids.subList(1, 5), select.orderedSelection)
        assertTrue(select.isContiguous)
        assertEquals(4, select.count)
    }

    @Test
    fun aContainerSelectsWithItsBodyAndCountsOnce() {
        // Block 1 is a callout header with blocks 2 and 3 as its body.
        val select = state(unitOf = { index -> if (index == 1) 1..3 else index..index })
        select.toggle(ids[1])
        assertEquals(ids.subList(1, 4), select.orderedSelection)
        assertEquals(1, select.count)
        select.toggle(ids[4])
        assertEquals(2, select.count)
        select.toggle(ids[1])
        assertEquals(listOf(ids[4]), select.orderedSelection)
    }

    @Test
    fun aDeletedBlockDropsOutAndAnInsertedOneIsNotPickedInFreeMode() {
        val select = state()
        select.selectOnly(listOf(ids[1], ids[2]))
        ids.removeAt(2)
        assertEquals(listOf(ids[1]), select.orderedSelection)
        val inserted = BlockId("0193a000-0000-7000-8000-0000000000aa")
        ids.add(2, inserted)
        assertFalse(select.isSelected(inserted))
    }

    @Test
    fun rangeRunsBetweenTheEndsWithoutGapsAndLocksTheMiddle() {
        val select = state(SelectPurpose.Range(allowWholePage = true))
        select.toggle(ids[1])
        assertEquals(listOf(ids[1]), select.orderedSelection)
        select.toggle(ids[4])
        assertEquals(ids.subList(1, 5), select.orderedSelection)
        assertTrue(select.isLocked(ids[2]))
        assertFalse(select.isLocked(ids[1]))
        // A click inside the range shrinks it to end there.
        select.toggle(ids[2])
        assertEquals(ids.subList(1, 3), select.orderedSelection)
        // A block inserted between the ends is inside (a range is bounds, select-blocks.md §5).
        val inserted = BlockId("0193a000-0000-7000-8000-0000000000bb")
        ids.add(2, inserted)
        assertTrue(select.isSelected(inserted))
    }

    @Test
    fun rangeSnapsToWholeTopLevelContainers() {
        val select = state(SelectPurpose.Range(allowWholePage = false), topLevelOf = { index -> if (index in 2..4) 2..4 else index..index })
        select.toggle(ids[0])
        select.toggle(ids[3])
        assertEquals(ids.subList(0, 5), select.orderedSelection)
    }

    @Test
    fun wholePageAndSelectAll() {
        val select = state(SelectPurpose.Range(allowWholePage = true))
        select.wholePage = true
        assertEquals(ids, select.orderedSelection)
        val free = state()
        free.selectAll()
        assertEquals(ids, free.orderedSelection)
        free.selectAll()
        assertTrue(free.orderedSelection.isEmpty())
    }

    @Test
    fun keyboardMovesTheFocusAndShiftArrowsExtend() {
        val select = state()
        select.toggle(ids[2])
        select.moveFocus(up = false)
        assertEquals(ids[3], select.focused)
        select.toggleFocused()
        assertEquals(listOf(ids[2], ids[3]), select.orderedSelection)
        val ranged = state()
        ranged.toggle(ids[2])
        ranged.extendFocus(up = false)
        ranged.extendFocus(up = false)
        assertEquals(ids.subList(2, 5), ranged.orderedSelection)
        ranged.extendFocus(up = true)
        assertEquals(ids.subList(2, 4), ranged.orderedSelection)
    }

    @Test
    fun countText() {
        assertEquals("1 block", blocksText(1))
        assertEquals("3 blocks", blocksText(3))
    }
}
