package io.hiki.app.editor

import io.hiki.core.model.DeviceId
import io.hiki.core.text.BlockText
import kotlin.test.Test
import kotlin.test.assertEquals
import androidx.compose.ui.text.TextRange as FieldRange

/** Field patches for remote edits (docs/rtc.md §4.3): minimal replaces and selections mapped by character ids. */
class RemoteTextPatchTest {
    private val local = DeviceId("local")
    private val remote = DeviceId("remote")

    private fun apply(text: String, hunks: List<RemoteTextPatch.Hunk>): String {
        val builder = StringBuilder(text)
        for (hunk in hunks.asReversed()) builder.replace(hunk.start, hunk.end, hunk.text)
        return builder.toString()
    }

    @Test
    fun editsFarApartAreSeparateReplaces() {
        val shown = BlockText.seed("the quick brown fox", 3)
        val merged = shown.copy()
        merged.insert(remote, 0, ">> ")
        merged.delete(merged.text.indexOf("brown "), 6)
        merged.insert(remote, merged.length, "!")
        val hunks = RemoteTextPatch.hunks(shown, merged)
        assertEquals(listOf(RemoteTextPatch.Hunk(0, 0, ">> "), RemoteTextPatch.Hunk(10, 16, ""), RemoteTextPatch.Hunk(19, 19, "!")), hunks)
        assertEquals(merged.text, apply(shown.text, hunks))
    }

    @Test
    fun equalTextOfOtherCharactersIsStillPatchedCorrectly() {
        val shown = BlockText.seed("aa", 1)
        val merged = shown.copy()
        merged.delete(1, 1)
        merged.insert(remote, 0, "a")
        assertEquals("aa", merged.text)
        assertEquals(emptyList(), RemoteTextPatch.hunks(shown, merged), "same text: nothing to replace")
        val mixed = shown.copy()
        mixed.insert(local, 1, "b")
        mixed.delete(0, 1)
        assertEquals(mixed.text, apply(shown.text, RemoteTextPatch.hunks(shown, mixed)))
    }

    @Test
    fun aCaretSticksToTheCharacterBeforeIt() {
        val shown = BlockText.seed("abcd", 1)
        val merged = shown.copy()
        merged.insert(remote, 2, "XY")
        assertEquals(FieldRange(2), RemoteTextPatch.mapSelection(shown, merged, FieldRange(2)))
        assertEquals(FieldRange(0), RemoteTextPatch.mapSelection(shown, merged, FieldRange(0)))
        assertEquals(FieldRange(6), RemoteTextPatch.mapSelection(shown, merged, FieldRange(4)))
        assertEquals(FieldRange(5, 1), RemoteTextPatch.mapSelection(shown, merged, FieldRange(3, 1)), "\"bc\" backwards, split by the insert")
    }

    @Test
    fun aSelectionKeepsItsCharactersAndDirection() {
        val shown = BlockText.seed("hello world", 1)
        val merged = shown.copy()
        merged.insert(remote, 6, "big ")
        // "world" selected backwards: text inserted right at its start stays outside it.
        assertEquals(FieldRange(15, 10), RemoteTextPatch.mapSelection(shown, merged, FieldRange(11, 6)))
        val deleted = shown.copy()
        deleted.delete(4, 4)
        assertEquals(FieldRange(4, 4), RemoteTextPatch.mapSelection(shown, deleted, FieldRange(5, 7)), "a deleted selection collapses")
    }
}
