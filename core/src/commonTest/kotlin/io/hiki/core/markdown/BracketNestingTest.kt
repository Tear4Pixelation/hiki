package io.hiki.core.markdown

import kotlin.test.Test
import kotlin.test.assertEquals

class BracketNestingTest {
    /** Strict brackets of three shapes (the code field's rule): the depth of each bracket in [text], -1 unmatched. */
    private fun depths(text: String): List<Int> {
        val marks = text.map { character -> BracketNesting.Mark(opening = character in "([{", group = "([{)]}".indexOf(character) % 3) }
        return BracketNesting.depths(marks).toList()
    }

    @Test
    fun nesting() {
        assertEquals(listOf(0, 1, 2, 2, 1, 0), depths("([{}])"))
        assertEquals(listOf(0, 0, 0, 1, 1, 0), depths("()({})"))
    }

    @Test
    fun unmatched() {
        assertEquals(listOf(-1, 1, 1), depths("(()"))
        assertEquals(listOf(0, 0, -1), depths("())"))
        // A mismatched closer stays unmatched and does not close anything.
        assertEquals(listOf(0, -1, 0), depths("(])"))
        assertEquals(listOf(-1, -1), depths("(]"))
    }

    @Test
    fun strongerClosesOverWeaker() {
        val brace = { opening: Boolean -> BracketNesting.Mark(opening, group = 0, strength = 2) }
        val plain = { opening: Boolean -> BracketNesting.Mark(opening, group = 1, strength = 0) }
        // { ( } : the brace closes over the stray (.
        assertEquals(listOf(0, -1, 0), BracketNesting.depths(listOf(brace(true), plain(true), brace(false))).toList())
        // ( { ) : the ) cannot close over the {.
        assertEquals(listOf(-1, -1, -1), BracketNesting.depths(listOf(plain(true), brace(true), plain(false))).toList())
    }
}
