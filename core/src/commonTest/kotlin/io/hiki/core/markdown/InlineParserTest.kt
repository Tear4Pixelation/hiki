package io.hiki.core.markdown

import io.hiki.core.model.PageId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class InlineParserTest {
    private val pageUuid = "0193a5c4-7e2b-7c3d-8e4f-123456789abc"

    private fun styles(text: String): List<Triple<InlineStyle, String, String>> {
        val parsed = InlineParser.parse(text)
        return parsed.spans.map { span ->
            Triple(span.style, text.substring(span.raw.start, span.raw.end), text.substring(span.content.start, span.content.end))
        }
    }

    @Test
    fun plainTextHasNoSpans() {
        assertEquals(emptyList(), styles("just text"))
    }

    @Test
    fun boldItalicStrikeCode() {
        assertEquals(listOf(Triple(InlineStyle.Bold, "**b**", "b")), styles("a **b** c"))
        assertEquals(listOf(Triple(InlineStyle.Italic, "*i*", "i")), styles("a *i* c"))
        assertEquals(listOf(Triple(InlineStyle.Italic, "_i_", "i")), styles("a _i_ c"))
        assertEquals(listOf(Triple(InlineStyle.Strikethrough, "~~s~~", "s")), styles("a ~~s~~ c"))
        assertEquals(listOf(Triple(InlineStyle.Code, "`x`", "x")), styles("a `x` c"))
    }

    @Test
    fun rangesIncludeAndExcludeMarkers() {
        val span = InlineParser.parse("ab **cd** ef").spans.single()
        assertEquals(TextRange(3, 9), span.raw)
        assertEquals(TextRange(5, 7), span.content)
        assertEquals(TextRange(3, 5), span.openingMarker)
        assertEquals(TextRange(7, 9), span.closingMarker)
    }

    @Test
    fun boldInsideItalic() {
        assertEquals(
            listOf(
                Triple(InlineStyle.Italic, "*a **b** c*", "a **b** c"),
                Triple(InlineStyle.Bold, "**b**", "b"),
            ),
            styles("*a **b** c*"),
        )
    }

    @Test
    fun italicInsideBold() {
        assertEquals(
            listOf(
                Triple(InlineStyle.Bold, "**a _b_ c**", "a _b_ c"),
                Triple(InlineStyle.Italic, "_b_", "b"),
            ),
            styles("**a _b_ c**"),
        )
    }

    @Test
    fun tripleStarsGiveBoldAndItalic() {
        val result = styles("***x***").map { it.first }.toSet()
        assertEquals(setOf(InlineStyle.Bold, InlineStyle.Italic), result)
    }

    @Test
    fun unclosedMarkersAreLiteral() {
        assertEquals(emptyList(), styles("**not bold"))
        assertEquals(emptyList(), styles("*not italic"))
        assertEquals(emptyList(), styles("`not code"))
        assertEquals(emptyList(), styles("~~not struck"))
        assertEquals(emptyList(), styles("[label](hiki:page/$pageUuid"))
    }

    @Test
    fun markersNeedNonSpaceInside() {
        assertEquals(emptyList(), styles("a * b * c"))
        assertEquals(emptyList(), styles("2 * 3 * 4"))
    }

    @Test
    fun intrawordUnderscoreIsLiteral() {
        assertEquals(emptyList(), styles("snake_case_name"))
        assertEquals(listOf(Triple(InlineStyle.Italic, "*b*", "b")), styles("a*b*c"))
    }

    @Test
    fun escapedMarkersAreLiteral() {
        val parsed = InlineParser.parse("\\*not italic\\*")
        assertEquals(emptyList(), parsed.spans)
        assertEquals(listOf(0, 12), parsed.escapes)
        assertEquals(emptyList(), styles("\\`code\\`"))
        assertEquals(emptyList(), styles("\\**x**").filter { it.first == InlineStyle.Bold })
    }

    @Test
    fun escapedBackslashDoesNotEscapeMarker() {
        val parsed = InlineParser.parse("\\\\*a*")
        assertEquals(listOf(0), parsed.escapes)
        assertEquals(InlineStyle.Italic, parsed.spans.single().style)
    }

    @Test
    fun adjacentMarkers() {
        assertEquals(
            listOf(Triple(InlineStyle.Bold, "**a**", "a"), Triple(InlineStyle.Italic, "*b*", "b")),
            styles("**a***b*"),
        )
        assertEquals(
            listOf(Triple(InlineStyle.Code, "`a`", "a"), Triple(InlineStyle.Code, "`b`", "b")),
            styles("`a``b`"),
        )
        assertEquals(emptyList(), styles("****"))
    }

    @Test
    fun markersInsideCodeAreIgnored() {
        assertEquals(listOf(Triple(InlineStyle.Code, "`**not bold**`", "**not bold**")), styles("`**not bold**`"))
        assertEquals(listOf(Triple(InlineStyle.Code, "`a\\`", "a\\")), styles("`a\\`"))
    }

    @Test
    fun emphasisCannotCloseInsideCode() {
        assertEquals(listOf(Triple(InlineStyle.Code, "`b*`", "b*")), styles("*a `b*`"))
    }

    @Test
    fun spansNeverCross() {
        val trickyInputs = listOf(
            "*a **b* c**", "**a *b** c*", "_a *b_ c*", "~~a **b~~ c**", "***a** b*", "*a `b* c` d*",
            "**a [x](hiki:page/$pageUuid) b**", "a****b", "*a*b*c*", "__a__",
        )
        for (input in trickyInputs) {
            val spans = InlineParser.parse(input).spans
            for (first in spans) {
                for (second in spans) {
                    if (first === second) continue
                    val disjoint = first.raw.end <= second.raw.start || second.raw.end <= first.raw.start
                    val firstInsideSecond = first.raw.start >= second.content.start && first.raw.end <= second.content.end
                    val secondInsideFirst = second.raw.start >= first.content.start && second.raw.end <= first.content.end
                    assertTrue(disjoint || firstInsideSecond || secondInsideFirst, "crossing spans in \"$input\": $first / $second")
                }
            }
        }
    }

    @Test
    fun pageLink() {
        val text = "see [Old label](hiki:page/$pageUuid) here"
        val span = InlineParser.parse(text).spans.single()
        assertEquals(InlineStyle.PageLink, span.style)
        assertEquals(PageId(pageUuid), span.linkTarget)
        assertEquals("Old label", text.substring(span.content.start, span.content.end))
        assertEquals("[Old label](hiki:page/$pageUuid)", text.substring(span.raw.start, span.raw.end))
    }

    @Test
    fun linkMarkersInsideLabelAreIgnored() {
        val spans = InlineParser.parse("[**x**](hiki:page/$pageUuid)").spans
        assertEquals(listOf(InlineStyle.PageLink), spans.map { it.style })
    }

    @Test
    fun nonHikiLinksAndInvalidIdsAreLiteral() {
        assertEquals(emptyList(), styles("[a](https://example.com)"))
        assertEquals(emptyList(), styles("[a](hiki:page/not-a-uuid)"))
    }

    @Test
    fun boldAroundLink() {
        val result = styles("**[a](hiki:page/$pageUuid)**").map { it.first }
        assertEquals(listOf(InlineStyle.Bold, InlineStyle.PageLink), result)
    }

    @Test
    fun blockPrefixes() {
        assertEquals(BlockKind.Heading1, InlineParser.parse("# Title").kind)
        assertEquals(BlockKind.Heading2, InlineParser.parse("## Title").kind)
        assertEquals(BlockKind.Heading3, InlineParser.parse("### Title").kind)
        assertEquals(BlockKind.BulletItem, InlineParser.parse("- item").kind)
        assertEquals(BlockKind.Paragraph, InlineParser.parse("#nospace").kind)
        assertEquals(BlockKind.Paragraph, InlineParser.parse("#### four").kind)
        // List items may be indented (two spaces per level); other kinds may not.
        assertEquals(BlockKind.BulletItem, InlineParser.parse(" - indented").kind)
        assertEquals(BlockKind.Paragraph, InlineParser.parse("  # not a heading").kind)
        assertEquals(TextRange(0, 3), InlineParser.parse("## x").prefix)
    }

    @Test
    fun formattingAfterPrefix() {
        val parsed = InlineParser.parse("- *a*")
        assertEquals(BlockKind.BulletItem, parsed.kind)
        assertEquals(TextRange(2, 5), parsed.spans.single().raw)
    }

    @Test
    fun pageLinkHelperEscapesLabel() {
        val text = InlineParser.pageLink("a]b", PageId(pageUuid))
        val span = InlineParser.parse(text).spans.single()
        assertEquals(InlineStyle.PageLink, span.style)
        assertTrue(text.startsWith("[a\\]b]"))
    }

    /** The styles of [text] with `|` for the caret, read as the active field does (with the caret). */
    private fun stylesAtCaret(text: String): List<Pair<InlineStyle, String>> {
        val raw = text.replace("|", "")
        return InlineParser.parse(raw, caret = text.indexOf('|')).spans.map { span -> span.style to raw.substring(span.content.start, span.content.end) }
    }

    @Test
    fun aSpaceTypedBeforeTheClosingMarkerKeepsTheRunWhileTheCaretIsThere() {
        assertEquals(listOf(InlineStyle.Italic to "foo "), stylesAtCaret("say *foo |* now"))
        assertEquals(listOf(InlineStyle.Bold to "foo  "), stylesAtCaret("**foo  |**"))
        assertEquals(listOf(InlineStyle.Strikethrough to "a "), stylesAtCaret("~~a |~~"))
        // Without the caret there (it left, or another reader such as search): CommonMark, no run.
        assertEquals(emptyList(), styles("say *foo * now"))
        assertEquals(emptyList(), stylesAtCaret("say *foo *| now"))
        assertEquals(emptyList(), stylesAtCaret("say| *foo * now"))
    }

    @Test
    fun aSpaceTypedAfterTheOpeningMarkerKeepsTheRunWhileTheCaretIsThere() {
        assertEquals(listOf(InlineStyle.Italic to " foo"), stylesAtCaret("say * |foo* now"))
        assertEquals(emptyList(), styles("say * foo* now"))
    }

    @Test
    fun theCaretDoesNotCreateRunsThatWereNeverThere() {
        // A lone `*` stays literal, an intraword underscore stays text, a list marker stays a prefix.
        assertEquals(emptyList(), stylesAtCaret("5 * |3"))
        assertEquals(emptyList(), stylesAtCaret("snake_ |case"))
        assertEquals(emptyList(), stylesAtCaret("* |item*"))
        // Whitespace across a line break was not just typed.
        assertEquals(emptyList(), stylesAtCaret("*foo\n|*"))
    }

    /** The raw text of [text]'s breaking whitespace, `|` being the caret. */
    private fun breakingAtCaret(text: String): String? {
        val raw = text.replace("|", "")
        return InlineParser.breakingWhitespace(raw, text.indexOf('|'))?.let { range -> raw.substring(range.start, range.end) }
    }

    @Test
    fun breakingWhitespaceIsTheSpaceThatOnlyTheCaretKeepsInTheRun() {
        // Before a closer: italic, bold, strikethrough, underscore.
        assertEquals(" ", breakingAtCaret("say *foo |* now"))
        assertEquals("  ", breakingAtCaret("**foo  |**"))
        assertEquals(" ", breakingAtCaret("~~foo |~~"))
        assertEquals(" ", breakingAtCaret("_foo |_"))
        // After an opener.
        assertEquals(" ", breakingAtCaret("say * |foo* now"))
        // Inline math alike, before the closing `$` and after the opening one.
        assertEquals(" ", breakingAtCaret("area \$x |\$ now"))
        assertEquals(" ", breakingAtCaret("area \$ |x\$ now"))
        assertEquals(null, breakingAtCaret("\$x +| y\$"))
        assertEquals(null, breakingAtCaret("\$x\$ |"))
        // A space inside the run, or one that does not end at the caret, breaks nothing.
        assertEquals(null, breakingAtCaret("*foo bar|*"))
        assertEquals(null, breakingAtCaret("*foo |bar*"))
        assertEquals(null, breakingAtCaret("*foo* |"))
        // Plain text, no run.
        assertEquals(null, breakingAtCaret("foo | bar"))
        assertEquals(null, breakingAtCaret("*foo |"))
    }
}
