package io.hiki.core.publish

import io.hiki.core.export.PublishReview
import io.hiki.core.export.SiteExport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Slugs and labels, the publisher's review, and the design tokens' CSS (docs/publish.md §3–§5). */
class PublishCoreTest {
    @Test
    fun slugsAndLabels() {
        assertEquals("sync-and-offline", SiteSlugs.slugOf("Sync and offline"))
        assertEquals("uber-uns-strasse", SiteSlugs.slugOf("Über uns: Straße!"))
        assertEquals("page", SiteSlugs.slugOf("???"))
        val assigned = SiteSlugs.assign(listOf("r" to "Root", "a" to "Setup", "b" to "Setup", "c" to "Search", "d" to "V"), "r")
        assertEquals(mapOf("r" to "", "a" to "setup", "b" to "setup-2", "c" to "search-2", "d" to "v-2"), assigned)
        // A page keeps its slug while its title is unchanged, and gets a new one when renamed.
        val kept = SiteSlugs.assign(listOf("r" to "Root", "a" to "Setup", "b" to "Install"), "r", mapOf("b" to SiteSlugs.Previous("setup", "Install"), "a" to SiteSlugs.Previous("old", "Old")))
        assertEquals(mapOf("r" to "", "a" to "setup-2", "b" to "setup"), kept)
        assertTrue(SiteSlugs.isValidSiteSlug("hiki-docs"))
        assertFalse(SiteSlugs.isValidSiteSlug("Hiki"))
        assertFalse(SiteSlugs.isValidSiteSlug("ab"))
        assertFalse(SiteSlugs.isValidSiteSlug("-docs"))
        assertTrue(SiteSlugs.isValidLabel("Beta 3"))
        assertFalse(SiteSlugs.isValidLabel("a/b"))
        assertFalse(SiteSlugs.isValidLabel(" v1"))
        assertEquals("Beta%203", SiteSlugs.labelSegment("Beta 3"))
        assertEquals("v2.4", SiteSlugs.labelSegment("v2.4"))
    }

    /** docs/publish.md §11.8.1: flat first; a clash nests under the parent's address; `-2` only when that clashes too. */
    @Test
    fun pageAddressesNestOnAClash() {
        val pages = listOf("r" to "Root", "c1" to "Chapter 1", "a" to "Results", "c2" to "Chapter 2", "b" to "Results", "c3" to "Chapter 2", "d" to "Results")
        val parents = mapOf("c1" to "r", "a" to "c1", "c2" to "r", "b" to "c2", "c3" to "r", "d" to "c2")
        val assigned = SiteSlugs.assign(pages, "r", parents = parents)
        assertEquals("results", assigned["a"])
        assertEquals("chapter-2/results", assigned["b"])
        assertEquals("chapter-2-2", assigned["c3"])
        // Same parent, same title: the nested address is taken too, so `-2`.
        assertEquals("results-2", assigned["d"])
        // A top-level page can't nest under the root: `-2` at once.
        assertEquals(mapOf("r" to "", "x" to "setup", "y" to "setup-2"), SiteSlugs.assign(listOf("r" to "Root", "x" to "Setup", "y" to "Setup"), "r", parents = mapOf("x" to "r", "y" to "r")))
        // A pinned address stays when the title changes; an unpinned one follows the title.
        val previous = mapOf("a" to SiteSlugs.Previous("about-us", "About", pinned = true), "b" to SiteSlugs.Previous("team", "Team"))
        assertEquals(mapOf("r" to "", "a" to "about-us", "b" to "people"), SiteSlugs.assign(listOf("r" to "Root", "a" to "About Hiki", "b" to "People"), "r", previous))
        // A site path on the same address is blocked (§11.2): the page moves aside.
        assertEquals("one-2", SiteSlugs.assign(listOf("r" to "Root", "o" to "One"), "r", blocked = { SiteSlugs.pathsOverlap(it, "one") })["o"])
    }

    @Test
    fun sitePathsAndHosts() {
        assertTrue(SiteSlugs.isValidSitePath(""))
        assertTrue(SiteSlugs.isValidSitePath("one"))
        assertTrue(SiteSlugs.isValidSitePath("labs/one"))
        assertFalse(SiteSlugs.isValidSitePath("labs//one"))
        assertFalse(SiteSlugs.isValidSitePath("/one"))
        assertFalse(SiteSlugs.isValidSitePath("v/one"))
        assertFalse(SiteSlugs.isValidSitePath("_hiki"))
        assertFalse(SiteSlugs.isValidSitePath("One"))
        assertFalse(SiteSlugs.isValidPageAddress(""))
        assertEquals("labs/one", SiteSlugs.normalizePath(" /Labs/one/ "))
        assertTrue(SiteSlugs.pathsOverlap("labs", "labs/one"))
        assertTrue(SiteSlugs.pathsOverlap("labs/one", "labs/one"))
        assertFalse(SiteSlugs.pathsOverlap("lab", "labs"))
        assertFalse(SiteSlugs.pathsOverlap("", "labs"))
        assertTrue(SiteSlugs.isValidHost("science.onticlabs.io"))
        assertTrue(SiteSlugs.isValidHost("example.com"))
        assertFalse(SiteSlugs.isValidHost("localhost"))
        assertFalse(SiteSlugs.isValidHost("example.com/one"))
        assertFalse(SiteSlugs.isValidHost("example.com:8443"))
        assertFalse(SiteSlugs.isValidHost("203.0.113.7"))
        assertFalse(SiteSlugs.isValidHost("Example.com"))
        assertFalse(SiteSlugs.isValidHost("-bad.example.com"))
        assertEquals("", SiteSlugs.relativePrefix("results"))
        assertEquals("../", SiteSlugs.relativePrefix("chapter-2/results"))
        assertEquals("../", SiteExport.href("", "../"))
        assertEquals("./", SiteExport.href(""))
        assertEquals("../setup", SiteExport.href("setup", "../"))
    }

