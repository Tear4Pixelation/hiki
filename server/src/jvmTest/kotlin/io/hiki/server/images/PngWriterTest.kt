package io.hiki.server.images

import java.io.ByteArrayInputStream
import java.util.zip.Inflater
import javax.imageio.ImageIO
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The server's own PNG encoder against independent decoders (the JDK's `Inflater` and `ImageIO`, in the test only): every
 * pixel comes back exactly, transparent pixels as transparent black.
 */
class PngWriterTest {
    private fun decodeArgb(png: ByteArray): IntArray {
        val image = ImageIO.read(ByteArrayInputStream(png))
        assertEquals(256, image.width)
        assertEquals(256, image.height)
        return image.getRGB(0, 0, 256, 256, null, 0, 256)
    }

    @Test
    fun everyPixelRoundTrips() {
        val random = Random(7)
        val expected = IntArray(256 * 256) { index ->
            when {
                index % 97 == 0 -> 0 // transparent
                index / 256 < 64 -> random.nextInt() or (0xFF shl 24) // noise rows
                index / 256 < 128 -> (0x80 shl 24) or (index * 31) // half transparent ramps
                else -> if ((index % 256) / 16 % 2 == 0) IconFixtures.RED else IconFixtures.BLUE // stripes
            }
        }
        val png = assertIs<ImageUpload.Accepted>(normalizeImage(io.hiki.core.accounts.IconUploadFormat.encode(expected))).png
        val decoded = decodeArgb(png)
        for (index in expected.indices) {
            val wanted = if (expected[index] ushr 24 == 0) 0 else expected[index]
            assertEquals(wanted, decoded[index], "pixel $index")
        }
    }

    @Test
    fun fullyTransparentPixelsLoseTheirColour() {
        val upload = IconFixtures.upload { x, _ -> if (x < 128) 0x00ABCDEF else IconFixtures.BLUE }
        val decoded = decodeArgb(assertIs<ImageUpload.Accepted>(normalizeImage(upload)).png)
        assertEquals(0, decoded[0])
        assertEquals(IconFixtures.BLUE, decoded[200])
    }

    @Test
    fun deflateRoundTripsAnyBytes() {
        val random = Random(11)
        val inputs = listOf(
            ByteArray(0), ByteArray(1) { 42 }, ByteArray(100_000), ByteArray(70_000) { random.nextInt().toByte() },
            ByteArray(200_000) { index -> (index % 251).toByte() }, "abcabcabcabcabd".repeat(5_000).encodeToByteArray(),
        )
        for (input in inputs) {
            val inflater = Inflater()
            inflater.setInput(Deflate.zlib(input))
            val output = ByteArray(input.size + 16)
            var total = 0
            while (!inflater.finished()) {
                val read = inflater.inflate(output, total, output.size - total)
                if (read == 0 && (inflater.needsInput() || inflater.needsDictionary())) break
                total += read
            }
            assertTrue(inflater.finished(), "stream ends (${input.size} bytes)")
            assertEquals(input.size, total)
            assertTrue(input.contentEquals(output.copyOf(total)), "same bytes (${input.size})")
            inflater.end()
        }
    }
}
