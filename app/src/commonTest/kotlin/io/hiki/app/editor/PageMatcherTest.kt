package io.hiki.app.editor

import io.hiki.core.model.PageId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PageMatcherTest {
    private val alpha = PageId("alpha")
    private val beta = PageId("beta")
    private val charlie = PageId("charlie")
    private val charlieTop = PageId("charlie-top")
    private val charlieNotes = PageId("charlie-notes")
    private val other = PageId("other")

    /** Alpha / Beta / Charlie, a top-level Charlie, Other / Charlie notes. */
    private val pages = listOf(
        LinkablePage(alpha, "Alpha"),
        LinkablePage(beta, "Beta", listOf(alpha), listOf("Alpha")),
        LinkablePage(charlie, "Charlie", listOf(alpha, beta), listOf("Alpha", "Beta")),
        LinkablePage(charlieTop, "Charlie"),
        LinkablePage(other, "Other"),
        LinkablePage(charlieNotes, "Notes on charlie", listOf(other), listOf("Other")),
    )

    private fun ranked(query: String, recent: List<PageId> = emptyList(), current: PageId? = null): List<PageId> =
        PageMatcher.rank(pages, query, recent, current).map { it.id }

    @Test
    fun wordsMatchTheTitleOrAnAncestorInAnyOrder() {
        // The roadmap's case: `C A` finds A / B / C.
        assertEquals(listOf(charlie), ranked("c a").filter { it == charlie })
        assertEquals(listOf(charlie), ranked("char alp"))
        assertEquals(listOf(charlie), ranked("ALP CHAR"))
        assertEquals(listOf(charlie), ranked("beta charlie alpha"))
    }

    @Test
    fun atLeastOneWordIsInTheTitle() {
        // "alpha" alone is not every page under Alpha: only Alpha itself.
        assertEquals(listOf(alpha), ranked("alpha"))
        assertTrue(ranked("alpha beta").none { it == charlie }, "Charlie's title holds neither word")
    }

    @Test
    fun everyWordMustMatchSomewhere() {
        assertEquals(emptyList(), ranked("charlie zebra"))
        assertFalse(PageMatcher.matches(pages[2], "charlie other"))
        assertTrue(PageMatcher.matches(pages[2], "charlie beta"))
        assertTrue(PageMatcher.matches(pages[2], "  "), "a blank query matches every page")
    }

    @Test
    fun aSlashPinsTheAncestors() {
        assertEquals(listOf(charlie), ranked("alpha/charlie"))
        assertEquals(listOf(charlie), ranked("a/b/c").filter { it == charlie })
        assertEquals(emptyList(), ranked("charlie/alpha"), "segments run from the top down")
    }

    @Test
    fun hashAndTypePrefixesArePlainText() {
        val tagged = listOf(LinkablePage(PageId("t"), "#ideas"), LinkablePage(PageId("u"), "type: notes"))
        assertEquals(listOf(PageId("t")), PageMatcher.rank(tagged, "#ide").map { it.id })
        assertEquals(listOf(PageId("u")), PageMatcher.rank(tagged, "type:").map { it.id })
    }

    @Test
    fun titleMatchesComeBeforeAncestorMatches() {
        // "charlie other": Notes on charlie (Other in its ancestor) only; "notes" + ancestor vs title.
        val withOtherCharlie = pages + LinkablePage(PageId("x"), "Other charlie notes")
        assertEquals(
            listOf(PageId("x"), charlieNotes),
            PageMatcher.rank(withOtherCharlie, "charlie other").map { it.id },
        )
    }

    @Test
    fun prefixBeatsWordPrefixBeatsSubstring() {
        val list = listOf(
            LinkablePage(PageId("inside"), "Encharlied"),
            LinkablePage(PageId("word"), "Notes charlie"),
            LinkablePage(PageId("start"), "Charlie notes"),
        )
        assertEquals(listOf("start", "word", "inside"), PageMatcher.rank(list, "charl").map { it.id.value })
    }

    @Test
    fun fewerAncestorsFirstThenRecentThenCurrentTree() {
        // Both titles start with "charlie": the top-level one first.
        assertEquals(listOf(charlieTop, charlie, charlieNotes), ranked("charlie"))
        // Same depth and prefix: recently opened first.
        val twins = listOf(
            LinkablePage(PageId("a1"), "Plan", listOf(alpha), listOf("Alpha")),
            LinkablePage(PageId("o1"), "Plan", listOf(other), listOf("Other")),
        )
        assertEquals(listOf("o1", "a1"), PageMatcher.rank(twins, "plan", recentPageIds = listOf(PageId("o1"))).map { it.id.value })
        // Else the current page's tree first (the current page is under Other).
        val withCurrent = twins + LinkablePage(PageId("here"), "Here", listOf(other), listOf("Other"))
        assertEquals(listOf("o1", "a1"), PageMatcher.rank(withCurrent, "plan", currentPageId = PageId("here")).map { it.id.value })
        // Else the shorter path, else the order given.
        val paths = listOf(
            LinkablePage(PageId("long"), "Plan", listOf(PageId("p")), listOf("Long parent")),
            LinkablePage(PageId("short"), "Plan", listOf(PageId("q")), listOf("Pa")),
        )
        assertEquals(listOf("short", "long"), PageMatcher.rank(paths, "plan").map { it.id.value })
    }

    @Test
    fun blankQueryKeepsRecentThenCurrentTreeThenOrder() {
        assertEquals(listOf(charlieNotes, other, alpha, beta, charlie, charlieTop), ranked("", recent = listOf(charlieNotes), current = other))
    }
}
