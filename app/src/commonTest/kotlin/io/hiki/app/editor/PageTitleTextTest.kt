package io.hiki.app.editor

import kotlin.test.Test
import kotlin.test.assertEquals

class PageTitleTextTest {
    @Test
    fun untitledIsTheEmptyField() {
        assertEquals("", PageTitleText.displayed("Untitled"))
        assertEquals("Design", PageTitleText.displayed("Design"))
        assertEquals("Untitled", PageTitleText.stored(""))
        assertEquals("Untitled", PageTitleText.stored("   "))
        assertEquals("Design", PageTitleText.stored(" Design "))
    }

    @Test
    fun pastedLineBreaksBecomeSpacesAndControlCharactersGo() {
        assertEquals("one two three", PageTitleText.clean("one\ntwo\r\nthree"))
        assertEquals("a b", PageTitleText.clean("a\tb"))
        assertEquals("ab", PageTitleText.clean("a\u0007b"))
        assertEquals("plain", PageTitleText.clean("plain"))
    }

    @Test
    fun anEditKeepsTheCaretAfterWhatWasInserted() {
        // "Hello |world" after pasting "big\nnew " at the caret.
        assertEquals("Hello big new world" to 14, PageTitleText.afterEdit("Hello big\nnew world", caret = 14))
    }

    @Test
    fun anEditOverTheLimitLosesTheEndOfWhatWasInserted() {
        val existing = "a".repeat(PageTitleText.MAX_LENGTH - 2)
        val (text, caret) = PageTitleText.afterEdit(existing.substring(0, 10) + "XYZW" + existing.substring(10), caret = 14)
        assertEquals(PageTitleText.MAX_LENGTH, text.length)
        assertEquals(existing.substring(0, 10) + "XY" + existing.substring(10), text)
        assertEquals(12, caret)
    }
}
