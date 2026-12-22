package io.hiki.app.editor

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import io.hiki.app.theme.HikiTheme
import io.hiki.core.markdown.BlockKind
import io.hiki.core.markdown.TextRange
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Lines with ordinary inline math (`$v_0$`, `$x^2$`, `$\alpha$`) are as tall as lines of plain text: the formula's
 * placeholder must not grow its line (roadmap "Lines with Math have more Height"); a fraction may.
 */
@OptIn(ExperimentalTestApi::class)
class InlineMathLineHeightTest {
    private class Measured(val plain: TextLayoutResult, val withMath: TextLayoutResult, val size: MathSize, val style: SpanStyle)

    private fun measureAll(sources: List<String>): List<Measured> {
        val results = arrayOfNulls<List<Measured>>(1)
        runComposeUiTest {
            var metrics: InlineMathMetrics? = null
            var textStyle: TextStyle? = null
            var textMeasurer: TextMeasurer? = null
            setContent {
                HikiTheme(darkTheme = false) {
                    // As the editor's formulas do (rememberMathConfig): the KaTeX fonts, with the bytes for ink bounds.
                    MathFonts.Load()
                    textStyle = rememberMarkdownStyles().textStyleFor(BlockKind.Paragraph)
                    metrics = rememberInlineMath(MaterialTheme.colorScheme.onSurface)
                    textMeasurer = rememberTextMeasurer()
                }
            }
            waitForIdle()
            // The KaTeX fonts load asynchronously; until then math measures with the system fonts, whose line box makes
            // `\alpha` as tall as a line (24 px). With KaTeX's ink bounds its box is the glyph's (about 9 px).
            waitUntil(timeoutMillis = 10_000) { (metrics!!.sizeOf("\\alpha", textStyle!!)?.height ?: Float.MAX_VALUE) < 16f }
            results[0] = runOnIdle {
                sources.map { source ->
                    val size = assertNotNull(metrics!!.sizeOf(source, textStyle!!), source)
                    // The math on the middle of three lines: a paragraph's first and last lines are trimmed (LineHeightStyle).
                    val first = "Zeile davor\n"
                    val before = "Nun kommen sie also mit einer Geschwindigkeit "
                    val after = " in x-Richtung\nZeile danach"
                    val math = PlacedMath(TextRange(0, 0), source, size, first.length + before.length)
                    val style = metrics!!.placeholderStyle(math, textStyle!!)
                    val text = buildAnnotatedString {
                        append(first + before + MATH_PLACEHOLDER + after)
                        addStyle(style, math.output, math.output + MATH_PLACEHOLDER.length)
                    }
                    val wide = Constraints(maxWidth = 4000)
                    Measured(
                        plain = textMeasurer!!.measure("${first}${before}x$after", textStyle!!, constraints = wide),
                        withMath = textMeasurer!!.measure(text, textStyle!!, constraints = wide),
                        size = size,
                        style = style,
                    )
                }
            }
        }
        return results[0]!!
    }

    private fun TextLayoutResult.lineHeight(): Float = getLineBottom(1) - getLineTop(1)

    /** The math line's baseline from its top. */
    private fun TextLayoutResult.baseline(): Float = getLineBaseline(1) - getLineTop(1)

    @Test
    fun ordinaryInlineMathKeepsThePlainLineHeight() {
        val sources = listOf("v_0", "x^2", "\\alpha", "\\frac{a+b}{c}")
        val measured = measureAll(sources)
        for ((source, result) in sources.zip(measured)) {
            println(
                "MATH-LINE $source: plain line ${result.plain.lineHeight()} (baseline ${result.plain.baseline()}), " +
                    "with math ${result.withMath.lineHeight()} (baseline ${result.withMath.baseline()}), " +
                    "formula box ${result.size}, placeholder ${result.style.fontSize} shift ${result.style.baselineShift}",
            )
        }
        for ((source, result) in sources.zip(measured).dropLast(1)) {
            assertEquals(result.plain.lineHeight(), result.withMath.lineHeight(), 0.5f, "line height with \$$source\$")
            assertEquals(result.plain.baseline(), result.withMath.baseline(), 0.5f, "baseline with \$$source\$")
        }
        val fraction = measured.last()
        assertTrue(fraction.withMath.lineHeight() > fraction.plain.lineHeight(), "a fraction makes its line taller")
    }

    @Test
    fun aFormulaLowerThanTheTextIsNotShiftedDown() {
        // The editor's body run (16 px text, 24 px fixed line height): its height does not follow its font size.
        val fixed = PlaceholderRun(ascentSlope = 0.36377f, ascentBase = 12f, descentSlope = -0.36377f, descentBase = 12f, advanceSlope = 0.28125f)
        // `\alpha` in KaTeX: 8 px above the baseline, 1 px below, far inside the text's 17.8 / 6.2 px.
        val alpha = fixed.placeholderFor(MathSize(width = 10f, height = 9f, baseline = 8f), textFontSizePx = 16f)
        assertEquals(0f, alpha.baselineShift, "unshifted: the line keeps its height")
        assertEquals(16f, alpha.fontSizePx)
        // Slightly higher than the text (within the overflow): still unshifted.
        assertEquals(0f, fixed.placeholderFor(MathSize(width = 10f, height = 20f, baseline = 19.5f), textFontSizePx = 16f).baselineShift)
        // A fraction reaching higher: raised so that the run's ascent is the formula's.
        val fraction = fixed.placeholderFor(MathSize(width = 44f, height = 38f, baseline = 24.9f), textFontSizePx = 16f)
        assertEquals(24.9f, fixed.ascentAt(16f) + fraction.baselineShift * 16f, 0.01f)
        // Only deeper (a tall subscript): lowered so that the run's descent is the formula's.
        val deep = fixed.placeholderFor(MathSize(width = 20f, height = 26f, baseline = 10f), textFontSizePx = 16f)
        val textDescent = fixed.heightAt(16f) - fixed.ascentAt(16f)
        assertEquals(16f, textDescent - deep.baselineShift * 16f, 0.01f)
    }
}
