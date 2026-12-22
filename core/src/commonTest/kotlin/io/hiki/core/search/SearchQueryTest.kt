package io.hiki.core.search

import io.hiki.core.markdown.TextRange
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The query language (ui-search-filters.md, "Backend"): words, phrases, paths, filter tokens and the active token. */
class SearchQueryTest {
    private fun words(vararg texts: String): List<SearchTerm> = texts.map { SearchTerm.Word(it) }

    @Test
    fun wordsAndPhrases() {
        val query = SearchQueries.parse("  bold  \"two words\" text ")
        assertEquals(listOf(SearchTerm.Word("bold"), SearchTerm.Phrase("two words"), SearchTerm.Word("text")), query.terms)
        assertFalse(query.isPath)
        assertEquals(listOf("bold", "two words", "text"), query.contentTerms)
        // An unclosed quote runs to the end; empty quotes are nothing; a quote ends a word.
        assertEquals(listOf(SearchTerm.Word("a"), SearchTerm.Phrase("b c")), SearchQueries.parse("a\"b c ").terms)
        assertTrue(SearchQueries.parse(" \"  \" ").hasNoTerms)
        assertEquals(SearchQuery.Empty, SearchQueries.parse("   "))
    }

    @Test
    fun slashesSplitPathSegmentsOutsideQuotes() {
        val query = SearchQueries.parse("Superman/Life")
        assertTrue(query.isPath)
        assertEquals(listOf(words("Superman"), words("Life")), query.pathSegments)
        assertEquals(emptyList(), query.contentTerms, "a path query has no content hits")
        assertEquals(listOf(words("Super", "man"), words("my", "Life")), SearchQueries.parse("Super man/ my Life").pathSegments)
        // Empty segments are left out: a leading or trailing slash is no path.
        assertFalse(SearchQueries.parse("/Life/").isPath)
        assertEquals(listOf(listOf<SearchTerm>(SearchTerm.Phrase("a/b"))), SearchQueries.parse("\"a/b\"").pathSegments)
    }

    @Test
    fun filterTokensAreNotTerms() {
        val query = SearchQueries.parse("#hiki notes TYPE:Book @Person tag:x")
        assertEquals(words("notes"), query.terms)
        assertEquals(
            listOf(
                FilterToken(FilterKind.Tag, "#", "hiki", TextRange(0, 5)),
                FilterToken(FilterKind.Type, "TYPE:", "Book", TextRange(12, 21)),
                FilterToken(FilterKind.Type, "@", "Person", TextRange(22, 29)),
                FilterToken(FilterKind.Tag, "tag:", "x", TextRange(30, 35)),
            ),
            query.filterTokens,
        )
        // Only at the start of a word; a bare prefix is ignored.
        assertEquals(words("C#", "mail@home"), SearchQueries.parse("C# mail@home # tag:").terms)
        assertEquals(emptyList(), SearchQueries.parse("C# mail@home # tag:").filterTokens)
        // A grammar without filters (the command palette) keeps them as words.
        assertEquals(words("#hiki"), SearchQueries.parse("#hiki", QueryGrammar(emptyMap())).terms)
    }

    @Test
    fun aLeadingModePrefixSetsTheMode() {
        val palette = QueryGrammar(QueryGrammar.Search.filterPrefixes, mapOf(">" to "commands"))
        val query = SearchQueries.parse(" >open page", palette)
        assertEquals("commands", query.mode)
        assertEquals(words("open", "page"), query.terms)
        assertNull(SearchQueries.parse("a >b", palette).mode)
        assertNull(SearchQueries.parse(">b").mode, "the search grammar has no modes")
    }

    @Test
    fun activeTokenIsTheFilterWordAroundTheCaret() {
        val text = "notes #phy more"
        assertEquals(ActiveToken(FilterKind.Tag, "#", "phy", TextRange(6, 10)), SearchQueries.activeToken(text, 10))
        // The query stops at the caret; the range covers the whole word.
        assertEquals(ActiveToken(FilterKind.Tag, "#", "p", TextRange(6, 10)), SearchQueries.activeToken(text, 8))
        assertEquals(ActiveToken(FilterKind.Tag, "#", "", TextRange(6, 10)), SearchQueries.activeToken(text, 7))
        assertNull(SearchQueries.activeToken(text, 6), "before the prefix")
        assertNull(SearchQueries.activeToken(text, 3))
        assertNull(SearchQueries.activeToken(text, 15))
        assertEquals(ActiveToken(FilterKind.Type, "Type:", "bo", TextRange(0, 7)), SearchQueries.activeToken("Type:bo", 7))
        assertEquals(ActiveToken(FilterKind.Type, "@", "", TextRange(2, 3)), SearchQueries.activeToken("a @", 3))
        assertEquals(ActiveToken(FilterKind.Tag, "tag:", "", TextRange(0, 4)), SearchQueries.activeToken("tag:", 4))
        assertNull(SearchQueries.activeToken("C#x", 3), "not at a word start")
        assertNull(SearchQueries.activeToken("\"a #b", 5), "inside a phrase")
        assertNull(SearchQueries.activeToken("#a", 9), "caret out of range")
    }

    @Test
    fun withoutTokenTakesTheTokenAndOneSpaceOut() {
        fun commit(text: String, caret: Int): Pair<String, Int> =
            SearchQueries.withoutToken(text, SearchQueries.activeToken(text, caret)!!)
        assertEquals("foo bar" to 4, commit("foo #hik bar", 8))
        assertEquals("foo " to 4, commit("foo #hik", 8))
        assertEquals("bar" to 0, commit("#hik bar", 2))
        assertEquals("" to 0, commit("type:Book", 9))
    }

    @Test
    fun theCommandsGrammarSplitsAtColonsHasNoFiltersAndNoPaths() {
        val query = SearchQueries.parse("Page: sh #tag a/b \"move to\"", QueryGrammar.Commands)
        assertEquals(
            listOf(SearchTerm.Word("Page"), SearchTerm.Word("sh"), SearchTerm.Word("#tag"), SearchTerm.Word("a/b"), SearchTerm.Phrase("move to")),
            query.terms,
        )
        assertFalse(query.isPath)
        assertTrue(query.filterTokens.isEmpty())
        assertTrue(WordMatcher.matchesAll(listOf("Page", "Share"), SearchQueries.parse("page: sh", QueryGrammar.Commands)))
        assertFalse(WordMatcher.matchesAll(listOf("Page", "Share"), SearchQueries.parse("page trash", QueryGrammar.Commands)))
    }
}
