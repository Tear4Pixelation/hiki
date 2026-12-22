package io.hiki.core.lang

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Auto-indent while typing (ui-code-field.md "Multi-line editing"); `|` marks the caret. */
class AutoIndentTest {
    private val autoIndent = AutoIndent()

    /** Types [typed] at `|` in [before] and returns the text with the caret as `|`. */
    private fun type(before: String, typed: Char): String {
        val caret = before.indexOf('|')
        val text = before.removeRange(caret, caret + 1).let { it.substring(0, caret) + typed + it.substring(caret) }
        val edit = if (typed == '\n') autoIndent.afterLineBreak(text, caret) else autoIndent.afterTyped(text, caret)
        val (result, newCaret) = if (edit == null) text to caret + 1 else text.replaceRange(edit.start, edit.end, edit.replacement) to edit.caret
        return result.substring(0, newCaret) + "|" + result.substring(newCaret)
    }

    @Test
    fun aLineBreakKeepsTheIndentAndIndentsAfterAnOpenBracket() {
        assertEquals("pages(Book)\n|", type("pages(Book)|", '\n'))
        assertEquals("    .where(it.a)\n    |", type("    .where(it.a)|", '\n'))
        assertEquals("pages(Book).where(\n    |", type("pages(Book).where(|", '\n'))
        assertEquals("if (x) {\n    |", type("if (x) {|", '\n'))
    }

    @Test
    fun aLineBreakBetweenBracketsPutsTheCloserOnItsOwnLine() {
        assertEquals("pages(Book).where(\n    |\n)", type("pages(Book).where(|)", '\n'))
        assertEquals("  .sort(\n      |\n  )", type("  .sort(|)", '\n'))
        assertEquals("where(\n    it.a\n|)", type("where(\n    it.a|)", '\n'))
    }

    @Test
    fun aLineBreakMovesTheRestOfTheLineToTheIndent() {
        assertEquals("val a = {\n    |b", type("val a = {| b", '\n'))
    }

    @Test
    fun aDotFirstOnALineIndentsAChainedCall() {
        assertEquals("pages(Book)\n    .|", type("pages(Book)\n|", '.'))
        assertEquals("pages(Book)\n    .where(x)\n    .|", type("pages(Book)\n    .where(x)\n|", '.'))
        assertEquals("pages(Book)\n\n    .|", type("pages(Book)\n\n|", '.'), "blank lines are skipped")
        assertNull(autoIndent.afterTyped("a.b", 1), "a dot inside a line")
        assertNull(autoIndent.afterTyped(".", 0), "nothing above")
    }

    @Test
    fun aCloserFirstOnALineGoesBackToItsOpenersIndent() {
        assertEquals("  .where(\n      it.a\n  )|", type("  .where(\n      it.a\n      |", ')'))
        assertEquals("if (x) {\n    1\n}|", type("if (x) {\n    1\n    |", '}'))
        assertNull(autoIndent.afterTyped("a(\n    ]", 7), "no matching opener")
    }

    /** Backspace at `|` in [before], with [AutoIndent.backspace] or an ordinary one-character delete. */
    private fun backspace(before: String): String {
        val caret = before.indexOf('|')
        val text = before.removeRange(caret, caret + 1)
        val edit = autoIndent.backspace(text, caret) ?: TextEdit(caret - 1, caret, "", caret - 1)
        val result = text.replaceRange(edit.start, edit.end, edit.replacement)
        return result.substring(0, edit.caret) + "|" + result.substring(edit.caret)
    }

    @Test
    fun backspaceInTheIndentJoinsTheLineOntoTheOneAbove() {
        assertEquals("pages(Book)\n    .where(it.done)|", backspace("pages(Book)\n    .where(it.done)\n    |"))
        assertEquals("pages(Book)|.where(it.done)", backspace("pages(Book)\n    |.where(it.done)"))
        assertEquals("|x", backspace("  |x"), "the first line: only the indent")
        assertEquals("a\n   |b", backspace("a\n   .|b"), "not in the indent: one character")
        assertEquals("a|  .b", backspace("a\n  |  .b"), "inside the indent: the spaces right of the caret stay")
        assertNull(autoIndent.backspace("a\nb", 2), "at the line start: an ordinary Backspace joins already")
    }

    @Test
    fun textQuotedNamesAndCommentsHoldNoBrackets() {
        assertEquals("\"(\" + it.`a(`\n|", type("\"(\" + it.`a(`|", '\n'))
        assertEquals("x // (\n|", type("x // (|", '\n'))
    }
}
