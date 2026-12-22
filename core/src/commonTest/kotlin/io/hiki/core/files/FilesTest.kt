package io.hiki.core.files

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** File ids, SHA-256, header sniffing, the upload checks and the SVG allowlist (docs/images.md §3, §4, §9). */
class FilesTest {
    @Test
    fun sha256MatchesTheStandardVectors() {
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", Sha256.hex(ByteArray(0)))
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", Sha256.hex("abc".encodeToByteArray()))
        assertEquals(
            "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1",
            Sha256.hex("abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq".encodeToByteArray()),
        )
        // Lengths around the padding boundary (55, 56, 64 bytes) agree with a byte-by-byte reference built from them.
        assertEquals("9f4390f8d30c2dd92ec9f095b65e2b9ae9b0a925a5258e241c9f1e910f734318", Sha256.hex(ByteArray(64) { 'a'.code.toByte() }.copyOf(55)))
        assertEquals("b35439a4ac6f0948b6d6f9e3c6af0f5f590ce20f1bde7090ef7970686ec6738a", Sha256.hex(ByteArray(56) { 'a'.code.toByte() }))
        assertEquals("ffe054fe7ae0cb6dc65c3af9b61d5209f439851db43d0ba5997337df154668eb", Sha256.hex(ByteArray(64) { 'a'.code.toByte() }))
    }

    @Test
    fun fileIdsAreBoundToBytesAndNonce() {
        val nonce = ByteArray(16) { it.toByte() }
        val bytes = "picture".encodeToByteArray()
        val id = FileIds.derive(nonce, bytes)
        assertTrue(FileId.isValid(id.value))
        assertEquals(id, FileIds.derive(nonce, bytes))
        assertTrue(FileIds.matches(id, nonce, bytes))
        assertFalse(FileIds.matches(id, nonce, "picturf".encodeToByteArray()))
        assertNotEquals(id, FileIds.derive(ByteArray(16) { 1 }, bytes))
        assertEquals(16, FileIds.newNonce().size)
        assertNotEquals(FileIds.nonceHex(FileIds.newNonce()), FileIds.nonceHex(FileIds.newNonce()))
        assertEquals(nonce.toList(), FileIds.nonceOf(FileIds.nonceHex(nonce))!!.toList())
        assertNull(FileIds.nonceOf("abc"))
    }

    @Test
    fun urlsAndReferences() {
        val id = FileId("0123456789abcdef0123456789abcdef")
        assertEquals("hiki:file/0123456789abcdef0123456789abcdef", HikiFileUrl.of(id))
        assertEquals(id, HikiFileUrl.parse(HikiFileUrl.of(id)))
        assertNull(HikiFileUrl.parse("hiki:file/0123456789ABCDEF0123456789abcdef"))
        assertNull(HikiFileUrl.parse("hiki:page/0123456789abcdef0123456789abcdef"))
        val other = FileId("ffffffffffffffffffffffffffffffff")
        val text = "![a](hiki:file/${id.value}) x hiki:file/${other.value} hiki:file/${id.value}0 hiki:file/${id.value}"
        assertEquals(listOf(id, other), FileReferences.idsIn(text).toList())
        assertTrue(FileReferences.idsIn("no files").isEmpty())
    }

