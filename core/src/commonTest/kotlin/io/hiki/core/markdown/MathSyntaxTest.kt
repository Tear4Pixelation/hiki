package io.hiki.core.markdown

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Inline math `$…$` and math blocks `$$` (docs/editor.md "Math"). In these strings `\$` is a Kotlin dollar. */
class MathSyntaxTest {
    private fun spans(text: String): List<Triple<InlineStyle, String, String>> =
        InlineParser.parse(text).spans.map { span ->
            Triple(span.style, text.substring(span.raw.start, span.raw.end), text.substring(span.content.start, span.content.end))
        }

    private fun mathSources(text: String): List<String> =
        spans(text).filter { it.first == InlineStyle.Math }.map { it.third }

    // Inline math

    @Test
    fun manyUnpairedDollarsParseInLinearTime() {
        // Security review 2026-11-28 F3: every unpaired `$` used to rescan to the end (1.4 s for 100,000 characters).
        val text = "\$a ".repeat(33_000)
        val started = kotlin.time.TimeSource.Monotonic.markNow()
        assertTrue(mathSources(text).isEmpty())
        assertTrue(started.elapsedNow() < kotlin.time.Duration.parse("1s"), "took ${started.elapsedNow()}")
        // Openers that never search (a space or `$` after them) don't stop later math.
        assertEquals(listOf("x"), mathSources("costs \$ 5 and \$\$ but \$x\$"))
        val braces = "{= 1 ".repeat(20_000)
        val formulaStarted = kotlin.time.TimeSource.Monotonic.markNow()
        InlineParser.parse(braces)
        assertTrue(formulaStarted.elapsedNow() < kotlin.time.Duration.parse("2s"), "took ${formulaStarted.elapsedNow()}")
    }

    @Test
    fun inlineMathSpan() {
        val text = "area \$\\pi r^2\$ here"
        assertEquals(listOf(Triple(InlineStyle.Math, "\$\\pi r^2\$", "\\pi r^2")), spans(text))
        val span = InlineParser.parse(text).spans.single()
        assertEquals(TextRange(5, 14), span.raw)
        assertEquals(TextRange(6, 13), span.content)
    }

    @Test
    fun dollarAmountsStayText() {
        assertEquals(emptyList(), spans("costs \$5 and \$10"))
        assertEquals(emptyList(), spans("between \$5 and \$10 each"))
    }

    @Test
    fun openingDollarFollowedBySpaceDoesNotOpen() {
        assertEquals(emptyList(), spans("a \$ x\$ b"))
        assertEquals(listOf("y"), mathSources("a \$ x \$y\$"))
    }

    /** The math sources of [text] read with the caret at `|` (the editor's active field). */
    private fun mathAtCaret(text: String): List<String> {
        val raw = text.replace("|", "")
        return InlineParser.parse(raw, text.indexOf('|')).spans.filter { it.style == InlineStyle.Math }
            .map { span -> raw.substring(span.content.start, span.content.end) }
    }

    @Test
    fun aSpaceTypedAtTheCaretKeepsTheMathAsForItalic() {
        // Roadmap "Math Trailing Space Handling while Typing": before the closing `$` and after the opening one.
        assertEquals(listOf("x "), mathAtCaret("a \$x |\$ b"))
        assertEquals(listOf("x  "), mathAtCaret("\$x  |\$"))
        assertEquals(listOf(" x"), mathAtCaret("a \$ |x\$ b"))
        // Without the caret there, Pandoc's rules: plain text.
        assertEquals(emptyList(), mathAtCaret("a \$x \$| b"))
        assertEquals(emptyList(), mathAtCaret("a| \$x \$ b"))
        assertEquals(emptyList(), mathAtCaret("a \$ x|\$ b"))
        // Still not: blank LaTeX, a digit after the closer, whitespace across a line break.
        assertEquals(emptyList(), mathAtCaret("a \$ |\$ b"))
        assertEquals(emptyList(), mathAtCaret("a \$x |\$5"))
        assertEquals(emptyList(), mathAtCaret("\$x\n|\$"))
        // A space inside the LaTeX was never an issue.
        assertEquals(listOf("x + y"), mathAtCaret("\$x +| y\$"))
    }

