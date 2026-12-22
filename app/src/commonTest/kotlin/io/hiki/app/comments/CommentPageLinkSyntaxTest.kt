package io.hiki.app.comments

import io.hiki.app.editor.LinkablePage
import io.hiki.core.model.PageId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CommentPageLinkSyntaxTest {
    private val roadmap = PageId("0193a3c0-7c1e-7d2a-9f0e-3b2d4c5e6f70")
    private val secret = PageId("0193a3c0-7c1e-7d2a-9f0e-3b2d4c5e6f71")
    private val current = PageId("0193a3c0-7c1e-7d2a-9f0e-3b2d4c5e6f73")
    private val pages = CommentLinkPages(
        listOf(LinkablePage(roadmap, "Roadmap"), LinkablePage(current, "This page"), LinkablePage(PageId("0193a3c0-7c1e-7d2a-9f0e-3b2d4c5e6f74"), "Release notes")),
    )

    @Test
    fun queryStartsAtDoubleBracket() {
        assertEquals(4 to "road", CommentPageLinkSyntax.queryAt("See [[road", 10))
        assertEquals(0 to "", CommentPageLinkSyntax.queryAt("[[", 2))
        assertNull(CommentPageLinkSyntax.queryAt("See [road", 9))
        assertNull(CommentPageLinkSyntax.queryAt("[[a\nb", 5))
        assertNull(CommentPageLinkSyntax.queryAt("[Roadmap](hiki:page/x) more", 27))
        assertNull(CommentPageLinkSyntax.queryAt("[[[x", 4))
    }

    @Test
    fun candidatesUseTheEditorsRankingWithoutTheCurrentPage() {
        assertEquals(listOf(roadmap), CommentPageLinkSyntax.candidates(pages, "road", current).map { it.id })
        assertEquals(2, CommentPageLinkSyntax.candidates(pages, "", current).size)
    }

    @Test
    fun shownLinksUseCurrentTitlesOrNoAccess() {
        val body = "[Old title](hiki:page/${roadmap.value}) and [Salaries](hiki:page/${secret.value})"
        val links = CommentPageLinkSyntax.linksIn(body, pages::titleOf)
        assertEquals(listOf("Roadmap", "No access"), links.map { it.shown })
        assertEquals(listOf(true, false), links.map { it.visible })
        assertEquals("Roadmap and No access", CommentPageLinkSyntax.plain(body, pages::titleOf))
    }

    @Test
    fun pastedAddressesBecomeLinks() {
        assertEquals("[Roadmap](hiki:page/${roadmap.value})", CommentPageLinkSyntax.pastedLink(" hiki:page/${roadmap.value} ", pages::titleOf))
        assertEquals("[Roadmap](hiki:page/${roadmap.value})", CommentPageLinkSyntax.pastedLink("hiki:page/${roadmap.value}?block=abc", pages::titleOf))
        // A page the writer can't see: linked without any title.
        assertEquals("[](hiki:page/${secret.value})", CommentPageLinkSyntax.pastedLink("hiki:page/${secret.value}", pages::titleOf))
        assertNull(CommentPageLinkSyntax.pastedLink("hiki:page/not-a-page", pages::titleOf))
        assertNull(CommentPageLinkSyntax.pastedLink("see hiki:page/${roadmap.value}", pages::titleOf))
    }
}
