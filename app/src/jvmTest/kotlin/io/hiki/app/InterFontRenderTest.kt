package io.hiki.app

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.sp
import io.hiki.app.theme.HikiTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Renders text headlessly on desktop (Skia) to prove the bundled Inter faces load and are used by the
 * theme: Inter's advance widths differ from the platform default sans, and each bundled weight is a
 * different face (wider as it gets bolder).
 */
class InterFontRenderTest {
    private val sample = "Hiki Hamburgefonstiv 0123456789"

    @Test
    fun themeTypographyUsesBundledInterWeights() {
        val widthsByLabel = mutableMapOf<String, Int>()
        val scene = ImageComposeScene(width = 100, height = 100) {
            HikiTheme(darkTheme = false) {
                val textMeasurer = rememberTextMeasurer()
                val themeFamily = MaterialTheme.typography.bodyLarge.fontFamily
                fun widthOf(family: FontFamily?, weight: FontWeight): Int =
                    textMeasurer.measure(sample, TextStyle(fontFamily = family, fontSize = 16.sp, fontWeight = weight)).size.width
                widthsByLabel["default"] = widthOf(FontFamily.Default, FontWeight.Normal)
                widthsByLabel["themeNormal"] = widthOf(themeFamily, FontWeight.Normal)
                widthsByLabel["interNormal"] = widthOf(HikiFonts.inter, FontWeight.Normal)
                widthsByLabel["interMedium"] = widthOf(HikiFonts.inter, FontWeight.Medium)
                widthsByLabel["interSemiBold"] = widthOf(HikiFonts.inter, FontWeight.SemiBold)
                widthsByLabel["interBold"] = widthOf(HikiFonts.inter, FontWeight.Bold)
            }
        }
        try {
            scene.render().close()
        } finally {
            scene.close()
        }
        val interNormal = widthsByLabel.getValue("interNormal")
        assertEquals(interNormal, widthsByLabel.getValue("themeNormal"), "theme typography is not Inter: $widthsByLabel")
        assertNotEquals(widthsByLabel.getValue("default"), interNormal, "Inter did not load: $widthsByLabel")
        val weightWidths = listOf("interNormal", "interMedium", "interSemiBold", "interBold").map(widthsByLabel::getValue)
        assertTrue(weightWidths.zipWithNext().all { (lighter, bolder) -> bolder > lighter }, "weights are not distinct faces: $widthsByLabel")
    }
}
