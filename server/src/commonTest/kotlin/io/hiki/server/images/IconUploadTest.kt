package io.hiki.server.images

import io.hiki.core.accounts.IconUploadFormat
import io.hiki.core.accounts.ImageRefusals
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The upload check of deploy.md D1 on every target: only [IconUploadFormat] (`HIKIRGBA`, 256 × 256, exact length) is
 * accepted, and the stored PNG is the server's own. No image decoder runs; image files, SVG, polyglots, malformed or
 * oversized headers are refused from the first bytes and the length.
 */
class IconUploadTest {
    private fun refusal(bytes: ByteArray): String = assertIs<ImageUpload.Refused>(normalizeImage(bytes)).error

    @Test
    fun aPreparedUploadBecomesTheServersOwnPng() {
        val accepted = assertIs<ImageUpload.Accepted>(normalizeImage(IconFixtures.halves))
        val png = accepted.png
        assertContentEquals(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A), png.copyOfRange(0, 8))
        val chunks = IconFixtures.chunks(png)
        assertEquals(listOf("IHDR", "IDAT", "IEND"), chunks.map { it.first }, "only the three chunks")
        for ((name, data, storedCrc) in chunks) assertEquals(crc32(name.encodeToByteArray() + data), storedCrc, "$name CRC")
        assertEquals(256, IconFixtures.width(png))
        assertEquals(256, IconFixtures.height(png))
        assertContentEquals(byteArrayOf(8, 6, 0, 0, 0), chunks[0].second.copyOfRange(8, 13), "8-bit RGBA, no interlace")
        assertEquals(png.size, 8 + chunks.sumOf { 12 + it.second.size }, "nothing after IEND")
        assertTrue(png.size < 4_000, "two flat halves compress well (${png.size} bytes)")
        assertEquals(accepted.hash, assertIs<ImageUpload.Accepted>(normalizeImage(IconFixtures.halves)).hash, "deterministic")
    }

    @Test
    fun noisyPixelsStillFitTheLimits() {
        var seed = 12345
        val noise = IconFixtures.upload { _, _ ->
            seed = seed * 1103515245 + 12345
            seed or (0xFF shl 24)
        }
        val png = assertIs<ImageUpload.Accepted>(normalizeImage(noise)).png
        assertTrue(png.size < 300_000, "incompressible pixels stay near their raw size (${png.size} bytes)")
    }

    @Test
    fun svgIsRefusedByName() {
        assertEquals(ImageRefusals.SVG, refusal("""<svg xmlns="http://www.w3.org/2000/svg"><script>alert(1)</script></svg>""".encodeToByteArray()))
        assertEquals(ImageRefusals.SVG, refusal("﻿  <?xml version=\"1.0\"?><svg/>".encodeToByteArray()))
        assertEquals(ImageRefusals.SVG, refusal(byteArrayOf(0x1F, 0x8B.toByte(), 8, 0)), "svgz (gzip)")
        assertEquals(ImageRefusals.SVG, refusal("<html><script>alert(1)</script></html>".encodeToByteArray() + IconFixtures.halves), "HTML first")
    }

    @Test
    fun imageFilesPostedAsTheyAreAreNeverDecoded() {
        for ((label, file) in listOf(
            "PNG" to ImageFixtures.png, "JPEG" to ImageFixtures.jpegExif, "WebP" to ImageFixtures.webpLossy,
            "animated WebP" to ImageFixtures.webpAnimated, "GIF" to ImageFixtures.gif,
        )) {
            assertEquals(ImageRefusals.NOT_PREPARED, refusal(file), label)
        }
    }

    @Test
    fun wrongMagicIsRefused() {
        assertEquals(ImageRefusals.UNSUPPORTED_TYPE, refusal(ByteArray(0)))
        assertEquals(ImageRefusals.UNSUPPORTED_TYPE, refusal("hello".encodeToByteArray()))
        assertEquals(ImageRefusals.UNSUPPORTED_TYPE, refusal("HIKIRGBX".encodeToByteArray() + IconFixtures.halves.copyOfRange(8, IconFixtures.halves.size)))
        assertEquals(ImageRefusals.UNSUPPORTED_TYPE, refusal("hikirgba".encodeToByteArray() + IconFixtures.halves.copyOfRange(8, IconFixtures.halves.size)), "case matters")
        assertEquals(ImageRefusals.UNSUPPORTED_TYPE, refusal(IconFixtures.halves.copyOfRange(1, IconFixtures.halves.size)), "shifted by a byte")
    }

    @Test
    fun malformedHeadersAreRefused() {
        assertEquals(ImageRefusals.UNDECODABLE, refusal(IconUploadFormat.MAGIC), "magic only")
        assertEquals(ImageRefusals.UNDECODABLE, refusal(IconUploadFormat.MAGIC + byteArrayOf(1, 0, 1)), "header cut short")
        assertEquals(ImageRefusals.UNDECODABLE, refusal(IconFixtures.withHeader(0, 0)), "no pixels")
        assertEquals(ImageRefusals.UNDECODABLE, refusal(IconFixtures.withHeader(128, 128)), "smaller than 256 × 256")
        assertEquals(ImageRefusals.UNDECODABLE, refusal(IconFixtures.withHeader(256, 128)), "not square")
        assertEquals(ImageRefusals.UNDECODABLE, refusal(IconFixtures.withHeader(256, 256, pixelBytes = 256 * 256 * 4 - 1)), "one byte short")
        assertEquals(ImageRefusals.UNDECODABLE, refusal(IconFixtures.withHeader(256, 256, pixelBytes = 256 * 256 * 3)), "RGB, not RGBA")
    }

    @Test
    fun oversizeDimensionsAreRefusedFromTheHeader() {
        // Only the 12-byte header is sent: the size alone refuses them, nothing is allocated for the pixels.
        assertEquals(ImageRefusals.TOO_MANY_PIXELS, refusal(IconFixtures.withHeader(257, 256, pixelBytes = 0)))
        assertEquals(ImageRefusals.TOO_MANY_PIXELS, refusal(IconFixtures.withHeader(256, 4096, pixelBytes = 0)))
        assertEquals(ImageRefusals.TOO_MANY_PIXELS, refusal(IconFixtures.withHeader(65535, 65535, pixelBytes = 0)))
    }

    @Test
    fun polyglotsAreRefused() {
        val html = "<html><script>alert(1)</script></html>".encodeToByteArray()
        assertEquals(ImageRefusals.UNDECODABLE, refusal(IconFixtures.halves + html), "bytes after the pixels")
        assertEquals(ImageRefusals.UNDECODABLE, refusal(IconFixtures.halves + byteArrayOf(0)), "even one")
        assertEquals(ImageRefusals.NOT_PREPARED, refusal(ImageFixtures.png + html), "a PNG/HTML polyglot is an image file")
        assertEquals(ImageRefusals.NOT_PREPARED, refusal(ImageFixtures.jpegExif + html))
    }

    @Test
    fun tooLargeIsRefusedWithItsSize() {
        val refused = assertIs<ImageUpload.Refused>(normalizeImage(ByteArray(ImageRules.MAX_BYTES + 1)))
        assertEquals(ImageRefusals.TOO_LARGE, refused.error)
        assertEquals(ImageRules.MAX_BYTES + 1L, refused.bytes)
    }

    @Test
    fun scriptsHiddenInPixelsAreNotServedAsTheyCame() {
        // Pixels spelling out HTML: the PNG holds them only deflated and filtered, never as the uploaded bytes.
        val text = "<script>alert(document.cookie)</script>".encodeToByteArray()
        val upload = IconFixtures.withHeader(256, 256)
        for (index in IconUploadFormat.HEADER_BYTES until upload.size) upload[index] = text[index % text.size]
        val png = assertIs<ImageUpload.Accepted>(normalizeImage(upload)).png
        assertTrue("<script>" !in png.decodeToString(), "the markup is not in the served bytes")
    }
}
