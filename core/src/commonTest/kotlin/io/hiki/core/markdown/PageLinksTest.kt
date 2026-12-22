package io.hiki.core.markdown

import io.hiki.core.model.PageId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Page links with custom text or the live title (docs/links.md §1.3). */
class PageLinksTest {
    private val target = PageId("0190a1b2-c3d4-7e5f-8a9b-0c1d2e3f4a5b")
    private val other = PageId("0190a1b2-c3d4-7e5f-8a9b-0c1d2e3f4a5c")
    private val defaultLink = "[Old title](hiki:page/${target.value})"
    private val customLink = "[See \\[this\\]](hiki:page/${target.value} \"custom\")"

    @Test
    fun parsesDefaultAndCustomLinks() {
        val links = PageLinkSyntax.linksIn("A $defaultLink and $customLink.")
        assertEquals(2, links.size)
        assertEquals(PageLinkInfo(target, "Old title", custom = false, raw = TextRange(2, 2 + defaultLink.length)), links[0])
        assertEquals("See [this]", links[1].label)
        assertTrue(links[1].custom)
        val span = InlineParser.parse(customLink).spans.single()
        assertEquals(InlineStyle.PageLink, span.style)
        assertTrue(span.customLabel)
        assertEquals(target, span.linkTarget)
    }

    @Test
    fun onlyTheExactCustomSpellingIsALink() {
        val variants = listOf(
            "[x](hiki:page/${target.value} 'custom')",
            "[x](hiki:page/${target.value} \"Custom\")",
            "[x](hiki:page/${target.value}  \"custom\")",
            "[x](hiki:page/${target.value} \"other\")",
            "[x](hiki:page/${target.value}?text=custom)",
        )
        for (text in variants) assertTrue(PageLinkSyntax.linksIn(text).isEmpty(), text)
        assertTrue(PageLinkSyntax.linksIn("`$customLink`").isEmpty(), "not inside code")
        assertTrue(PageLinkSyntax.linksIn("```\n$customLink\n```").isEmpty(), "not in a code block")
    }

    @Test
    fun writeRoundTripsByteForByte() {
        for (custom in listOf(false, true)) for (label in listOf("Plain", "With [brackets] and \\ backslash", "")) {
            val markdown = PageLinkSyntax.write(target, label, custom)
            val parsed = PageLinkSyntax.linksIn(markdown).single()
            assertEquals(label, parsed.label)
            assertEquals(custom, parsed.custom)
            assertEquals(markdown, PageLinkSyntax.write(parsed.target, parsed.label, parsed.custom))
        }
        assertEquals("[Text](hiki:page/${target.value} \"custom\")", PageLinkSyntax.write(target, "Text", custom = true))
        assertEquals("[Text](hiki:page/${target.value})", InlineParser.pageLink("Text", target))
    }

    @Test
    fun shownTextFollowsTheTitleUnlessCustom() {
        val default = PageLinkSyntax.linksIn(defaultLink).single()
        val custom = PageLinkSyntax.linksIn(customLink).single()
        assertEquals("New title", PageLinkSyntax.shownText(default, "New title"))
        assertEquals("Old title", PageLinkSyntax.shownText(default, null))
        assertEquals("See [this]", PageLinkSyntax.shownText(custom, "New title"))
        assertTrue(PageLinkSyntax.isBroken(null))
        assertFalse(PageLinkSyntax.isBroken("New title"))
    }

    @Test
    fun displayProjectionShowsCustomTextAndTitlesOfDefaults() {
        val text = "$defaultLink / $customLink"
        val display = DisplayProjection.project(InlineParser.parse(text), keepCodeMarkers = false) { "Current" }
        assertEquals("Current / See [this]", display.text)
        val broken = DisplayProjection.project(InlineParser.parse(text), keepCodeMarkers = false) { null }
        assertEquals("Old title / See [this]", broken.text)
        assertTrue(broken.spans.all { it.brokenLink })
    }

    @Test
    fun theEditRuleDecidesDefaultOrCustom() {
        assertEquals("[Current](hiki:page/${target.value})", PageLinkSyntax.edit(target, "", "Current"))
        assertEquals("[Current](hiki:page/${target.value})", PageLinkSyntax.edit(target, "  Current ", "Current"))
        assertEquals("[Other words](hiki:page/${target.value} \"custom\")", PageLinkSyntax.edit(target, "Other words", "Current"))
        assertEquals("[Snapshot](hiki:page/${target.value})", PageLinkSyntax.edit(target, "", null, fallbackLabel = "Snapshot"))
        assertEquals("[Snapshot](hiki:page/${target.value})", PageLinkSyntax.edit(target, "Snapshot", null, fallbackLabel = "Snapshot"))
        val text = "Go to $defaultLink now"
        val link = PageLinkSyntax.linkAt(text, 8)!!
        assertNull(PageLinkSyntax.linkAt(text, 1))
        assertEquals("Go to [Mine](hiki:page/${other.value} \"custom\") now", PageLinkSyntax.replace(text, link, PageLinkSyntax.edit(other, "Mine", "Other")))
    }

    @Test
    fun exportDropsTheCustomMarker() {
        val page = io.hiki.core.export.ExportPage(
            id = other,
            title = "Doc",
            blocks = listOf(io.hiki.core.export.ExportBlock.Text("Read $customLink.")),
        )
        val input = io.hiki.core.export.ExportInput(page)
        val markdown = io.hiki.core.export.PageExport.export(input, io.hiki.core.export.ExportFormat.Markdown).bytes.decodeToString()
        assertTrue("Read See \\[this\\]." in markdown, markdown)
        assertFalse("custom" in markdown, markdown)
        val html = io.hiki.core.export.PageExport.export(input, io.hiki.core.export.ExportFormat.Html).bytes.decodeToString()
        assertTrue("See [this]" in html)
        assertFalse("\"custom\"" in html)
    }

    @Test
    fun refreshRelabelsOnlyStaleDefaultLinks() {
        val text = "- $defaultLink, $customLink and [Gone](hiki:page/${other.value}) **bold**"
        val titles = mapOf(target to "New [title]")
        val refreshed = PageLinkSyntax.refreshSnapshots(text) { titles[it] }
        assertEquals("- [New \\[title\\]](hiki:page/${target.value}), $customLink and [Gone](hiki:page/${other.value}) **bold**", refreshed)
        assertEquals(refreshed, PageLinkSyntax.refreshSnapshots(refreshed) { titles[it] }, "idempotent")
        assertEquals(text, PageLinkSyntax.refreshSnapshots(text) { null }, "unknown titles change nothing")
        assertEquals(setOf(target, other), PageLinkSyntax.defaultLinkTargets(text))
        val code = "```\n$defaultLink\n```"
        assertEquals(code, PageLinkSyntax.refreshSnapshots(code) { "X" })
    }
}
