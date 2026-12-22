package io.hiki.app.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hrm.latex.renderer.Latex
import io.hiki.app.theme.HikiTheme
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * [MathFormula] draws from the shared parse in its first frame (the enter/leave flicker) and looks exactly like the
 * renderer's own `Latex`.
 */
@OptIn(ExperimentalTestApi::class)
class MathFormulaSameFrameTest {
    private val formulas = listOf(
        "x^2 + y^2 = z^2",
        "\\frac{a}{b}",
        "\\sqrt{\\alpha + \\beta}",
        "\\sum_{i=1}^{n} i = \\frac{n(n+1)}{2}",
        "\\int_0^\\infty e^{-x}\\,dx",
        "\\begin{pmatrix} 1 & 0 \\\\ 0 & 1 \\end{pmatrix}",
        "\\mathbb{R} \\to \\mathcal{F}",
    )

    @Test
    fun looksLikeTheRenderersLatex() = runComposeUiTest {
        setContent {
            HikiTheme(darkTheme = false) {
                val config = rememberMathConfig(20.sp, Color.Black)
                Column {
                    formulas.forEachIndexed { index, source ->
                        Row {
                            Box(Modifier.size(320.dp, 70.dp).background(Color.White).testTag("old-$index")) { Latex(latex = source, config = config) }
                            Box(Modifier.size(320.dp, 70.dp).background(Color.White).testTag("new-$index")) { MathFormula(source, config) }
                        }
                    }
                }
            }
        }
        waitForIdle()
        formulas.indices.forEach { index ->
            val old = onNodeWithTag("old-$index").captureToImage().toPixelMap()
            val new = onNodeWithTag("new-$index").captureToImage().toPixelMap()
            var oldInk = 0
            var different = 0
            for (x in 0 until old.width) for (y in 0 until old.height) {
                val a = old[x, y]
                val b = new[x, y]
                if (a.red < 0.5f) oldInk++
                if (abs(a.red - b.red) > 0.1f || abs(a.green - b.green) > 0.1f || abs(a.blue - b.blue) > 0.1f) different++
            }
            assertTrue(oldInk > 0, "${formulas[index]}: the old renderer drew it")
            assertTrue(different == 0, "${formulas[index]}: $different pixels differ (of $oldInk ink)")
        }
    }

    @Test
    fun isDrawnInItsFirstFrame() = runComposeUiTest {
        mainClock.autoAdvance = false
        setContent {
            HikiTheme(darkTheme = false) {
                val config = rememberMathConfig(20.sp, Color.Black)
                Box(Modifier.size(320.dp, 90.dp).background(Color.White).testTag("formula")) { MathFormula("\\frac{a}{b}", config) }
            }
        }
        mainClock.advanceTimeByFrame()
        val image = onNodeWithTag("formula").captureToImage().toPixelMap()
        var ink = 0
        for (x in 0 until image.width) for (y in 0 until image.height) if (image[x, y].red < 0.5f) ink++
        assertTrue(ink > 0, "drawn in the first frame")
    }

    /** The cause, kept visible: the renderer's own `Latex` is blank in its first frame (it parses in the background). */
    @Test
    fun theRenderersLatexIsBlankInItsFirstFrame() = runComposeUiTest {
        mainClock.autoAdvance = false
        setContent {
            HikiTheme(darkTheme = false) {
                val config = rememberMathConfig(20.sp, Color.Black)
                Box(Modifier.size(320.dp, 90.dp).background(Color.White).testTag("formula")) { Latex(latex = "\\frac{a}{b}", config = config) }
            }
        }
        mainClock.advanceTimeByFrame()
        val image = onNodeWithTag("formula").captureToImage().toPixelMap()
        var ink = 0
        for (x in 0 until image.width) for (y in 0 until image.height) if (image[x, y].red < 0.5f) ink++
        assertTrue(ink == 0, "Latex drew $ink ink pixels in its first frame")
    }
}
