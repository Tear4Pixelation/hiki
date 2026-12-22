package io.hiki.app.editor

import io.hiki.core.markdown.TextRange
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class WordSelectionTest {
    private fun word(text: String, offset: Int): String? = wordRangeAt(text, offset)?.let { text.substring(it.start, it.end) }

    @Test
    fun theWordRightOfTheCaretElseTheOneEndingThere() {
        assertEquals("next", word("word next", 5))
        assertEquals("word", word("word next", 4))
        assertEquals("word", word("word next", 0))
        assertEquals("next", word("word next", 9))
    }

    @Test
    fun markdownMarksAreNotPartOfTheWord() {
        // The raw offset the first click hit in the formatted layout, e.g. inside "bold".
        assertEquals("bold", word("say **bold** now", 7))
        assertEquals(TextRange(6, 10), wordRangeAt("say **bold** now", 6))
        assertEquals("it", word("_it_", 1))
        assertEquals("code", word("`code`", 3))
    }

    @Test
    fun joinersInsideWords() {
        assertEquals("snake_case", word("a snake_case b", 4))
        assertEquals("don't", word("I don't", 3))
    }

    @Test
    fun nothingBetweenNonWordCharacters() {
        assertNull(wordRangeAt("a  b", 2))
        assertNull(wordRangeAt("", 0))
        assertNull(wordRangeAt("**", 1))
    }
}
