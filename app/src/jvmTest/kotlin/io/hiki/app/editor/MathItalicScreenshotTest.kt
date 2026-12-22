package io.hiki.app.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The same formula in Hiki's KaTeX fonts (italics with their italic flags set) and in latex-fonts-katex's originals
 * (left to the renderer's own loader) into build/editor-screenshots/math-italic-*.png, for review against KaTeX in a
 * browser. Checks that Hiki's fonts loaded and render differently.
 */
@OptIn(ExperimentalTestApi::class)
class MathItalicScreenshotTest {
    private val outputDirectory = File("build/editor-screenshots").apply { mkdirs() }
    private val formula = "f(x) = 3x^4 - 2x^3 + \\textit{italic} + \\boldsymbol{x}"

    @Test
    fun hikiItalicsDifferFromTheOriginals() = runComposeUiTest {
        setContent {
            MathFonts.Load()
            val hikiConfig = mathConfig(32.sp, Color.Black)
            Column(Modifier.background(Color.White).padding(16.dp)) {
                MathFormula(formula, hikiConfig.copy(fontFamilies = null), Modifier.testTag("library"))
                MathFormula(formula, hikiConfig, Modifier.testTag("hiki").padding(top = 16.dp))
            }
        }
        waitUntil(timeoutMillis = 10_000) { MathFonts.families.mathBytes != null }
        // The renderer loads the originals on its own dispatcher: give it time, then let the frame settle.
        repeat(20) { Thread.sleep(100); waitForIdle() }
        val images = listOf("library", "hiki").associateWith { tag ->
            onNodeWithTag(tag).captureToImage().toAwtImage().also { image ->
                ImageIO.write(image, "png", File(outputDirectory, "math-italic-$tag.png"))
            }
        }
        val library = images.getValue("library")
        val hiki = images.getValue("hiki")
        val differs = library.width != hiki.width || library.height != hiki.height ||
            (0 until library.height).any { row -> (0 until library.width).any { column -> library.getRGB(column, row) != hiki.getRGB(column, row) } }
        assertTrue(differs, "Hiki's italics render differently from the originals (slanted once, not twice)")
    }
}
