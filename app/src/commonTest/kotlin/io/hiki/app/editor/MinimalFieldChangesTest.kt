package io.hiki.app.editor

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The platform's whole-text replaces (web keystrokes, desktop input-method events) narrowed to the real change
 * (docs/rtc.md §4.3, "Platform input"). Common code: the same narrowing runs on every platform.
 */
class MinimalFieldChangesTest {
    private fun wholeReplace(before: String, after: String) = RemoteTextPatch.Hunk(0, before.length, after)

    @Test
    fun aKeystrokeReportedAsAWholeReplaceBecomesTheTypedCharacter() {
        val before = "Ben writes the first line."
        val after = "$before[B"
        assertEquals(RemoteTextPatch.Hunk(before.length, before.length, "[B"), MinimalFieldChanges.narrow(before, wholeReplace(before, after), after.length))
    }

    @Test
    fun typingInTheMiddleAndAtTheStart() {
        assertEquals(RemoteTextPatch.Hunk(3, 3, "X"), MinimalFieldChanges.narrow("abcdef", wholeReplace("abcdef", "abcXdef"), 4))
        assertEquals(RemoteTextPatch.Hunk(0, 0, "XY"), MinimalFieldChanges.narrow("abc", wholeReplace("abc", "XYabc"), 2))
    }

    @Test
    fun backspaceAndSelectionReplace() {
        assertEquals(RemoteTextPatch.Hunk(2, 3, ""), MinimalFieldChanges.narrow("abcd", wholeReplace("abcd", "abd"), 2))
        assertEquals(RemoteTextPatch.Hunk(1, 4, "Z"), MinimalFieldChanges.narrow("abcde", wholeReplace("abcde", "aZe"), 2))
    }

    @Test
    fun betweenEqualNeighboursTheCaretTellsWhere() {
        // "aa" → "aaa": the user typed at offset 0, 1 or 2; the caret after the edit says which.
        for (typedAt in 0..2) {
            val narrowed = MinimalFieldChanges.narrow("aa", wholeReplace("aa", "aaa"), typedAt + 1)
            assertEquals(RemoteTextPatch.Hunk(typedAt, typedAt, "a"), narrowed, "typed at $typedAt")
        }
        // "aaa" → "aa" by Backspace with the caret after the second "a": the caret ends at 1.
        assertEquals(RemoteTextPatch.Hunk(1, 2, ""), MinimalFieldChanges.narrow("aaa", wholeReplace("aaa", "aa"), 1))
        // Without a caret the earliest-kept-prefix rule applies (the run goes as far right as it can).
        assertEquals(RemoteTextPatch.Hunk(2, 2, "a"), MinimalFieldChanges.narrow("aa", wholeReplace("aa", "aaa"), null))
    }

    @Test
    fun aHunkThatIsAlreadyMinimalStaysAsItIs() {
        val hunk = RemoteTextPatch.Hunk(3, 3, "X")
        assertEquals(hunk, MinimalFieldChanges.narrow("abcdef", hunk, 4))
        val inside = RemoteTextPatch.Hunk(2, 4, "QQ")
        assertEquals(inside, MinimalFieldChanges.narrow("abcdef", inside, null))
    }

    @Test
    fun aChangeInsideTheTextIsNarrowedWithinItsOwnRange() {
        // A reported change over "bcd" of "abcde" that only turned "c" into "X".
        assertEquals(RemoteTextPatch.Hunk(2, 3, "X"), MinimalFieldChanges.narrow("abcde", RemoteTextPatch.Hunk(1, 4, "bXd"), null))
    }
}
