package io.hiki.app.images

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import io.hiki.core.files.ImageFormat
import io.hiki.core.files.ImageInfo
import io.hiki.core.files.SvgSafety
import io.hiki.core.files.SvgText
import io.hiki.core.files.SvgVerdict
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.decodeToSvgPainter
import org.jetbrains.skia.Data
import org.jetbrains.skia.FontMgr
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Text in SVGs on the desktop (docs/images.md §9.1): Skia's SVG renderer draws no `<text>`, so [decodeSvg] turns it
 * into outlines first ([SvgTextOutlines]), with the fonts the SVG embeds (Excalidraw's WOFF2, unpacked by [Woff2]).
 *
 * The fixture (`svg/excalidraw-text.svg`) mirrors Excalidraw's export: "Hello" in `Excalifont` (embedded as WOFF2) at
 * the left, "World" anchored in the middle at x 280 in a family embedded as TrueType. Both fonts are subsets of
 * Instrument Serif (OFL).
 */
@OptIn(ExperimentalTestApi::class)
class SvgTextRenderingTest {
    private val fixture: String = javaClass.getResource("/svg/excalidraw-text.svg")!!.readText()

    private class Box(val left: Int, val top: Int, val right: Int, val bottom: Int)

    private val helloBox = Box(40, 35, 200, 75)
    private val worldBox = Box(200, 95, 360, 135)

    private fun pixelsOf(image: ImageBitmap): IntArray = IntArray(image.width * image.height).also { image.readPixels(it) }

    /** Dark or coloured opaque pixels in [box] (the background is white, the frame lies outside the boxes). */
    private fun inkIn(argb: IntArray, width: Int, box: Box): Int {
        var ink = 0
        for (y in box.top until box.bottom) for (x in box.left until box.right) {
            val pixel = argb[y * width + x]
            val brightness = ((pixel shr 16) and 0xFF) + ((pixel shr 8) and 0xFF) + (pixel and 0xFF)
            if ((pixel ushr 24) > 128 && brightness < 600) ink++
        }
        return ink
    }

    /** The middle of the ink's columns in [box]. */
    private fun inkCenterX(argb: IntArray, width: Int, box: Box): Int {
        val columns = (box.left until box.right).filter { x ->
            (box.top until box.bottom).any { y ->
                val pixel = argb[y * width + x]
                ((pixel shr 16) and 0xFF) + ((pixel shr 8) and 0xFF) + (pixel and 0xFF) < 600
            }
        }
        return (columns.first() + columns.last()) / 2
    }

    private fun drawn(svg: String): ImageBitmap {
        val painter = assertNotNull(runBlocking { decodeSvg(svg.encodeToByteArray(), Density(1f)) })
        return rasterize(painter, 400, 160)
    }

    private fun save(image: ImageBitmap, name: String) {
        val directory = File("../build/excalidraw-text-screenshots").apply { mkdirs() }
        encodeImage(image, ImageFormat.Png, 100)?.let { File(directory, name).writeBytes(it) }
    }

    @Test
    fun excalidrawTextIsDrawnWithItsEmbeddedFonts() = runDesktopComposeUiTest {
        // Before: Skia's renderer on the file as it is draws the frame but no text.
        val before = rasterize(fixture.encodeToByteArray().decodeToSvgPainter(Density(1f)), 400, 160)
        save(before, "before-desktop.png")
        val beforePixels = pixelsOf(before)
        assertTrue(inkIn(beforePixels, 400, Box(5, 5, 15, 150)) > 0, "the frame is drawn")

        val after = drawn(fixture)
        save(after, "after-desktop.png")
        val pixels = pixelsOf(after)
        assertTrue(inkIn(pixels, 400, helloBox) > 300, "Hello (WOFF2 Excalifont) is drawn")
        assertTrue(inkIn(pixels, 400, worldBox) > 300, "World (TrueType) is drawn")
        assertTrue(inkIn(pixels, 400, Box(5, 5, 15, 150)) > 0, "the frame is still drawn")
        val center = inkCenterX(pixels, 400, worldBox)
        assertTrue(center in 270..290, "text-anchor middle centres World on x 280 (at $center)")
    }

    @Test
    fun textWithoutEmbeddedFontsFallsBack() = runDesktopComposeUiTest {
        val plain = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 400 160" width="400" height="160"><rect width="400" height="160" fill="#fff"/>""" +
            """<text x="40" y="65" font-family="Nonexistent Family, sans-serif" font-size="40px" fill="#000">Hello</text>""" +
            """<text x="280" y="125" font-family="Nonexistent Family" font-size="40" text-anchor="middle">World</text></svg>"""
        val pixels = pixelsOf(drawn(plain))
        assertTrue(inkIn(pixels, 400, helloBox) > 300, "a generic family draws")
        assertTrue(inkIn(pixels, 400, worldBox) > 300, "an unknown family draws in the fallback")
    }

    @Test
    fun thePdfExportRasterisesTheText() = runDesktopComposeUiTest {
        val raster = assertNotNull(runBlocking { AppImageCodec().decode(fixture.encodeToByteArray(), ImageInfo(ImageFormat.Svg, 400, 160), maxWidth = 400) })
        assertEquals(400 to 160, raster.width to raster.height)
        assertTrue(inkIn(raster.argb, 400, helloBox) > 300)
        assertTrue(inkIn(raster.argb, 400, worldBox) > 300)
    }

    @Test
    fun theOutlinedSvgHasNoTextAndStillPassesTheChecker() = runDesktopComposeUiTest {
        val outlined = SvgTextOutlines(fallback = null).outline(fixture)
        assertTrue(SvgText.textElements(outlined).isEmpty())
        assertFalse("<text" in outlined)
        assertEquals(SvgVerdict.Safe, SvgSafety.check(outlined))
        assertTrue("""<g fill="#1e1e1e" style="white-space: pre;"><path d="M""" in outlined, outlined.substringAfter("</defs>").take(300))
        // A <text> with several child elements is left to Skia.
        val withSpan = """<svg xmlns="http://www.w3.org/2000/svg"><text x="1" y="2"><tspan>a</tspan><tspan>b</tspan></text></svg>"""
        assertEquals(withSpan, SvgTextOutlines(fallback = null).outline(withSpan))
    }

    @Test
    fun woff2IsUnpackedToAFontSkiaReads() = runDesktopComposeUiTest {
        val woff2 = SvgText.embeddedFonts(fixture).first { it.family == "Excalifont" }.bytes
        assertTrue(Woff2.isWoff2(woff2))
        assertNull(FontMgr.default.makeFromData(Data.makeFromBytes(woff2)), "Skia can't read WOFF2 itself")
        val sfnt = assertNotNull(Woff2.decode(woff2))
        val typeface = assertNotNull(FontMgr.default.makeFromData(Data.makeFromBytes(sfnt)))
        assertEquals("Instrument Serif", typeface.familyName)
        val trueType = SvgText.embeddedFonts(fixture).first { it.family == "Hiki Fixture TTF" }.bytes
        assertEquals(FontMgr.default.makeFromData(Data.makeFromBytes(trueType))!!.glyphsCount, typeface.glyphsCount)
        // Broken files give null, not an exception.
        assertNull(Woff2.decode(woff2.copyOf(60)))
        assertNull(Woff2.decode(woff2.copyOf().also { bytes -> for (index in 48 until bytes.size) bytes[index] = 0x7F }))
        assertNull(Woff2.decode(byteArrayOf(0x77, 0x4F, 0x46, 0x32)))
    }
}