    @Test
    fun sniffsEveryFormatFromItsHeader() {
        assertEquals(ImageInfo(ImageFormat.Png, 640, 480), ImageSniffer.sniff(png(640, 480)))
        assertEquals(ImageInfo(ImageFormat.Png, 2, 3, animated = true), ImageSniffer.sniff(png(2, 3, animated = true)))
        assertEquals(ImageInfo(ImageFormat.Jpeg, 1920, 1080), ImageSniffer.sniff(jpeg(1920, 1080)))
        assertEquals(ImageInfo(ImageFormat.Gif, 300, 200), ImageSniffer.sniff(gif(300, 200)))
        assertEquals(ImageInfo(ImageFormat.Gif, 300, 200, animated = true), ImageSniffer.sniff(gif(300, 200) + "!ÿ\u000BNETSCAPE2.0".encodeToByteArray()))
        assertEquals(ImageInfo(ImageFormat.WebP, 4000, 3000, animated = true), ImageSniffer.sniff(webpExtended(4000, 3000, animated = true)))
        assertEquals(ImageInfo(ImageFormat.WebP, 100, 50), ImageSniffer.sniff(webpLossless(100, 50)))
        assertEquals(ImageInfo(ImageFormat.Avif, 1024, 768), ImageSniffer.sniff(avif(1024, 768)))
        assertEquals(ImageInfo(ImageFormat.Bmp, 64, 32), ImageSniffer.sniff(bmp(64, -32)))
        assertEquals(ImageInfo(ImageFormat.Svg, 24, 12), ImageSniffer.sniff("""<?xml version="1.0"?><!-- c --><svg xmlns="http://www.w3.org/2000/svg" width="24px" height="12"/>""".encodeToByteArray()))
        assertEquals(ImageInfo(ImageFormat.Svg, 100, 40), ImageSniffer.sniff("""<svg viewBox="0 0 100 40"></svg>""".encodeToByteArray()))
        assertNull(ImageSniffer.sniff("hello".encodeToByteArray()))
        assertNull(ImageSniffer.sniff(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)))
        assertNull(ImageSniffer.sniff("<svgx/>".encodeToByteArray()))
    }

    @Test
    fun uploadChecks() {
        assertIs<ImageCheck.Ok>(ImageRules.check(png(800, 600)))
        val large = png(800, 600).copyOf(ImageRules.MAX_UPLOAD_BYTES.toInt() + 1)
        val tooLarge = assertIs<ImageCheck.TooLarge>(ImageRules.check(large))
        assertEquals(ImageInfo(ImageFormat.Png, 800, 600), tooLarge.info)
        assertIs<ImageCheck.TooManyPixels>(ImageRules.check(png(20_000, 10)))
        assertIs<ImageCheck.TooManyPixels>(ImageRules.check(png(10_000, 10_000)))
        assertEquals(ImageCheck.Unsupported, ImageRules.check("PDF".encodeToByteArray()))
        assertIs<ImageCheck.UnsafeSvg>(ImageRules.check("""<svg><script>alert(1)</script></svg>""".encodeToByteArray()))
    }

    @Test
    fun variantLadder() {
        val photo = ImageInfo(ImageFormat.Jpeg, 3000, 2000)
        assertEquals(listOf(320, 640, 1280, 2560), ImageRules.variantWidthsFor(photo))
        assertEquals(listOf(320), ImageRules.variantWidthsFor(ImageInfo(ImageFormat.Png, 500, 500)))
        assertTrue(ImageRules.variantWidthsFor(ImageInfo(ImageFormat.Gif, 3000, 2000, animated = true)).isEmpty())
        assertTrue(ImageRules.variantWidthsFor(ImageInfo(ImageFormat.Svg, 3000, 2000)).isEmpty())
        assertEquals(640, ImageRules.variantWidthFor(500, 3000))
        assertEquals(320, ImageRules.variantWidthFor(1, 3000))
        assertNull(ImageRules.variantWidthFor(2000, 2000)) // 2560 is wider than the original: load the original
        assertEquals(853, ImageRules.variantHeight(photo, 1280))
        assertTrue(ImageRules.acceptsVariant(photo, 5_000_000, 1280, ImageInfo(ImageFormat.WebP, 1280, 853), 200_000))
        assertTrue(ImageRules.acceptsVariant(photo, 5_000_000, 1280, ImageInfo(ImageFormat.WebP, 1280, 854), 200_000))
        assertFalse(ImageRules.acceptsVariant(photo, 5_000_000, 1280, ImageInfo(ImageFormat.WebP, 1280, 900), 200_000))
        assertFalse(ImageRules.acceptsVariant(photo, 5_000_000, 1000, ImageInfo(ImageFormat.WebP, 1000, 667), 200_000))
        assertFalse(ImageRules.acceptsVariant(photo, 5_000_000, 1280, ImageInfo(ImageFormat.Gif, 1280, 853), 200_000))
        assertFalse(ImageRules.acceptsVariant(photo, 100_000, 1280, ImageInfo(ImageFormat.WebP, 1280, 853), 200_000))
    }

    @Test
    fun safeSvgsPass() {
        val icon = """
            <?xml version="1.0" encoding="UTF-8"?>
            <svg xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink" viewBox="0 0 24 24">
              <defs><linearGradient id="g"><stop offset="0" stop-color="#fff"/></linearGradient></defs>
              <style><![CDATA[ .a { fill: url(#g); } ]]></style>
              <!-- a comment with <script> in it -->
              <a href="#x"><path class="a" d="M0 0h24v24H0z" fill="url(#g)" style="stroke: url( '#g' )"/></a>
              <use xlink:href="#g"/>
              <image href="data:image/png;base64,iVBORw0KGgo=" width="1" height="1"/>
              <text x="1" y="2">A &amp; B &#x263A;</text>
            </svg>
        """.trimIndent()
        assertEquals(SvgVerdict.Safe, SvgSafety.check(icon))
    }

    @Test
    fun unsafeSvgsAreRefused() {
        val unsafe = listOf(
            """<svg><script>alert(1)</script></svg>""",
            """<svg><SCRIPT>alert(1)</SCRIPT></svg>""",
            """<svg><svg:script xmlns:svg="x"/></svg>""",
            """<svg onload="alert(1)"/>""",
            """<svg><rect OnClick="x"/></svg>""",
            """<svg><a href="javascript:alert(1)"><rect/></a></svg>""",
            """<svg><a href="&#106;avascript:alert(1)"><rect/></a></svg>""",
            """<svg><a href="java&#x0A;script:alert(1)"><rect/></a></svg>""",
            """<svg><image href="https://tracker.example/pixel.png"/></svg>""",
            """<svg><image xlink:href="//tracker.example/p.png"/></svg>""",
            """<svg><image href="data:image/svg+xml;base64,PHN2Zz4="/></svg>""",
            """<svg><use href="other.svg#x"/></svg>""",
            """<svg><foreignObject><div/></foreignObject></svg>""",
            """<svg><iframe/></svg>""",
            """<svg><set attributeName="href" to="javascript:alert(1)"/></svg>""",
            """<svg><animate attributeName="xlink:href" values="x"/></svg>""",
            """<svg><style>@import url(https://x.example/a.css);</style></svg>""",
            """<svg><style>rect { fill: url(https://x.example/a.png) }</style></svg>""",
            """<svg><rect style="background:url(http://x.example/a)"/></svg>""",
            """<svg><rect fill="url(https://x.example/#g)"/></svg>""",
            """<!DOCTYPE svg [<!ENTITY a "aaaa">]><svg>&a;</svg>""",
            """<svg><rect fill="&a;"/></svg>""",
            """<?xml-stylesheet href="x.css"?><svg/>""",
            """<?xml version="1.0" encoding="ISO-8859-1"?><svg/>""",
            """<svg><rect></svg>""",
            """<svg><rect/>""",
            """<svg/><svg/>""",
            """<html><svg/></html>""",
            """<svg><style>a { b: c\75 rl(x) }</style></svg>""",
        )
        for (svg in unsafe) assertIs<SvgVerdict.Unsafe>(SvgSafety.check(svg), svg)
        assertIs<SvgVerdict.Unsafe>(SvgSafety.check(byteArrayOf('<'.code.toByte(), 's'.code.toByte(), 0xC3.toByte(), 0x28)))
    }

    // ---- Minimal headers ----

    private fun png(width: Int, height: Int, animated: Boolean = false): ByteArray {
        val bytes = ArrayList<Byte>()
        bytes += listOf(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A).map { it.toByte() }
        fun chunk(type: String, data: List<Byte>) {
            bytes += int32(data.size)
            bytes += type.encodeToByteArray().toList()
            bytes += data
            bytes += int32(0)
        }
        chunk("IHDR", int32(width) + int32(height) + listOf<Byte>(8, 6, 0, 0, 0))
        if (animated) chunk("acTL", int32(2) + int32(0))
        chunk("IDAT", listOf(0, 0))
        return bytes.toByteArray()
    }

    private fun jpeg(width: Int, height: Int): ByteArray = (
        listOf(0xFF, 0xD8, 0xFF, 0xE0, 0x00, 0x10) + List(14) { 0 } +
            listOf(0xFF, 0xC0, 0x00, 0x11, 0x08, height shr 8, height and 0xFF, width shr 8, width and 0xFF, 3) + List(9) { 0 }
        ).map { it.toByte() }.toByteArray()

    private fun gif(width: Int, height: Int): ByteArray =
        "GIF89a".encodeToByteArray() + byteArrayOf(width.toByte(), (width shr 8).toByte(), height.toByte(), (height shr 8).toByte(), 0, 0, 0)

    private fun webpExtended(width: Int, height: Int, animated: Boolean): ByteArray =
        "RIFF".encodeToByteArray() + int32Le(30) + "WEBPVP8X".encodeToByteArray() + int32Le(10) +
            byteArrayOf(if (animated) 0x02 else 0, 0, 0, 0) + int24Le(width - 1) + int24Le(height - 1)

    private fun webpLossless(width: Int, height: Int): ByteArray {
        val bits = (width - 1).toLong() or ((height - 1).toLong() shl 14)
        return "RIFF".encodeToByteArray() + int32Le(30) + "WEBPVP8L".encodeToByteArray() + int32Le(10) +
            byteArrayOf(0x2F) + int32Le(bits.toInt()) + ByteArray(5)
    }

    private fun avif(width: Int, height: Int): ByteArray =
        int32(24).toByteArray() + "ftypavif".encodeToByteArray() + int32(0).toByteArray() + "mif1avif".encodeToByteArray() +
            int32(40).toByteArray() + "meta".encodeToByteArray() + ByteArray(8) +
            int32(20).toByteArray() + "ispe".encodeToByteArray() + int32(0).toByteArray() + int32(width).toByteArray() + int32(height).toByteArray() +
            int32(20).toByteArray() + "ispe".encodeToByteArray() + int32(0).toByteArray() + int32(16).toByteArray() + int32(16).toByteArray()

    private fun bmp(width: Int, height: Int): ByteArray =
        "BM".encodeToByteArray() + ByteArray(12) + int32Le(40) + int32Le(width) + int32Le(height) + ByteArray(28)

    private fun int32(value: Int): List<Byte> = listOf((value shr 24).toByte(), (value shr 16).toByte(), (value shr 8).toByte(), value.toByte())

    private fun int32Le(value: Int): ByteArray = byteArrayOf(value.toByte(), (value shr 8).toByte(), (value shr 16).toByte(), (value shr 24).toByte())

    private fun int24Le(value: Int): ByteArray = byteArrayOf(value.toByte(), (value shr 8).toByte(), (value shr 16).toByte())
}