    @Test
    fun theReviewFindsUnpublishedLinksAndChanges() {
        val page = BundlePage(
            id = "0192a000-0000-7000-8000-0000000000a1", title = "One",
            blocks = listOf(
                BundleBlock("See [Two](hiki:page/0192a000-0000-7000-8000-0000000000a2) and [Hidden](hiki:page/0192a000-0000-7000-8000-0000000000a9)"),
                BundleBlock("![](hiki:file/0123456789abcdef0123456789abcdef)"),
                BundleBlock("$$\\unknowncommand$$"),
                BundleBlock(database = BundleDatabase("Tasks", listOf("start"), listOf(listOf("Name")))),
            ),
        )
        val other = BundlePage(id = "0192a000-0000-7000-8000-0000000000a2", parentId = "0192a000-0000-7000-8000-0000000000a1", title = "Two", blocks = listOf(BundleBlock("Text")))
        val checks = PublishReview.checks(listOf(page, other)) { key -> key.latex != "\\unknowncommand" }
        assertEquals(listOf(PublishReview.UnpublishedLink("Hidden", "0192a000-0000-7000-8000-0000000000a1", "One", "0192a000-0000-7000-8000-0000000000a9")), checks.unpublishedLinks)
        assertEquals(1, checks.databaseCount)
        assertEquals(1, checks.imagesWithoutAlt)
        assertEquals(1, checks.imageIds.size)
        assertEquals(1, checks.formulasAsImages.size)
        assertEquals(listOf(1, 0), checks.pages.map { it.unpublishedLinks })

        val edited = other.copy(blocks = listOf(BundleBlock("Text"), BundleBlock("More")))
        val renamed = page.copy(title = "Uno")
        val third = BundlePage(id = "0192a000-0000-7000-8000-0000000000a3", title = "Three")
        val changes = PublishReview.changes(listOf(page, other), listOf(renamed, edited, third))
        assertEquals(
            listOf(PublishReview.ChangeKind.Renamed, PublishReview.ChangeKind.Edited, PublishReview.ChangeKind.New),
            changes.map { it.kind },
        )
        assertEquals("One", changes.first().previousTitle)
        assertEquals(1, changes[1].changeCount)
        assertEquals(listOf(PublishReview.ChangeKind.Removed), PublishReview.changes(listOf(page, other), listOf(page)).map { it.kind })
        assertTrue(PublishReview.changes(null, listOf(page)).isEmpty())
        val diff = PublishReview.diff(other, edited)
        assertEquals(listOf(PublishReview.DiffKind.Same, PublishReview.DiffKind.Added), diff.map { it.kind })
    }

    @Test
    fun theStylesheetCarriesTheTokens() {
        val css = SiteStyles.css("abc123")
        assertTrue("--md-sys-color-primary:#6750a4;" in css)
        assertTrue("@media (prefers-color-scheme:dark){:root{--md-sys-color-primary:#d0bcff;" in css)
        assertTrue("--md-sys-typescale-headline-large-size:32px;" in css)
        assertTrue("--hiki-content-width:800px;" in css)
        assertTrue("/_hiki/fonts/inter-variable.abc123.ttf" in css)
        assertTrue(".unpublished:hover::after,.unpublished:focus-visible::after{content:attr(data-tip)" in css)
        assertTrue(".tok-keyword{color:var(--md-sys-color-primary)}" in css)
        assertTrue(css.length < 20_000, "the stylesheet stays under its 20 KB budget: ${css.length}")
    }

    @Test
    fun descriptionsAreCutAtAWord() {
        val long = "word ".repeat(60).trim()
        val cut = SiteExport.cut(long)
        assertTrue(cut.length < 160 && cut.endsWith("…"), cut)
        assertEquals("Short.", SiteExport.cut("Short."))
        assertEquals("1970-01-01", SiteExport.isoDate(0))
        assertEquals("1969-12-31", SiteExport.isoDate(-1))
    }
}