    @Test
    fun closingDollarPrecededBySpaceDoesNotClose() {
        assertEquals(emptyList(), spans("a \$x \$ b"))
        // The search goes on to the next qualifying `$`.
        assertEquals(listOf("x \$y"), mathSources("\$x \$y\$"))
    }

    @Test
    fun closingDollarFollowedByDigitDoesNotClose() {
        assertEquals(emptyList(), spans("\$x\$5"))
        assertEquals(listOf("x\$5 y"), mathSources("\$x\$5 y\$"))
    }

    @Test
    fun emptyAndUnclosedStayLiteral() {
        assertEquals(emptyList(), spans("\$\$"))
        assertEquals(emptyList(), spans("just \$x"))
        assertEquals(emptyList(), spans("\$"))
        assertEquals(emptyList(), spans("end \$"))
    }

    @Test
    fun escapedDollarIsLiteral() {
        val parsed = InlineParser.parse("\\\$x\$")
        assertEquals(emptyList(), parsed.spans)
        assertEquals(listOf(0), parsed.escapes)
        // An escaped closing dollar is skipped: the math ends at the next one.
        assertEquals(listOf("a\\\$b"), mathSources("\$a\\\$b\$"))
        assertEquals(emptyList(), spans("\$a\\\$"))
        assertEquals(emptyList(), spans("\\\$5 and \\\$10"))
    }

    @Test
    fun doubleDollarInsideAParagraphIsNotInlineMath() {
        assertEquals(emptyList(), spans("see \$\$x\$\$ here"))
        assertEquals(emptyList(), spans("\$\$x\$"))
        // A `$$` run inside math neither closes it nor stops the search.
        assertEquals(listOf("a\$\$b"), mathSources("\$a\$\$b\$"))
    }

    @Test
    fun adjacentMathSpans() {
        assertEquals(listOf("a", "b"), mathSources("\$a\$ \$b\$"))
        assertEquals(listOf("x", "y"), mathSources("\$x\$,\$y\$"))
    }

    @Test
    fun noFormattingOrEscapesInsideMath() {
        val parsed = InlineParser.parse("\$a*b*c_d_\\{x\\}\$")
        assertEquals(listOf(InlineStyle.Math), parsed.spans.map { it.style })
        assertEquals(emptyList(), parsed.escapes)
        assertEquals(listOf("x `y` z"), mathSources("\$x `y` z\$"))
    }

    @Test
    fun noMathInsideCodeSpans() {
        assertEquals(listOf(Triple(InlineStyle.Code, "`\$x\$`", "\$x\$")), spans("`\$x\$`"))
    }

    @Test
    fun mathNestedInBold() {
        assertEquals(
            listOf(Triple(InlineStyle.Bold, "**see \$x^2\$**", "see \$x^2\$"), Triple(InlineStyle.Math, "\$x^2\$", "x^2")),
            spans("**see \$x^2\$**"),
        )
        // Bold markers inside math stay part of the LaTeX.
        assertEquals(listOf("**a"), mathSources("\$**a\$ b**"))
    }

    @Test
    fun noInlineMathInCodeOrMathBlocks() {
        assertEquals(emptyList(), InlineParser.parse("```\n\$x\$\n```").spans)
        assertEquals(emptyList(), InlineParser.parse("\$\$\n\$x\$\n\$\$").spans)
    }

    @Test
    fun inlineMathIsAtomicInTheDisplay() {
        val display = DisplayProjection.project(InlineParser.parse("**b** \$x^2\$ c")) { null }
        // The markers stay: the UI draws the rendered formula over the whole `$…$`.
        assertEquals("b \$x^2\$ c", display.text)
        assertEquals(DisplaySpan(InlineStyle.Math, TextRange(2, 7)), display.spans.last())
        assertEquals(6, display.displayToRaw(2))
    }

