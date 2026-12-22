package io.hiki.core.text

import io.hiki.core.model.DeviceId
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A typing batch (the editor's keystrokes between two writes, R5.0 coalescing) integrates on every other replica as the
 * typist saw it (R5.4 browser finding 3: the second insert of a batch was anchored one character too early).
 */
class BatchedTypingTest {
    private val typist = DeviceId("0195a1a1-0000-7000-8000-00000000a11c")

    private fun typedOneByOne(start: BlockText, text: String, afterVisible: Boolean): TextDelta {
        val clocks = DeviceTextClocks(typist, 383)
        var batch = TextDelta(start.seedVersion)
        for (character in text) batch += start.insert(typist, start.length, character.toString(), clocks, afterVisible)
        return batch
    }

    private fun check(before: BlockText, afterVisible: Boolean) {
        val typist = before.copy()
        val other = before.copy()
        val batch = typedOneByOne(typist, "x jumps", afterVisible)
        assertEquals(before.text + "x jumps", typist.text)
        for (form in listOf(batch, batch.coalesced())) {
            val replica = other.copy()
            assertEquals(TextDeltaResult.Applied(true), replica.applyDelta(form))
            assertEquals(typist.text, replica.text, "afterVisible=$afterVisible coalesced=${form !== batch}: $form")
        }
    }

    @Test
    fun aBatchAtTheEndOfAPlainBlockIntegratesAsTyped() {
        for (afterVisible in listOf(false, true)) check(BlockText.seed("the ", 2), afterVisible)
    }

    @Test
    fun aBatchAtTheEndBeforeTrailingTombstonesIntegratesAsTyped() {
        for (afterVisible in listOf(false, true)) {
            val state = BlockText.seed("the quick", 2)
            state.delete(4, 5) // "the " + tombstones
            check(state, afterVisible)
        }
    }

    @Test
    fun aBatchAfterSomeoneElsesTrailingTypingIntegratesAsTyped() {
        for (afterVisible in listOf(false, true)) {
            val state = BlockText.seed("the ", 2)
            val other = DeviceId("0195b0b0-0000-7000-8000-000000000b0b")
            state.insert(other, 4, "end", DeviceTextClocks(other, 10))
            state.delete(4, 3)
            check(state, afterVisible)
        }
    }
}
