package io.hiki.core.markdown

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.TimeSource

class LatexHighlightingTest {
    /** Each token as `Kind:text`, brackets as `Bracket<depth>:text`. */
    private fun tokens(source: String): List<String> = LatexHighlighting.tokens(source).map { token ->
        val label = if (token.kind == LatexTokenKind.Bracket) "Bracket${token.depth}" else token.kind.name
        "$label:${source.substring(token.start, token.end)}"
    }

    private fun assertWellFormed(source: String) {
        var previousEnd = 0
        for (token in LatexHighlighting.tokens(source)) {
            assertTrue(token.start >= previousEnd && token.end > token.start && token.end <= source.length, "bad token $token in \"$source\"")
            previousEnd = token.end
        }
    }

    @Test
    fun fraction() {
        assertEquals(
            listOf("Command:\\frac", "Bracket0:{", "Bracket0:}", "Bracket0:{", "Number:2", "Bracket0:}"),
            tokens("\\frac{a}{2}"),
        )
    }

    @Test
    fun scriptsNumbersAndGreek() {
        assertEquals(
            listOf("Command:\\alpha", "Script:^", "Number:2", "Script:_", "Bracket0:{", "Number:3.14", "Bracket0:}", "Command:\\,", "Command:\\beta"),
            tokens("\\alpha^2_{3.14}\\,\\beta"),
        )
    }

    @Test
    fun nestedBracesGetDepths() {
        assertEquals(
            listOf("Command:\\sqrt", "Bracket0:{", "Command:\\frac", "Bracket1:{", "Bracket2:(", "Bracket2:)", "Bracket1:}", "Bracket1:{", "Number:2", "Bracket1:}", "Bracket0:}"),
            tokens("\\sqrt{\\frac{(a)}{2}}"),
        )
    }

    @Test
    fun alignedEnvironment() {
        val source = "\\begin{aligned} F &= m a \\\\ v_0 &= \\frac{s}{t} \\end{aligned}"
        assertEquals(
            listOf(
                "Command:\\begin", "Bracket0:{", "Environment:aligned", "Bracket0:}",
                "Alignment:&", "Command:\\\\", "Script:_", "Number:0", "Alignment:&",
                "Command:\\frac", "Bracket0:{", "Bracket0:}", "Bracket0:{", "Bracket0:}",
                "Command:\\end", "Bracket0:{", "Environment:aligned", "Bracket0:}",
            ),
            tokens(source),
        )
    }

    @Test
    fun textArgumentIsText() {
        assertEquals(
            listOf("Command:\\quad", "Command:\\text", "Bracket0:{", "Text:(Umformung) und ", "Command:\\%", "Text: mehr", "Bracket0:}", "Number:1"),
            tokens("\\quad\\text{(Umformung) und \\% mehr}1"),
        )
        // Braces inside a text argument nest; the text ends with its own brace.
        assertEquals(
            listOf("Command:\\mathrm", "Bracket0:{", "Text:a", "Bracket1:{", "Text:b", "Bracket1:}", "Bracket0:}", "Script:^", "Number:2"),
            tokens("\\mathrm{a{b}}^2"),
        )
    }

    @Test
    fun comments() {
        assertEquals(listOf("Command:\\alpha", "Comment:% Kommentar {", "Number:1"), tokens("\\alpha % Kommentar {\n1"))
        assertEquals(listOf("Command:\\%", "Number:5"), tokens("\\%5"))
    }

    @Test
    fun mathDelimiters() {
        assertEquals(listOf("MathDelimiter:$$", "Command:\\pi", "MathDelimiter:$$"), tokens("$$\\pi$$"))
        assertEquals(listOf("MathDelimiter:$", "MathDelimiter:$"), tokens("\$x\$"))
    }

    @Test
    fun unterminatedBraceIsUnmatched() {
        assertEquals(listOf("Command:\\frac", "UnmatchedBracket:{", "Bracket1:{", "Bracket1:}"), tokens("\\frac{a{b}"))
        assertEquals(listOf("UnmatchedBracket:}"), tokens("}"))
    }

    @Test
    fun trailingBackslash() {
        assertEquals(listOf("Command:\\alpha", "Command:\\"), tokens("\\alpha \\"))
        assertEquals(listOf("Command:\\"), tokens("\\"))
    }

