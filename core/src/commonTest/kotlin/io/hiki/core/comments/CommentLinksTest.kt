package io.hiki.core.comments

import io.hiki.core.model.PageId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CommentLinksTest {
    private val roadmap = PageId("0193a3c0-7c1e-7d2a-9f0e-3b2d4c5e6f70")
    private val salaries = PageId("0193a3c0-7c1e-7d2a-9f0e-3b2d4c5e6f71")
    private val anna = "[@Anna](hiki:user/0193a3c0-7c1e-7d2a-9f0e-3b2d4c5e6f72)"

    @Test
    fun findsLinksOnEveryLineButNotInFences() {
        val body = "See [Roadmap](hiki:page/${roadmap.value})\n```\n[Salaries](hiki:page/${salaries.value})\n```\nand [pay](hiki:page/${salaries.value} \"custom\")"
        val links = CommentLinks.pageLinksIn(body)
        assertEquals(listOf(roadmap, salaries), links.map { it.target })
        assertEquals(listOf(false, true), links.map { it.custom })
        assertEquals("[Roadmap](hiki:page/${roadmap.value})", body.substring(links[0].start, links[0].endExclusive))
    }

    @Test
    fun forViewerShowsCurrentTitlesAndHidesWhatTheViewerCantSee() {
        val body = "[Old](hiki:page/${roadmap.value}) and [Salary bands](hiki:page/${salaries.value}) and [pay](hiki:page/${salaries.value} \"custom\")"
        val shown = CommentLinks.forViewer(body, { if (it == roadmap) "Roadmap 2027" else null }, hiddenLabel = "no access")
        assertEquals(
            "[Roadmap 2027](hiki:page/${roadmap.value}) and [no access](hiki:page/${salaries.value}) and [no access](hiki:page/${salaries.value})",
            shown,
        )
        // A visible custom link keeps its text; a blank title reads "Untitled".
        assertEquals("[pay](hiki:page/${roadmap.value} \"custom\")", CommentLinks.forViewer("[pay](hiki:page/${roadmap.value} \"custom\")", { "T" }))
        assertEquals("[Untitled](hiki:page/${roadmap.value})", CommentLinks.forViewer("[x](hiki:page/${roadmap.value})", { "" }))
    }

    @Test
    fun excerptDropsTitleSnapshotsAndKeepsMentionsPlain() {
        val excerpt = CommentLinks.excerpt("$anna look at [Salary bands](hiki:page/${salaries.value})")
        assertEquals("@Anna look at [](hiki:page/${salaries.value})", excerpt)
        assertNull(CommentLinks.excerpt("   "))
    }

    @Test
    fun excerptNeverCutsALink() {
        val body = "x".repeat(180) + " [Roadmap](hiki:page/${roadmap.value}) tail"
        val excerpt = CommentLinks.excerpt(body)!!
        assertTrue(excerpt.length <= 200)
        assertTrue(excerpt.endsWith("…"))
        assertTrue(!excerpt.contains("hiki:page"), excerpt)
    }

    @Test
    fun refreshSnapshotsRelabelsOnlyKnownDefaultLinks() {
        val body = "[Old](hiki:page/${roadmap.value}) [Kept](hiki:page/${salaries.value}) [mine](hiki:page/${roadmap.value} \"custom\")"
        assertEquals(
            "[Roadmap](hiki:page/${roadmap.value}) [Kept](hiki:page/${salaries.value}) [mine](hiki:page/${roadmap.value} \"custom\")",
            CommentLinks.refreshSnapshots(body) { if (it == roadmap) "Roadmap" else null },
        )
    }
}
