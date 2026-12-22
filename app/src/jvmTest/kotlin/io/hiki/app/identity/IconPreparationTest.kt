package io.hiki.app.identity

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runDesktopComposeUiTest
import io.hiki.app.accounts.IconCrop
import io.hiki.core.accounts.IconUploadFormat
import io.hiki.core.accounts.ImageRefusals
import io.hiki.core.accounts.SourceImages
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The app's side of deploy.md D1: the picked file is checked from its header, decoded on the device, turned upright,
 * cropped and scaled to the 256 × 256 `HIKIRGBA` upload the server accepts.
 */
@OptIn(ExperimentalTestApi::class)
class IconPreparationTest {
    private fun picture(width: Int, height: Int, paint: (x: Int, y: Int) -> Color): BufferedImage =
        BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB).apply { for (y in 0 until height) for (x in 0 until width) setRGB(x, y, paint(x, y).rgb) }

    private fun encode(image: BufferedImage, format: String): ByteArray {
        val target = if (format == "jpeg") BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_RGB).also { it.graphics.drawImage(image, 0, 0, null) } else image
        return ByteArrayOutputStream().also { ImageIO.write(target, format, it) }.toByteArray()
    }

    private fun halves(width: Int, height: Int) = picture(width, height) { x, _ -> if (x < width / 2) Color.RED else Color.BLUE }

    /** [jpeg] with an APP1 Exif segment saying orientation [orientation]. */
    private fun withExifOrientation(jpeg: ByteArray, orientation: Int): ByteArray {
        val tiff = byteArrayOf('M'.code.toByte(), 'M'.code.toByte(), 0, 42, 0, 0, 0, 8, 0, 1, 0x01, 0x12, 0, 3, 0, 0, 0, 1, 0, orientation.toByte(), 0, 0, 0, 0, 0, 0)
        val payload = "Exif\u0000\u0000".encodeToByteArray() + tiff
        val length = payload.size + 2
        return jpeg.copyOfRange(0, 2) + byteArrayOf(0xFF.toByte(), 0xE1.toByte(), (length shr 8).toByte(), length.toByte()) + payload + jpeg.copyOfRange(2, jpeg.size)
    }

    /** The upload's pixel at ([x], [y]) as `0xAARRGGBB`. */
    private fun pixelAt(upload: ByteArray, x: Int, y: Int): Int {
        val at = IconUploadFormat.HEADER_BYTES + (y * IconUploadFormat.SIZE + x) * 4
        return ((upload[at + 3].toInt() and 0xFF) shl 24) or ((upload[at].toInt() and 0xFF) shl 16) or ((upload[at + 1].toInt() and 0xFF) shl 8) or (upload[at + 2].toInt() and 0xFF)
    }

    private fun isRed(pixel: Int) = (pixel shr 16 and 0xFF) > 200 && (pixel and 0xFF) < 60
    private fun isBlue(pixel: Int) = (pixel and 0xFF) > 200 && (pixel shr 16 and 0xFF) < 60

    @Test
    fun theUploadIsTheChosenSquareAt256() = runDesktopComposeUiTest {
        val bitmap = assertNotNull(decodePickedImage(encode(halves(1200, 400), "png")))
        assertEquals(1200, bitmap.width)
        val right = prepareIconUpload(bitmap, IconCrop(800, 0, 400))
        assertEquals(IconUploadFormat.TOTAL_BYTES, right.size)
        assertTrue(IconUploadFormat.hasMagic(right))
        assertEquals(256, ((right[8].toInt() and 0xFF) shl 8) or (right[9].toInt() and 0xFF))
        assertTrue(isBlue(pixelAt(right, 10, 10)) && isBlue(pixelAt(right, 245, 245)), "the right square is all blue")
        val middle = prepareIconUpload(bitmap, IconCrop(400, 0, 400))
        assertTrue(isRed(pixelAt(middle, 10, 128)) && isBlue(pixelAt(middle, 245, 128)), "the middle square is half and half")
        // A large square is halved first, then scaled: still exact colours away from the edge.
        val large = assertNotNull(decodePickedImage(encode(halves(4000, 2000), "png")))
        val scaled = prepareIconUpload(large, IconCrop(1000, 0, 2000))
        assertTrue(isRed(pixelAt(scaled, 20, 128)) && isBlue(pixelAt(scaled, 235, 128)))
    }

    @Test
    fun transparencyIsKeptStraight() = runDesktopComposeUiTest {
        val half = picture(300, 300) { x, _ -> if (x < 150) Color(0, 0, 0, 0) else Color(0x33, 0x66, 0x99, 0x80) }
        val upload = prepareIconUpload(assertNotNull(decodePickedImage(encode(half, "png"))), IconCrop(0, 0, 300))
        assertEquals(0, pixelAt(upload, 10, 10) ushr 24, "transparent stays transparent")
        val translucent = pixelAt(upload, 240, 128)
        assertTrue((translucent ushr 24) in 0x7C..0x84, "alpha ${translucent ushr 24}")
        assertTrue(kotlin.math.abs((translucent shr 16 and 0xFF) - 0x33) <= 3 && kotlin.math.abs((translucent and 0xFF) - 0x99) <= 3, "not premultiplied: ${translucent.toUInt().toString(16)}")
    }

    @Test
    fun aJpegIsTurnedUprightByItsExifOrientation() = runDesktopComposeUiTest {
        // 200 × 100, red left and blue right.
        val plain = encode(halves(200, 100), "jpeg")
        val expectations = mapOf(
            1 to Pair(200, "red left"),
            6 to Pair(100, "red top"), // 90° clockwise
            8 to Pair(100, "red bottom"), // 90° counter-clockwise
            3 to Pair(200, "red right"), // 180°
        )
        for ((orientation, expected) in expectations) {
            val bytes = if (orientation == 1) plain else withExifOrientation(plain, orientation)
            assertEquals(orientation, SourceImages.orientationOf(bytes))
            val upright = assertNotNull(decodePickedImage(bytes))
            assertEquals(expected.first, upright.width, "orientation $orientation width")
            // The first square of the upright picture (left, or top for a tall one), as uploaded.
            val first = prepareIconUpload(upright, IconCrop(0, 0, 100))
            val firstIsRed = when (expected.second) {
                "red left", "red top" -> true
                else -> false
            }
            assertTrue(if (firstIsRed) isRed(pixelAt(first, 128, 128)) else isBlue(pixelAt(first, 128, 128)), "orientation $orientation: ${expected.second}")
        }
    }

    /** Android's decoder leaves EXIF to the app: [uprightImage] itself, for all eight orientations. */
    @Test
    fun everyOrientationIsTurnedUpright() = runDesktopComposeUiTest {
        val stored = assertNotNull(decodeImage(encode(halves(200, 100), "png")))
        // Where the red (stored left) half ends up: on which side of the upright picture.
        val redSide = mapOf(1 to "left", 2 to "right", 3 to "right", 4 to "left", 5 to "top", 6 to "top", 7 to "bottom", 8 to "bottom")
        for ((orientation, side) in redSide) {
            val upright = uprightImage(stored, orientation)
            val swaps = orientation >= 5
            assertEquals(if (swaps) 100 else 200, upright.width, "orientation $orientation")
            val pixels = IntArray(upright.width * upright.height)
            upright.readPixels(pixels)
            fun at(x: Int, y: Int) = pixels[y * upright.width + x]
            val (redX, redY, blueX, blueY) = when (side) {
                "left" -> listOf(20, 50, 180, 50)
                "right" -> listOf(180, 50, 20, 50)
                "top" -> listOf(50, 20, 50, 180)
                else -> listOf(50, 180, 50, 20)
            }
            assertTrue(isRed(at(redX, redY)) && isBlue(at(blueX, blueY)), "orientation $orientation: red on the $side")
        }
    }

    @Test
    fun theHeaderIsCheckedBeforeDecoding() {
        val bomb = encode(picture(10, 10) { _, _ -> Color.WHITE }, "png").also { header ->
            for ((offset, value) in listOf(16 to 9000, 20 to 9000)) for (i in 0 until 4) header[offset + i] = (value ushr (24 - 8 * i)).toByte()
        }
        assertEquals(ImageRefusals.TOO_MANY_PIXELS, SourceImages.refusalOf(bomb))
        assertEquals(ImageRefusals.SVG, SourceImages.refusalOf("<svg/>".encodeToByteArray()))
        assertEquals(ImageRefusals.UNSUPPORTED_TYPE, SourceImages.refusalOf(encode(picture(4, 4) { _, _ -> Color.RED }, "gif")))
        assertEquals(ImageRefusals.TOO_LARGE, SourceImages.refusalOf(ByteArray(10), size = 2_000_000))
        assertEquals(null, SourceImages.refusalOf(encode(halves(200, 100), "jpeg")))
    }
}