    @Test
    fun partialEnvironment() {
        assertEquals(listOf("Command:\\begin", "UnmatchedBracket:{", "Environment:alig"), tokens("\\begin{alig"))
        assertEquals(listOf("Command:\\begin", "UnmatchedBracket:{"), tokens("\\begin{"))
        assertEquals(listOf("Command:\\begin"), tokens("\\begin"))
    }

    @Test
    fun leftRightPairsAcrossShapes() {
        assertEquals(
            listOf("Bracket0:\\left(", "Bracket1:[", "Bracket1:)", "Bracket0:\\right]"),
            tokens("\\left( [a, b) \\right]"),
        )
        assertEquals(listOf("Bracket0:\\left\\{", "Bracket0:\\right."), tokens("\\left\\{ x \\right."))
        assertEquals(listOf("Bracket0:\\left\\langle", "Bracket0:\\right\\rangle"), tokens("\\left\\langle x \\right\\rangle"))
        // Being typed.
        assertEquals(listOf("UnmatchedBracket:\\left"), tokens("\\left"))
    }

    @Test
    fun mixedBracketKinds() {
        // A stray ( inside braces stays unmatched; the braces still pair.
        assertEquals(listOf("Bracket0:{", "UnmatchedBracket:(", "Bracket0:}"), tokens("{(}"))
        // A ) cannot close over a { (the unclosed brace is the real mistake; nothing here pairs).
        assertEquals(listOf("UnmatchedBracket:(", "UnmatchedBracket:{", "UnmatchedBracket:)"), tokens("({)"))
        // \right cannot close over a brace either.
        assertEquals(listOf("UnmatchedBracket:\\left(", "Bracket1:{", "UnmatchedBracket:\\right)", "Bracket1:}"), tokens("\\left( {\\right)}"))
        // Escaped braces pair with each other like plain brackets.
        assertEquals(listOf("Bracket0:\\{", "Bracket1:(", "Bracket1:)", "Bracket0:\\}"), tokens("\\{ (x) \\}"))
    }

    @Test
    fun neverFailsOnOddInput() {
        val samples = listOf(
            "", "\\", "{", "}", "$", "$$", "%", "\\left", "\\right", "\\text{", "\\text", "\\text {a", "\\begin {", "^_&",
            "\\left\\", "\\right\\", "1.", ".5", "\\\\\\", "\\text{\\", "{\\text{a}", "\\begin{a}\\end{",
        )
        for (sample in samples) assertWellFormed(sample)
        // Every prefix of a realistic formula, as while typing.
        val formula = "\\begin{aligned} F &= m a \\\\ v_0 &= \\frac{s}{t} \\quad \\text{(Umformung)} % ok\n\\left( x \\right] \\end{aligned}"
        for (end in 0..formula.length) assertWellFormed(formula.substring(0, end))
    }

    @Test
    fun longInputIsLinear() {
        val unit = "\\frac{(a_1 + b^{2})}{\\sqrt{x}} \\text{t} & 3.5 \\\\ % c\n"
        val source = unit.repeat(LatexHighlighting.MAX_LENGTH / unit.length)
        // Unbalanced worst cases for bracket pairing.
        val opens = "(".repeat(LatexHighlighting.MAX_LENGTH / 2) + "}".repeat(LatexHighlighting.MAX_LENGTH / 2)
        val started = TimeSource.Monotonic.markNow()
        val tokens = LatexHighlighting.tokens(source)
        val strayTokens = LatexHighlighting.tokens(opens)
        val elapsed = started.elapsedNow()
        assertTrue(tokens.isNotEmpty())
        assertTrue(strayTokens.all { it.kind == LatexTokenKind.UnmatchedBracket })
        assertTrue(elapsed.inWholeMilliseconds < 2_000, "took $elapsed")
        // Longer source stays plain.
        assertEquals(emptyList(), LatexHighlighting.tokens("x".repeat(LatexHighlighting.MAX_LENGTH + 1)))
    }

    @Test
    fun codeBlockLanguages() {
        assertTrue(CodeHighlighting.isSupported("latex") && CodeHighlighting.isSupported("TeX"))
        assertEquals(
            listOf(
                CodeToken(CodeTokenKind.Keyword, 0, 5),
                CodeToken(CodeTokenKind.Number, 6, 7),
            ),
            CodeHighlighting.tokens("latex", "\\frac{1}"),
        )
    }
}
