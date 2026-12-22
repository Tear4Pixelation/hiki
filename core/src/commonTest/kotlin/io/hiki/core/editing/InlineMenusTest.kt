package io.hiki.core.editing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InlineMenusTest {
    private fun slashAt(start: Int) = InlineTrigger(InlineMenuKind.Slash, start)

    private fun pageLinkAt(start: Int) = InlineTrigger(InlineMenuKind.PageLink, start)

    // region Opening

    @Test
    fun slashAtTheStartOrAfterWhitespaceOpensTheSlashMenu() {
        assertEquals(slashAt(0), InlineMenus.openedBy("", "/", 1))
        assertEquals(slashAt(6), InlineMenus.openedBy("hello ", "hello /", 7))
        assertEquals(slashAt(2), InlineMenus.openedBy("a\n", "a\n/", 3))
    }

    @Test
    fun slashAfterABlockMarkerOpensTheSlashMenu() {
        assertEquals(slashAt(2), InlineMenus.openedBy("- ", "- /", 3))
        assertEquals(slashAt(2), InlineMenus.openedBy("# ", "# /", 3))
        assertEquals(slashAt(6), InlineMenus.openedBy("- [ ] ", "- [ ] /", 7))
    }

    @Test
    fun slashInsideAWordOpensNothing() {
        assertNull(InlineMenus.openedBy("and", "and/", 4))
        assertNull(InlineMenus.openedBy("http:", "http:/", 6))
    }

    @Test
    fun slashInACodeBlockOrDividerOpensNothing() {
        assertNull(InlineMenus.openedBy("```\n\n```", "```\n/\n```", 5))
        assertNull(InlineMenus.openedBy("```kotlin", "```kotlin /", 11))
    }

    @Test
    fun slashTypedInTheMiddleOfTheTextOpensTheMenu() {
        assertEquals(slashAt(3), InlineMenus.openedBy("ab cd", "ab /cd", 4))
    }

    @Test
    fun keysBatchedIntoOneChangeStillOpenTheMenu() {
        assertEquals(slashAt(0), InlineMenus.openedBy("", "/he", 3))
        assertEquals(pageLinkAt(4), InlineMenus.openedBy("see ", "see [[Ro", 8))
    }

    @Test
    fun backspaceOrReplacementOpensNothing() {
        assertNull(InlineMenus.openedBy("/x", "/", 1), "a deletion is not typing")
        assertNull(InlineMenus.openedBy("abc", "a/c", 2), "replacing a selection is not a pure insertion")
        assertNull(InlineMenus.openedBy("", "/", 0), "the insertion must end at the caret")
    }

    @Test
    fun secondOpeningBracketOpensThePagePicker() {
        assertNull(InlineMenus.openedBy("see ", "see [", 5))
        assertEquals(pageLinkAt(4), InlineMenus.openedBy("see [", "see [[", 6))
        assertEquals(pageLinkAt(0), InlineMenus.openedBy("[", "[[", 2))
        assertEquals(pageLinkAt(2), InlineMenus.openedBy("ab", "ab[[", 4), "also inside a word")
    }

    @Test
    fun aBracketTypedInFrontOfAnotherOpensNothing() {
        // The caret is between the brackets, before the trigger's end: there is no query to track.
        assertNull(InlineMenus.openedBy("[x", "[[x", 1))
    }

    @Test
    fun pagePickerDoesNotOpenInACodeBlock() {
        assertNull(InlineMenus.openedBy("```\n[\n```", "```\n[[\n```", 6))
    }

    // endregion

    // region Tracking the query

    @Test
    fun slashQueryIsTheTextUpToTheCaret() {
        assertEquals("", InlineMenus.query(slashAt(0), "/", 1))
        assertEquals("head", InlineMenus.query(slashAt(6), "hello /head", 11))
        assertEquals("he", InlineMenus.query(slashAt(6), "hello /head", 9))
    }

    @Test
    fun backspacingPastTheSlashClosesTheMenu() {
        assertNull(InlineMenus.query(slashAt(6), "hello ", 6))
        assertNull(InlineMenus.query(slashAt(6), "hello x", 7), "the slash was replaced")
    }

    @Test
    fun aLineBreakOrAVeryLongQueryClosesTheMenu() {
        assertNull(InlineMenus.query(slashAt(0), "/a\nb", 4))
        val long = "/" + "x".repeat(InlineMenus.MAX_QUERY_LENGTH + 1)
        assertNull(InlineMenus.query(slashAt(0), long, long.length))
    }

    @Test
    fun pageLinkQueryAndClosingBrackets() {
        assertEquals("", InlineMenus.query(pageLinkAt(4), "see [[", 6))
        assertEquals("Road map", InlineMenus.query(pageLinkAt(4), "see [[Road map", 14))
        assertEquals("Road]", InlineMenus.query(pageLinkAt(0), "[[Road]", 7))
        assertNull(InlineMenus.query(pageLinkAt(0), "[[Road]]", 8), "typing ]] closes the picker")
        assertNull(InlineMenus.query(pageLinkAt(0), "[Road", 5), "Backspace removed a bracket")
        assertNull(InlineMenus.query(pageLinkAt(0), "[[", 1), "the caret moved into the trigger")
    }

    // endregion

    // region Slash menu filter

    @Test
    fun emptyQueryListsEveryCommandInMenuOrder() {
        assertEquals(SlashCommand.entries, SlashMenu.filter(""))
    }

    @Test
    fun labelPrefixesComeFirst() {
        assertEquals(listOf(SlashCommand.Heading1, SlashCommand.Heading2, SlashCommand.Heading3), SlashMenu.filter("head"))
        assertEquals(SlashCommand.Heading1, SlashMenu.filter("Heading 1").first())
        assertEquals(SlashCommand.Heading1, SlashMenu.filter("heading1").first())
    }

    @Test
    fun aliasesMatch() {
        assertEquals(SlashCommand.Heading2, SlashMenu.filter("h2").first())
        assertEquals(SlashCommand.Checkbox, SlashMenu.filter("todo").single())
        assertEquals(SlashCommand.Divider, SlashMenu.filter("---").single())
        assertEquals(SlashCommand.LinkToPage, SlashMenu.filter("[[").single())
        assertEquals(SlashCommand.MathBlock, SlashMenu.filter("$$").single())
        assertEquals(SlashCommand.MathBlock, SlashMenu.filter("latex").first())
    }

    @Test
    fun wordPrefixesAndFuzzyLettersMatch() {
        assertEquals(listOf(SlashCommand.BulletedList, SlashCommand.NumberedList), SlashMenu.filter("list").take(2))
        assertTrue(SlashCommand.Heading1 in SlashMenu.filter("hdg1"))
        assertEquals(SlashCommand.Page, SlashMenu.filter("page").first(), "the exact label beats “Link to page”")
        assertTrue(SlashCommand.LinkToPage in SlashMenu.filter("page"))
    }

    @Test
    fun groupWithTheBestMatchComesFirst() {
        // "to" is a word of "Link to page" (Insert; Divider joins it through "separator") and only an alias prefix of
        // Checkbox ("todo", Lists); "Math block" holds its letters in order (Basic blocks, last).
        assertEquals(listOf(SlashCommand.LinkToPage, SlashCommand.Divider, SlashCommand.Checkbox, SlashCommand.MathBlock), SlashMenu.filter("to"))
    }

    @Test
    fun oneLetterMatchesOnlyPrefixes() {
        assertEquals(
            listOf(SlashCommand.Heading1, SlashCommand.Heading2, SlashCommand.Heading3, SlashCommand.Divider),
            SlashMenu.filter("h"),
        )
    }

    @Test
    fun noMatchGivesNothing() {
        assertTrue(SlashMenu.filter("zzz").isEmpty())
    }

    @Test
    fun spaceAfterNoMatchOrRightAfterTheSlashCloses() {
        assertTrue(SlashMenu.closesOn(" "))
        assertTrue(SlashMenu.closesOn("usr/bin "))
        assertFalse(SlashMenu.closesOn("heading "), "a space inside a matching query keeps the menu")
        assertFalse(SlashMenu.closesOn("zzz"), "no match without a space: the menu shows “No results”")
        assertFalse(SlashMenu.closesOn(""))
    }

    // endregion
}
