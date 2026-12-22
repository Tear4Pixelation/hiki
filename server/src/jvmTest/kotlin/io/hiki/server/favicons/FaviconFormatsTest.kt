package io.hiki.server.favicons

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The magic-number allowlist of the favicon proxy (docs/links.md §3.3): six formats in, SVG and everything else out. */
class FaviconFormatsTest {
    private fun padded(head: ByteArray) = head + ByteArray(32)

    @Test
    fun allowedFormatsAreRecognisedByTheirMagic() {
        assertEquals(FaviconFormat.Png, FaviconFormat.sniff(jdkPng(twoColourImage(4, 4))))
        assertEquals(FaviconFormat.Ico, FaviconFormat.sniff(icoOf(listOf(Triple(16, 16, jdkPng(twoColourImage(16, 16)))))))
        assertEquals(FaviconFormat.Gif, FaviconFormat.sniff(padded("GIF87a".encodeToByteArray())))
        assertEquals(FaviconFormat.Jpeg, FaviconFormat.sniff(padded(byteArrayOf(-1, -40, -1, -32))))
        assertEquals(FaviconFormat.WebP, FaviconFormat.sniff(padded("RIFF\u0000\u0000\u0000\u0000WEBPVP8 ".encodeToByteArray())))
        assertEquals(FaviconFormat.Bmp, FaviconFormat.sniff(padded("BM".encodeToByteArray() + ByteArray(12) + byteArrayOf(40, 0, 0, 0))))
        for (format in FaviconFormat.entries) assertEquals(format, FaviconFormat.ofCode(format.code))
    }

    @Test
    fun svgHtmlAndUnknownBytesAreRefused() {
        val refused = listOf(
            "<svg xmlns=\"http://www.w3.org/2000/svg\"></svg>",
            "﻿  <?xml version=\"1.0\"?><svg/>",
            "<!DOCTYPE html><html></html>",
            "<html><body>GIF89a</body></html>",
            "RIFF\u0000\u0000\u0000\u0000AVI LIST....",
            "%PDF-1.7 ..........",
            "plain text that is long enough",
        )
        for (text in refused) assertNull(FaviconFormat.sniff(text.encodeToByteArray()), text)
        assertNull(FaviconFormat.sniff(padded(byteArrayOf(0x1F, -117))), "gzip (svgz)")
        assertNull(FaviconFormat.sniff(padded(byteArrayOf(0, 0, 2, 0, 1, 0))), "a cursor, not an icon")
        assertNull(FaviconFormat.sniff(padded(byteArrayOf(0, 0, 1, 0, 0, 0))), "an icon with no images")
        assertNull(FaviconFormat.sniff("GIF89a".encodeToByteArray()), "too short to be an image")
    }
}
