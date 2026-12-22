package io.hiki.app.editor

import io.hiki.app.links.FaviconFrames
import io.hiki.core.model.PageId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EditorLinksTest {
    private val page = PageId.generate()

    private fun bare(text: String): List<String> = EditorLinks.of(text).filter { it.kind == EditorLinkKind.Bare }.map { it.url!! }

    @Test
    fun copyLinkCopiesThePageLinksMarkdown() {
        val address = "hiki:page/${page.value}"
        assertEquals("[Plan]($address)", EditorLinks.copiedPageLink(page, "Plan", pageTitle = "Plan", fallbackLabel = "Plan"))
        assertEquals("[Plan]($address)", EditorLinks.copiedPageLink(page, "", pageTitle = "Plan", fallbackLabel = "Plan"))
        assertEquals("[the plan]($address \"custom\")", EditorLinks.copiedPageLink(page, "the plan", pageTitle = "Plan", fallbackLabel = "Plan"))
        assertEquals("[a \\[b\\]]($address \"custom\")", EditorLinks.copiedPageLink(page, "a [b]", pageTitle = "Plan", fallbackLabel = "Plan"))
    }

    @Test
    fun bareUrlsFollowTheAutolinkRules() {
        assertEquals(listOf("https://a.b/c"), bare("see https://a.b/c."))
        assertEquals(listOf("https://a.b/c_(d)"), bare("(https://a.b/c_(d))"))
        assertEquals(listOf("https://a.b/?q=1&x=2"), bare("https://a.b/?q=1&x=2;"))
        assertEquals(listOf("https://a.b/?x=1"), bare("https://a.b/?x=1&amp;"))
        assertEquals(listOf("www.example.com/x"), bare("www.example.com/x,"))
        assertEquals(listOf("http://localhost:8090/"), bare("http://localhost:8090/"))
        assertEquals(emptyList(), bare("www.localhost"))
        assertEquals(emptyList(), bare("xhttps://a.b"))
        assertEquals(emptyList(), bare("foo.www.a.b"))
        assertEquals(emptyList(), bare("`https://a.b` code"))
        assertEquals(emptyList(), bare("https://"))
    }

    @Test
    fun webLinksAndPageLinksAreFoundInOrder() {
        val text = "A [Plan](hiki:page/${page.value}), [docs](https://kotlinlang.org/docs/) and www.a.org, not ![img](https://a.b/i.png)"
        val links = EditorLinks.of(text)
        assertEquals(listOf(EditorLinkKind.Page, EditorLinkKind.Web, EditorLinkKind.Bare), links.map { it.kind })
        assertEquals("docs", links[1].label)
        assertEquals("https://www.a.org", links[2].openUrl)
        assertEquals("a.org", EditorLinks.shownText(links[2].copy(url = "https://a.org/"), { null }))
    }

    @Test
    fun shownTextAndBrokenState() {
        val link = EditorLinks.of("[Old](hiki:page/${page.value})").single()
        assertEquals("New", EditorLinks.shownText(link, { "New" }))
        assertEquals("Old", EditorLinks.shownText(link, { null }))
        assertTrue(EditorLinks.isBroken(link, { null }))
        assertEquals("kotlinlang.org/docs", EditorLinks.displayUrl("https://kotlinlang.org/docs/"))
    }

    @Test
    fun linkingASelectionKeepsItsTextAsCustomUnlessItIsTheTitle() {
        val custom = EditorLinks.linkSelection("Read the docs", 9, 13, page = page, pageTitle = "Plan")
        assertEquals("Read the [docs](hiki:page/${page.value} \"custom\")", custom.text)
        val default = EditorLinks.linkSelection("Read the plan", 9, 13, page = page, pageTitle = "Plan")
        assertEquals("Read the [Plan](hiki:page/${page.value})", default.text)
        assertEquals("Read [the docs](https://a.org) ", EditorLinks.linkSelection("Read the docs ", 5, 14, url = "https://a.org").text)
        assertEquals("https://a.org", EditorLinks.webLinkMarkdown("https://a.org", "a.org"))
    }

    @Test
    fun urlOfAcceptsOneAddress() {
        assertEquals("https://a.org/x", EditorLinks.urlOf(" https://a.org/x "))
        assertEquals("https://www.a.org", EditorLinks.urlOf("www.a.org"))
        assertNull(EditorLinks.urlOf("see https://a.org"))
        assertNull(EditorLinks.urlOf("plain"))
    }

    @Test
    fun atomicItemsSnapAndSelectBeforeDeleting() {
        val text = "a [P](hiki:page/${page.value}) {= 1 } b"
        val ranges = EditorLinks.atomicRanges(text)
        assertEquals(2, ranges.size)
        val linkRange = ranges[0]
        assertEquals(linkRange.end, EditorLinks.snapCaret(ranges, linkRange.start + 2, forward = true))
        assertEquals(linkRange.start, EditorLinks.snapCaret(ranges, linkRange.start + 2, forward = false))
        assertEquals(linkRange.start to linkRange.end, EditorLinks.snapSelection(ranges, linkRange.start + 1, linkRange.end - 1))
        assertEquals(linkRange, EditorLinks.itemToSelect(ranges, linkRange.end, backward = true))
        assertEquals(ranges[1], EditorLinks.itemToSelect(ranges, ranges[1].start, backward = false))
        assertNull(EditorLinks.itemToSelect(ranges, 0, backward = true))
    }

    @Test
    fun unlinkLeavesTheShownText() {
        val text = "x [Plan](hiki:page/${page.value}) y"
        val link = EditorLinks.of(text).single()
        assertEquals("x Plan y", EditorLinks.unlink(text, link, "Plan").text)
    }

    @Test
    fun bestIcoFrameIsTheSmallestAtLeast32() {
        fun entry(width: Int, length: Int, offset: Int) = byteArrayOf(width.toByte(), width.toByte(), 0, 0, 1, 0, 32, 0, length.toByte(), 0, 0, 0, offset.toByte(), 0, 0, 0)
        val header = byteArrayOf(0, 0, 1, 0, 3, 0)
        val dataStart = 6 + 3 * 16
        val ico = header + entry(16, 2, dataStart) + entry(48, 2, dataStart + 2) + entry(32, 2, dataStart + 4) + byteArrayOf(1, 1, 2, 2, 3, 3)
        val best = FaviconFrames.bestIcoFrame(ico)!!
        assertEquals(22 + 2, best.size)
        assertEquals(32, best[6].toInt())
        assertEquals(listOf<Byte>(3, 3), best.takeLast(2))
        assertNull(FaviconFrames.bestIcoFrame(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)))
    }
}
