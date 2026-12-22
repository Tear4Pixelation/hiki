package io.hiki.app.images

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * An SVG sized in millimetres without a viewBox (2026-12-21: an Inkscape A4 drawing showed as an empty corner: Skia read
 * `210mm` as 210 px while the drawing's user units are pixels on a 794 × 1123 page).
 */
@OptIn(ExperimentalTestApi::class)
class SvgMillimetreSizeTest {
    private val inkscapeA4 = """<?xml version="1.0" encoding="UTF-8" standalone="no"?>
<svg width="210mm" height="297mm" version="1.1" xmlns="http://www.w3.org/2000/svg"
   xmlns:inkscape="http://www.inkscape.org/namespaces/inkscape">
  <rect x="400" y="600" width="300" height="300" fill="#000000" />
</svg>
"""

    @Test
    fun anA4PageInMillimetresIsDrawnWhole() = runDesktopComposeUiTest {
        val painter = assertNotNull(runBlocking { decodeSvg(inkscapeA4.encodeToByteArray(), Density(1f)) })
        assertEquals(794 to 1123, svgSize(painter, null))
        val image = rasterize(painter, 794, 1123)
        val pixels = IntArray(image.width * image.height).also { image.readPixels(it) }
        val inside = pixels[750 * image.width + 550]
        assertTrue((inside ushr 24) > 200 && (inside and 0xFFFFFF) < 0x202020, "the square at (400..700, 600..900) is drawn: ${inside.toUInt().toString(16)}")
        val outside = pixels[100 * image.width + 100]
        assertTrue((outside ushr 24) < 50, "nothing at (100, 100): ${outside.toUInt().toString(16)}")
    }
}
