package io.hiki.app.images

import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import io.hiki.core.files.ImageFormat
import io.hiki.core.files.ImageInfo
import io.hiki.core.files.ImageRules
import io.hiki.core.files.ImageSniffer
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runDesktopComposeUiTest
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The desktop's [AppImageCodec] (Skia): decoding, thumbnails, the downscale dialog's re-encoding and SVG. */
@OptIn(ExperimentalTestApi::class)
class ImageCodecTest {
    private val codec = AppImageCodec()

    /** Compose's graphics need a desktop composition registered (as in the app). */
    private fun codecTest(body: suspend () -> Unit) = runDesktopComposeUiTest { runBlocking { body() } }

    /** A [width] × [height] picture: red on the left half, blue on the right, encoded as [format]. */
    private fun picture(width: Int, height: Int, format: ImageFormat, quality: Int = 95): ByteArray {
        val bitmap = ImageBitmap(width, height)
        val canvas = Canvas(bitmap)
        canvas.drawRect(0f, 0f, width / 2f, height.toFloat(), Paint().apply { color = Color.Red })
        canvas.drawRect(width / 2f, 0f, width.toFloat(), height.toFloat(), Paint().apply { color = Color.Blue })
        return assertNotNull(encodeImage(bitmap, format, quality), "Skia encodes $format")
    }

    private fun infoOf(bytes: ByteArray): ImageInfo = assertNotNull(ImageSniffer.sniff(bytes))

    @Test
    fun decodesToPixelsForThePdf() = codecTest {
        val png = picture(40, 20, ImageFormat.Png)
        val raster = assertNotNull(codec.decode(png, infoOf(png), maxWidth = 100))
        assertEquals(40 to 20, raster.width to raster.height)
        assertEquals(0xFFFF0000.toInt(), raster.argb[0], "the first pixel is opaque red")
        assertEquals(0xFF0000FF.toInt(), raster.argb[39])
        // Narrowed to maxWidth, keeping the ratio.
        val small = assertNotNull(codec.decode(png, infoOf(png), maxWidth = 10))
        assertEquals(10 to 5, small.width to small.height)
    }

    @Test
    fun makesTheThumbnailsTheRulesAskFor() = codecTest {
        val jpeg = picture(3000, 2000, ImageFormat.Jpeg)
        val info = infoOf(jpeg)
        val widths = ImageRules.variantWidthsFor(info)
        assertEquals(listOf(320, 640, 1280, 2560), widths)
        val variants = codec.makeVariants(jpeg, info, widths)
        assertEquals(widths, variants.map { it.width })
        assertEquals(listOf(213, 427, 853, 1707), variants.map { it.height })
        assertTrue(variants.all { it.format == ImageFormat.Jpeg }, "a JPEG's thumbnails are JPEG")
        variants.forEach { variant -> assertEquals(variant.width to variant.height, infoOf(variant.bytes).let { it.width to it.height }) }
        // A PNG's are WebP (Skia writes it), keeping transparency possible.
        val png = picture(800, 400, ImageFormat.Png)
        val pngVariants = codec.makeVariants(png, infoOf(png), listOf(320, 640))
        assertEquals(listOf(ImageFormat.WebP, ImageFormat.WebP), pngVariants.map { it.format })
        assertEquals(listOf(320 to 160, 640 to 320), pngVariants.map { infoOf(it.bytes).let { info -> info.width to info.height } })
    }

    @Test
    fun downscalingWritesJpegAndKeepsPng() = codecTest {
        val jpeg = picture(4000, 3000, ImageFormat.Jpeg)
        val scaled = assertNotNull(codec.downscale(jpeg, infoOf(jpeg), edge = 1920))
        assertEquals(ImageInfo(ImageFormat.Jpeg, 1920, 1440), infoOf(scaled))
        val png = picture(3000, 1000, ImageFormat.Png)
        val scaledPng = assertNotNull(codec.downscale(png, infoOf(png), edge = 1280))
        assertEquals(ImageFormat.Png, infoOf(scaledPng).format)
        assertEquals(1280 to 427, infoOf(scaledPng).let { it.width to it.height })
        val fit = assertNotNull(codec.downscaleToFit(jpeg, infoOf(jpeg), maxBytes = ImageRules.MAX_UPLOAD_BYTES))
        assertEquals(3840, infoOf(fit).width, "the largest edge that fits")
        val tight = assertNotNull(codec.downscaleToFit(jpeg, infoOf(jpeg), maxBytes = jpeg.size.toLong()))
        assertTrue(tight.size <= jpeg.size)
    }

    @Test
    fun anSvgIsDrawnAndRasterizedForThePdf() = codecTest {
        val svg = """<svg xmlns="http://www.w3.org/2000/svg" width="120" height="60" viewBox="0 0 120 60"><rect width="120" height="60" fill="#00ff00"/></svg>""".encodeToByteArray()
        val info = ImageInfo(ImageFormat.Svg, 120, 60)
        val raster = assertNotNull(codec.decode(svg, info, maxWidth = 1000))
        assertEquals(120 to 60, raster.width to raster.height)
        assertEquals(0xFF00FF00.toInt(), raster.argb[60 * 30 + 60])
        assertEquals(emptyList(), codec.makeVariants(svg, info, listOf(320)), "an SVG gets no thumbnails")
    }
}
