package io.hiki.core.search

import io.hiki.core.markdown.InlineParser
import io.hiki.core.markdown.TextRange
import io.hiki.core.model.PageId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TextSearchTest {
    @Test
    fun matchingIgnoresCaseIncludingNonAsciiLetters() {
        assertTrue(TextSearch.contains("Operations and Sync", "sync"))
        assertTrue(TextSearch.contains("GRÜNE Wiese", "grüne"))
        assertFalse(TextSearch.contains("Operations", "sync"))
        assertFalse(TextSearch.contains("anything", ""))
        assertEquals(-1, TextSearch.firstMatch("anything", ""))
        assertEquals(15, TextSearch.firstMatch("Operations and sync", "SYNC"))
    }

    @Test
    fun queriesAreTrimmed() {
        assertEquals("sync", TextSearch.normalizeQuery("  sync \t"))
        assertEquals("", TextSearch.normalizeQuery("   "))
    }

    @Test
    fun matchRangesAreEveryNonOverlappingOccurrence() {
        assertEquals(listOf(TextRange(0, 4), TextRange(10, 14)), TextSearch.matchRanges("Sync a re-SYNC", "sync"))
        assertEquals(listOf(TextRange(0, 2), TextRange(2, 4)), TextSearch.matchRanges("aaaaa", "aa"))
        assertEquals(emptyList(), TextSearch.matchRanges("text", ""))
        assertEquals(emptyList(), TextSearch.matchRanges("ab", "abc"))
    }

    @Test
    fun likePatternEscapesWildcardsAndWidensNonAscii() {
        assertEquals("%sync%", TextSearch.likePattern("sync"))
        assertEquals("""%100\%\_a\\b%""", TextSearch.likePattern("""100%_a\b"""))
        assertEquals("%gr_n%", TextSearch.likePattern("grün"))
        // An emoji is one code point (two chars): one `_`.
        assertEquals("%a_b%", TextSearch.likePattern("a😀b"))
    }

    @Test
    fun searchableTextHidesMarkupAndLinkTargets() {
        val linkTarget = PageId.generate()
        val raw = "# Plan **bold** and " + InlineParser.pageLink("Trek", linkTarget)
        val searchable = TextSearch.searchableBlockText(raw)
        assertEquals("Plan bold and Trek", searchable)
        assertFalse(TextSearch.contains(searchable, "hiki:page"))
        assertFalse(TextSearch.contains(searchable, linkTarget.value.take(8)))
        assertTrue(TextSearch.contains(searchable, "BOLD AND"))
    }
}
