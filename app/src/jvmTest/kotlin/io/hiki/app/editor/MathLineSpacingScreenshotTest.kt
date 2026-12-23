package io.hiki.app.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hrm.latex.parser.LatexParser
import com.hrm.latex.renderer.LatexEditorCanvas
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertTrue

/** Several lines as the renderer spaces them (left) and with [MathLineSpacing] (right): build/editor-screenshots/math-lines-*.png. */
@OptIn(ExperimentalTestApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
class MathLineSpacingScreenshotTest {
    private val outputDirectory = File("build/editor-screenshots").apply { mkdirs() }

    private val formulas = mapOf(
        "plain" to """\begin{aligned} (a+b)^2 &= (a+b)(a+b) \\ &= a^2 + ab + ba + b^2 \\ &= a^2 + 2ab + b^2 \end{aligned}""",
        "fractions" to """\begin{aligned} x &= \frac{-b \pm \sqrt{b^2-4ac}}{2a} \\ &= \frac{-4 \pm \sqrt{16-12}}{2} \\ \int_0^1 x^2 \, dx &= \left[\frac{x^3}{3}\right]_0^1 = \frac{1}{3} \end{aligned}""",
        "breaks" to """f(x) = 3x^2 + 2 \\ g(x) = \frac{x}{2} \\ h(x) = \frac{1}{x}""",
    )

    @Test
    fun linesGetMoreRoom() = runComposeUiTest {
        setContent {
            MathFonts.Load()
            val config = mathConfig(18.sp, Color.Black)
            Column {
                for ((name, latex) in formulas) {
                    Row(Modifier.background(Color.White).padding(16.dp).testTag(name), horizontalArrangement = Arrangement.spacedBy(64.dp)) {
                        LatexEditorCanvas(children = LatexParser().parse(latex).children, modifier = Modifier.testTag("$name-before"), config = config, isDarkTheme = false)
                        MathFormula(latex, config, Modifier.testTag("$name-after"))
                    }
                }
            }
        }
        waitUntil(timeoutMillis = 10_000) { MathFonts.families.mathBytes != null }
        repeat(20) { Thread.sleep(50); waitForIdle() }
        for (name in formulas.keys) {
            ImageIO.write(onNodeWithTag(name).captureToImage().toAwtImage(), "png", File(outputDirectory, "math-lines-$name.png"))
            val before = onNodeWithTag("$name-before").fetchSemanticsNode().size
            val after = onNodeWithTag("$name-after").fetchSemanticsNode().size
            println("MATHLINES $name $before -> $after")
            assertTrue(after.height > before.height, name)
        }
    }
}