    @Test
    fun escapedDollarHidesItsBackslashInTheDisplay() {
        assertEquals("costs \$5", DisplayProjection.project(InlineParser.parse("costs \\\$5")) { null }.text)
    }

    // Math blocks

    @Test
    fun fencedMathBlock() {
        val text = "\$\$\n\\frac{a}{b}\n= c\n\$\$"
        val syntax = BlockSyntax.of(text)
        assertEquals(BlockKind.MathBlock, syntax.kind)
        assertTrue(syntax.isClosedMathBlock)
        assertFalse(syntax.isSingleLineMathBlock)
        assertFalse(syntax.isClosedCodeBlock)
        assertEquals("\\frac{a}{b}\n= c", text.substring(syntax.content.start, syntax.content.end))
        assertEquals(syntax.content, syntax.mathSource)
        assertEquals("\$\$\n", text.substring(syntax.prefix.start, syntax.prefix.end))
        assertEquals("\n\$\$", text.substring(syntax.suffix.start, syntax.suffix.end))
    }

    @Test
    fun fenceLinesMayHaveTrailingSpaces() {
        val syntax = BlockSyntax.of("\$\$  \nx\n\$\$ ")
        assertEquals(BlockKind.MathBlock, syntax.kind)
        assertTrue(syntax.isClosedMathBlock)
        assertEquals(TextRange(5, 6), syntax.content)
    }

    @Test
    fun openingFenceOnlyAndUnclosedMathBlocks() {
        val openingOnly = BlockSyntax.of("\$\$")
        assertEquals(BlockKind.MathBlock, openingOnly.kind)
        assertFalse(openingOnly.isClosedMathBlock)
        assertTrue(openingOnly.isEmpty)
        val unclosed = BlockSyntax.of("\$\$\nx^2")
        assertEquals(BlockKind.MathBlock, unclosed.kind)
        assertFalse(unclosed.isClosedMathBlock)
        assertEquals(TextRange(3, 6), unclosed.content)
        val empty = BlockSyntax.of("\$\$\n\$\$")
        assertTrue(empty.isClosedMathBlock)
        assertTrue(empty.isEmpty)
    }

    @Test
    fun singleLineMathBlock() {
        val syntax = BlockSyntax.of("\$\$x^2\$\$")
        assertEquals(BlockKind.MathBlock, syntax.kind)
        assertTrue(syntax.isSingleLineMathBlock)
        assertEquals(TextRange(2, 5), syntax.mathSource)
        assertEquals(TextRange(0, 2), syntax.prefix)
        assertEquals(TextRange(5, 7), syntax.suffix)
    }

    @Test
    fun paragraphsThatMerelyStartWithDoubleDollar() {
        for (text in listOf("\$\$5 off", "\$\$x\$\$ and more", "\$\$a\$\$ + \$\$b\$\$", "\$\$  \$\$", "\$\$\$\$", "\$\$x\n\$\$", "\$\$x\$\$ ")) {
            assertEquals(BlockKind.Paragraph, BlockSyntax.of(text).kind, text)
        }
        assertNull(BlockSyntax.of("\$\$5 off").mathSource)
    }

    @Test
    fun mathBlockDisplayHidesTheFences() {
        val display = DisplayProjection.project(InlineParser.parse("\$\$\na *b*\n\$\$")) { null }
        assertEquals(BlockKind.MathBlock, display.kind)
        assertEquals("a *b*", display.text)
        assertEquals(emptyList(), display.spans)
        assertEquals("x^2", DisplayProjection.project(InlineParser.parse("\$\$x^2\$\$")) { null }.text)
    }

    @Test
    fun fencedKinds() {
        assertTrue(BlockKind.MathBlock.isFenced && BlockKind.CodeBlock.isFenced && !BlockKind.Paragraph.isFenced)
        assertEquals("\$\$", BlockKind.MathBlock.fence)
        assertEquals("```", BlockKind.CodeBlock.fence)
    }
}
