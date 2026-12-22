package io.hiki.core.markdown

import io.hiki.core.model.PageId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DisplayProjectionTest {
    private val pageUuid = "0193a5c4-7e2b-7c3d-8e4f-123456789abc"
    private val titles = mapOf(PageId(pageUuid) to "Current Title")

    private fun project(text: String): DisplayText =
        DisplayProjection.project(InlineParser.parse(text)) { pageId -> titles[pageId] }

    @Test
    fun markersHidden() {
        val display = project("a **b** *c* ~~d~~ `e`")
        assertEquals("a b c d e", display.text)
        assertEquals(
            listOf(InlineStyle.Bold, InlineStyle.Italic, InlineStyle.Strikethrough, InlineStyle.Code),
            display.spans.map { it.style },
        )
        assertEquals(TextRange(2, 3), display.spans[0].range)
    }

    @Test
    fun prefixAndEscapesHidden() {
        assertEquals("Title", project("# Title").text)
        assertEquals("item", project("- item").text)
        assertEquals("*literal*", project("\\*literal\\*").text)
    }

    @Test
    fun linkShowsCurrentTitle() {
        val display = project("see [Old](hiki:page/$pageUuid)!")
        assertEquals("see Current Title!", display.text)
        val link = display.spans.single()
        assertEquals(TextRange(4, 17), link.range)
        assertEquals(false, link.brokenLink)
    }

    @Test
    fun linksFollowRenameAndMoveBecauseTheyPointToIds() {
        // The stored text never changes; only the title lookup does. Moving a page changes its
        // parent, not its id, so the same lookup keeps resolving.
        val text = "see [Stored label](hiki:page/$pageUuid)"
        val beforeRename = DisplayProjection.project(InlineParser.parse(text)) { "Old title" }
        val afterRename = DisplayProjection.project(InlineParser.parse(text)) { "New title" }
        val afterDelete = DisplayProjection.project(InlineParser.parse(text)) { null }
        assertEquals("see Old title", beforeRename.text)
        assertEquals("see New title", afterRename.text)
        assertEquals("see Stored label", afterDelete.text)
        assertTrue(afterDelete.spans.single().brokenLink)
    }

    @Test
    fun unknownLinkTargetIsBroken() {
        val otherUuid = "0193a5c4-7e2b-7c3d-8e4f-000000000000"
        val display = project("[Gone](hiki:page/$otherUuid)")
        assertEquals("Gone", display.text)
        assertTrue(display.spans.single().brokenLink)
    }

    @Test
    fun plainTextMapsOneToOne() {
        val display = project("hello")
        for (offset in 0..5) {
            assertEquals(offset, display.displayToRaw(offset))
            assertEquals(offset, display.rawToDisplay(offset))
        }
    }

    @Test
    fun clickInsideBoldLandsInsideMarkers() {
        // raw:     a * * b c * * d
        // offsets: 0 1 2 3 4 5 6 7
        val display = project("a**bc**d")
        assertEquals("abcd", display.text)
        assertEquals(0, display.displayToRaw(0))
        assertEquals(1, display.displayToRaw(1)) // after "a": before the opening marker, typing is plain
        assertEquals(4, display.displayToRaw(2)) // between b and c
        assertEquals(5, display.displayToRaw(3)) // after "c": before the closing marker, typing stays bold
        assertEquals(8, display.displayToRaw(4)) // end of text
    }

    @Test
    fun clickAtStartSkipsPrefixAndOpeningMarker() {
        assertEquals(2, project("# Title").displayToRaw(0))
        assertEquals(4, project("- **b**").displayToRaw(0))
    }

    @Test
    fun emptyDisplayMapsToEndOfPrefix() {
        assertEquals(2, project("# ").displayToRaw(0))
        assertEquals(0, project("").displayToRaw(0))
    }

    @Test
    fun clickInLinkTitleMapsIntoLabel() {
        val text = "x [ab](hiki:page/$pageUuid) y"
        val display = project(text)
        assertEquals("x Current Title y", display.text)
        assertEquals(2, display.displayToRaw(2)) // before the title: sticks to the space, before the link
        assertEquals(4, display.displayToRaw(3)) // after the first title char: inside the label
        assertEquals(5, display.displayToRaw(5)) // title longer than label: clamped to end of label
        val linkEnd = text.indexOf(')') + 1
        assertEquals(linkEnd, display.displayToRaw(15)) // after the last title char: after the link
    }

    @Test
    fun rawToDisplayRoundTrip() {
        val display = project("## a **b** \\_c `d`")
        for (displayOffset in 0..display.text.length) {
            val raw = display.displayToRaw(displayOffset)
            assertEquals(displayOffset, display.rawToDisplay(raw), "display offset $displayOffset (raw $raw)")
        }
    }

    @Test
    fun escapeMapsToEscapedChar() {
        // raw: \ * a  -> display "*a"
        val display = project("\\*a")
        assertEquals("*a", display.text)
        assertEquals(1, display.displayToRaw(0))
        assertEquals(2, display.displayToRaw(1))
    }

    @Test
    fun codeMarkersCanBeKeptAsPadding() {
        val display = DisplayProjection.project(InlineParser.parse("a **b** `c d` e"), keepCodeMarkers = true) { null }
        assertEquals("a b `c d` e", display.text)
        val code = display.spans.single { it.style == InlineStyle.Code }
        // The span covers the backticks, which the editor draws as invisible padding.
        assertEquals(TextRange(4, 9), code.range)
        // Offsets still map one to one through the code: before and after each backtick.
        assertEquals(8, display.displayToRaw(4))
        assertEquals(9, display.displayToRaw(5))
        assertEquals(12, display.displayToRaw(8))
        assertEquals(13, display.displayToRaw(9))
        for (displayOffset in 0..display.text.length) {
            assertEquals(displayOffset, display.rawToDisplay(display.displayToRaw(displayOffset)), "display offset $displayOffset")
        }
    }
}
