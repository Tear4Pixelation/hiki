package io.hiki.core.search

import io.hiki.core.markdown.TextRange
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Word matching and ranking (ui-search-filters.md, "Words and paths"). */
class WordMatcherTest {
    private fun query(text: String): SearchQuery = SearchQueries.parse(text)

    @Test
    fun wordsMayBeInParentsButOneMustBeInTheTitle() {
        val life = WordMatcher.matchTitle("Life", listOf("Superman"), query("Super Life"))
        assertNotNull(life)
        assertEquals(listOf(TextRange(0, 4)), life.labelRanges)
        assertEquals(listOf(listOf(TextRange(0, 5))), life.parentRanges, "the parent shows why the page is listed")
        // "Projects" alone does not list every subpage of Projects.
        assertNull(WordMatcher.matchTitle("Hiki", listOf("Projects"), query("Projects")))
        assertNotNull(WordMatcher.matchTitle("Projects", emptyList(), query("Projects")))
        // Every word somewhere.
        assertNull(WordMatcher.matchTitle("Life", listOf("Superman"), query("Super Life Batman")))
        assertNull(WordMatcher.matchTitle("Anything", emptyList(), SearchQuery.Empty))
    }

    @Test
    fun pathsPinParentsInOrder() {
        val match = WordMatcher.matchTitle("Life", listOf("Superman"), query("Superman/Life"))
        assertNotNull(match)
        assertEquals(listOf(listOf(TextRange(0, 8))), match.parentRanges)
        // Not necessarily adjacent, but in order from the top.
        val deep = listOf("Comics", "Superman", "Stories")
        val skipping = assertNotNull(WordMatcher.matchTitle("My Life", deep, query("comics/stories/life")))
        assertEquals(listOf(listOf(TextRange(0, 6)), emptyList(), listOf(TextRange(0, 7))), skipping.parentRanges)
        assertNull(WordMatcher.matchTitle("My Life", deep, query("stories/comics/life")))
        // The last segment's words are all in the title, not in a parent.
        assertNull(WordMatcher.matchTitle("Life", listOf("Superman"), query("Superman/man Life")))
        assertNull(WordMatcher.matchTitle("Superman", emptyList(), query("Superman/Life")))
        // A segment's words all in one parent.
        assertNull(WordMatcher.matchTitle("Life", listOf("Super", "Man"), query("Super Man/Life")))
    }

    @Test
    fun phrasesKeepWordsTogether() {
        assertNotNull(WordMatcher.matchTitle("Bold text here", emptyList(), query("text bold")))
        assertNull(WordMatcher.matchTitle("Bold and text", emptyList(), query("\"bold text\"")))
        val match = assertNotNull(WordMatcher.matchTitle("A bold text", emptyList(), query("\"BOLD TEXT\"")))
        assertEquals(listOf(TextRange(2, 11)), match.labelRanges)
    }

    @Test
    fun unicodeCaseIsIgnoredAndRangesMerge() {
        val match = assertNotNull(WordMatcher.matchTitle("Grüne Wiese", emptyList(), query("GRÜN wiese")))
        assertEquals(listOf(TextRange(0, 4), TextRange(6, 11)), match.labelRanges)
        val overlapping = assertNotNull(WordMatcher.matchTitle("Operations", emptyList(), query("opera ratio")))
        assertEquals(listOf(TextRange(0, 8)), overlapping.labelRanges)
    }

    @Test
    fun contentRule() {
        val terms = query("server sync").contentTerms
        assertTrue(WordMatcher.matchesContent("Hiki", listOf("Local-first, server.", "Operations sync."), terms), "across blocks")
        assertTrue(WordMatcher.matchesContent("Sync", listOf("with a server"), terms), "one word in the title")
        assertFalse(WordMatcher.matchesContent("Sync server", listOf("nothing"), terms), "none in the text")
        assertFalse(WordMatcher.matchesContent("Hiki", listOf("server only"), terms))
        assertFalse(WordMatcher.matchesContent("Superman", listOf("Life"), query("Superman/Life")), "paths have no content hits")
        assertEquals(listOf(TextRange(0, 4), TextRange(9, 13)), WordMatcher.matchText("sync and SYNC", query("sync")))
        assertNull(WordMatcher.matchText("sync only", query("sync server")))
        assertEquals(listOf(TextRange(5, 9)), WordMatcher.highlightRanges("only sync", query("sync server")))
    }

    @Test
    fun rankingPutsAllWordsInTitleFirstThenTheFirstWordThenTreeOrder() {
        data class Entry(val title: String, val parents: List<String> = emptyList())
        val entries = listOf(
            Entry("Notes on life", listOf("Superman")), // "super" only in the parent, not starting with "super"
            Entry("Life of a superhero"), // all in title, not starting with "super"
            Entry("Superb life"), // all in title, starts with "super"
            Entry("Super", listOf("Life")), // "life" only in the parent, starts with "super"
            Entry("Life", listOf("Superman")), // like the first one
            Entry("Unrelated"),
        )
        val ranked = WordMatcher.rank(entries, query("super life"), label = { it.title }, parents = { it.parents })
        assertEquals(
            listOf("Superb life", "Life of a superhero", "Super", "Notes on life", "Life"),
            ranked.map { it.first.title },
        )
        assertEquals(listOf(0, 1, 2, 3, 3), ranked.map { it.second.score })
        assertEquals(emptyList(), WordMatcher.rank(entries, SearchQuery.Empty, label = { it.title }))
    }
}
