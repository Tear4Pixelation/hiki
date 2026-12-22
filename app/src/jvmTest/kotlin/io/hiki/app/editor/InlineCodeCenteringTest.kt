package io.hiki.app.editor

import androidx.compose.foundation.text.BasicText
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.unit.Density
import io.hiki.app.theme.HikiTheme
import io.hiki.core.markdown.BlockKind
import io.hiki.core.markdown.InlineStyle
import io.hiki.core.markdown.TextRange
import kotlin.test.Test
import kotlin.test.assertEquals

/** Inline code's background sits centred on its glyphs (docs/editor.md §1, "Inline code"). */
@OptIn(ExperimentalTestApi::class)
class InlineCodeCenteringTest {
    @Test
    fun backgroundIsCentredOnTheCodeGlyphs() = runComposeUiTest {
        var layout: TextLayoutResult? = null
        var density: Density? = null
        setContent {
            HikiTheme(darkTheme = false) {
                val styles = rememberMarkdownStyles()
                density = LocalDensity.current
                // "ab `xcx` ab": the backticks are the padding, as in an inactive block.
                val text = buildAnnotatedString {
                    append("ab `xcx` ab")
                    addStyle(styles.spanStyleFor(InlineStyle.Code, codeBackgroundDrawn = true), 3, 8)
                    addStyle(styles.codePaddingStyle, 3, 4)
                    addStyle(styles.codePaddingStyle, 7, 8)
                }
                BasicText(text, style = styles.textStyleFor(BlockKind.Paragraph), onTextLayout = { layout = it })
            }
        }
        waitForIdle()
        val result = layout!!
        val rect = with(density!!) { inlineCodeBackgroundRects(result, listOf(TextRange(3, 8))) }.single()
        val baseline = result.getLineBaseline(0)
        val codeStart = result.getBoundingBox(4).left
        val codeEnd = result.getBoundingBox(6).right
        val leftPadding = codeStart - rect.left
        val rightPadding = rect.right - codeEnd
        // JetBrains Mono's cap height at 16 sp: 0.73 em.
        val capTop = baseline - 0.73f * 16f
        println("line ${result.getLineTop(0)}..${result.getLineBottom(0)} baseline $baseline rect $rect")
        println("padding left $leftPadding right $rightPadding; above cap height ${capTop - rect.top}, below baseline ${rect.bottom - baseline}")
        // The line is as tall as one without code (bodyLarge: 24 sp).
        assertEquals(24f, result.getLineBottom(0) - result.getLineTop(0), 0.5f)
        // 0.25 em = 4 px each side, equal.
        assertEquals(4f, leftPadding, 0.1f)
        assertEquals(leftPadding, rightPadding, 0.1f)
        // As much room above the capitals as below the baseline.
        assertEquals(capTop - rect.top, rect.bottom - baseline, 0.1f)
    }
}
