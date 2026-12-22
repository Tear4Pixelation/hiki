package io.hiki.core.text

import io.hiki.core.model.DeviceId
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** [TextDiff] aligns hunks to code points (rtc.md §2.4, R1 note: Myers' middle could split a surrogate pair). */
class TextDiffTest {
    private val symbols = listOf("a", "b", "c", " ", "😀", "😁", "👍", "é", "🇩🇪")

    private fun randomText(random: Random, maxSymbols: Int): String =
        buildString { repeat(random.nextInt(maxSymbols + 1)) { append(symbols[random.nextInt(symbols.size)]) } }

    private fun splitsPair(text: String, offset: Int): Boolean =
        offset in 1 until text.length && text[offset - 1].isHighSurrogate() && text[offset].isLowSurrogate()

    private fun isWhole(text: String): Boolean =
        text.isEmpty() || (!text.first().isLowSurrogate() && !text.last().isHighSurrogate())

    @Test
    fun emojiAtTheSameSpotKeepsPairsWhole() {
        // Same high surrogate, different low ones: the case a code-unit Myers splits.
        val hunks = TextDiff.hunks("x😀y😀z", "x😁y😁z")
        for (hunk in hunks) {
            assertFalse(splitsPair("x😀y😀z", hunk.start))
            assertFalse(splitsPair("x😀y😀z", hunk.start + hunk.deleteLength))
            assertTrue(isWhole(hunk.insertText), "insert '${hunk.insertText}' is whole code points")
        }
        assertEquals("x😁y😁z", applyHunks("x😀y😀z", hunks))
    }

    @Test
    fun fuzzWithEmojiNeverSplitsASurrogatePair() {
        val random = Random(20261124)
        repeat(3_000) {
            val oldText = randomText(random, 24)
            val newText = randomText(random, 24)
            val hunks = TextDiff.hunks(oldText, newText)
            for (hunk in hunks) {
                assertFalse(splitsPair(oldText, hunk.start), "start of $oldText → $newText")
                assertFalse(splitsPair(oldText, hunk.start + hunk.deleteLength), "end of $oldText → $newText")
                assertTrue(isWhole(hunk.insertText), "insert of $oldText → $newText")
            }
            assertEquals(newText, applyHunks(oldText, hunks), "$oldText → $newText")
            assertEquals(hunks.map { Triple(it.start, it.deleteLength, it.insertText) }, TextDiff.hunks(oldText, newText).map { Triple(it.start, it.deleteLength, it.insertText) })
        }
    }

    @Test
    fun diffToDeltaWithEmojiInsertsWholeCodePoints() {
        val random = Random(7)
        val device = DeviceId("01a1fd5d-3e2d-705d-9c36-43ec44aa57ce")
        repeat(500) {
            val state = BlockText.seed(randomText(random, 16), 3)
            val target = randomText(random, 16)
            val delta = state.diffToDelta(target, device)
            assertEquals(target, state.text)
            for (insert in delta.inserts) assertTrue(isWhole(insert.text), "insert '${insert.text}'")
        }
    }

    private fun applyHunks(oldText: String, hunks: List<TextDiff.Hunk>): String {
        val result = StringBuilder()
        var cursor = 0
        for (hunk in hunks) {
            result.append(oldText, cursor, hunk.start)
            result.append(hunk.insertText)
            cursor = hunk.start + hunk.deleteLength
        }
        result.append(oldText, cursor, oldText.length)
        return result.toString()
    }
}
