package io.hiki.app.editor

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/** docs/rtc.md §2.3, "Surrogates": the editor writes whole code points. */
class CodePointHunksTest {
    @Test
    fun hunksOutsidePairsStayAsTheyAre() {
        val hunks = listOf(RemoteTextPatch.Hunk(0, 1, "x"), RemoteTextPatch.Hunk(3, 3, "😀"))
        assertSame(hunks, CodePointHunks.of("a😀b", hunks))
    }

    @Test
    fun aChangeOfTheLowHalfBecomesAChangeOfTheWholeEmoji() {
        // "a😀b" → "a😃b" as a code-unit change: only the low half replaced.
        assertEquals(listOf(RemoteTextPatch.Hunk(1, 3, "😃")), CodePointHunks.of("a😀b", listOf(RemoteTextPatch.Hunk(2, 3, "\uDE03"))))
    }

    @Test
    fun severalHunksTouchingPairsBecomeOneOverWholeCodePoints() {
        val original = "😀x😀"
        val hunks = listOf(RemoteTextPatch.Hunk(1, 1, "\uDE03\uD83D"), RemoteTextPatch.Hunk(4, 5, "\uDE04"))
        val result = "😃😀x😄"
        assertEquals(listOf(RemoteTextPatch.Hunk(0, 5, result)), CodePointHunks.of(original, hunks))
    }
}
