package io.hiki.core.text

import io.hiki.core.model.DeviceId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** docs/rtc.md §2.4, "Clock allocation". */
class TextClocksTest {
    private val device = DeviceId("00000000-0000-7000-8000-0000000000a1")

    @Test
    fun twoReplicasOfOneStateTakeDisjointClocksFromTheDeviceCounter() {
        val clocks = DeviceTextClocks(device)
        val base = BlockText.seed("hello", 1)
        val first = base.copy()
        val second = base.copy()
        val firstInsert = first.insert(device, 5, "!!", clocks).inserts.single()
        val secondInsert = second.insert(device, 5, "?", clocks).inserts.single()
        assertNotEquals(firstInsert.id, secondInsert.id)
        assertEquals(firstInsert.id.clock + 2, secondInsert.id.clock)
        // Merged, nothing is skipped as a duplicate.
        first.applyDelta(TextDelta(1, inserts = listOf(secondInsert)))
        assertEquals(8, first.length)
    }

    @Test
    fun theCounterNeverGoesBelowTheStatesNextClockAndOtherReplicasUseTheState() {
        val clocks = DeviceTextClocks(device, initial = 3)
        val state = BlockText.seed("", 1)
        state.insert(device, 0, "0123456789") // per state: clocks 0..9
        val insert = state.insert(device, 10, "x", clocks).inserts.single()
        assertEquals(10, insert.id.clock, "at least the state's next clock")
        assertEquals(11, clocks.next)
        val other = DeviceId("00000000-0000-7000-8000-0000000000b2~diff")
        assertEquals(0, state.insert(other, 0, "d", clocks).inserts.single().id.clock, "another replica's clocks come from the state")
        assertEquals(11, clocks.next)
        clocks.advanceTo(5)
        assertEquals(11, clocks.next, "never backwards")
        clocks.advanceTo(40)
        assertTrue(state.insert(device, 0, "y", clocks).inserts.single().id.clock >= 40)
    }

    @Test
    fun diffsAndUndoReinsertsAllocateFromTheCounter() {
        val clocks = DeviceTextClocks(device, initial = 100)
        val state = BlockText.seed("abc", 1)
        val diff = state.diffToDelta("aXbYc", device, clocks = clocks)
        assertTrue(diff.inserts.all { it.id.clock >= 100 })
        val removed = ArrayList<RemovedSpan>()
        state.delete(0, 1, removed)
        val reinsert = state.undoDelete(removed, device, clocks)
        assertTrue(reinsert.inserts.single().id.clock >= 102)
    }
}
