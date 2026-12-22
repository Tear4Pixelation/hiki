package io.hiki.app.editor

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.sp
import io.hiki.core.text.CaretSide
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Others' carets in a line with rendered inline math (a formula's placeholder makes the line taller) are as tall as a
 * line of plain text, on its baseline, like the local caret (commit 1a9f2356); without math they span the line box.
 */
@OptIn(ExperimentalTestApi::class)
class RemoteCaretMathTest {
    @Test
    fun aCaretNextToRenderedMathIsTextSized() = runComposeUiTest {
        val style = TextStyle(fontSize = 16.sp)
        var withMath: TextLayoutResult? = null
        var plainLine: TextLayoutResult? = null
        var plain: PlainCaret? = null
        setContent {
            val measurer = rememberTextMeasurer()
            plain = rememberPlainCaret(style)
            // The formula's slot as InlineMath.placeholderStyle makes it: one character at a large font size (a fraction).
            val text = buildAnnotatedString {
                append("a ")
                withStyle(SpanStyle(fontSize = 40.sp)) { append(" ") }
                append(" b")
            }
            withMath = measurer.measure(text, style)
            plainLine = measurer.measure("a x b", style)
        }
        waitForIdle()
        val layout = withMath!!
        val caretAfterFormula = 3
        val lineHeight = layout.getLineBottom(0) - layout.getLineTop(0)
        val plainHeight = plainLine!!.let { it.getLineBottom(0) - it.getLineTop(0) }
        assertTrue(lineHeight > plainHeight + 10f, "the formula makes the line taller ($lineHeight vs $plainHeight)")

        val full = boxAt(layout, caretAfterFormula, CaretSide.Before, Offset(10f, 100f))
        assertEquals(lineHeight, full.height, 0.5f, "without math: the line box")

        val textSized = boxAt(layout, caretAfterFormula, CaretSide.Before, Offset(10f, 100f), plain)
        assertEquals(plain!!.height, textSized.height, 0.5f, "with math: as tall as plain text")
        assertEquals(full.x, textSized.x, 0.01f, "same gap")
        // On the line's baseline, as the local caret (drawMathCaret): plain text's baseline sits where the line's does.
        assertEquals(100f + layout.getLineBaseline(0), textSized.top + plain!!.baseline, 0.5f)
        assertTrue(textSized.top >= full.top && textSized.bottom <= full.bottom, "within the line")
    }
}
