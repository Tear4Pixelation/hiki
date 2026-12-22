package io.hiki.core.files

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * SVGs as editors export them (2026-12-01: an Excalidraw export from the iPad was refused as "not an image" because
 * the sniffer stopped at its DOCTYPE; behind that, its `data:` font would have been refused too).
 */
class SvgRealWorldTest {
    /** What a client does with picked bytes: normalize, then check. */
    private fun clientCheck(svg: String): ImageCheck = ImageRules.check(ImageRules.normalized(svg.encodeToByteArray()))

    @Test
    fun theReportedExcalidrawExportIsAccepted() {
        val bytes = SvgFixtures.excalidrawReported().encodeToByteArray()
        assertEquals(ImageInfo(ImageFormat.Svg, 814, 872), ImageSniffer.sniff(bytes))
        val normalized = ImageRules.normalized(bytes)
        val text = normalized.decodeToString()
        assertFalse("DOCTYPE" in text)
        assertTrue(text.startsWith("<?xml version=\"1.0\" standalone=\"no\"?>\n<svg version=\"1.1\""), text.take(80))
        assertEquals(ImageCheck.Ok(ImageInfo(ImageFormat.Svg, 814, 872)), ImageRules.check(normalized))
    }

    @Test
    fun editorExportsAreAcceptedAfterNormalizing() {
        val accepted = mapOf(
            "excalidraw" to SvgFixtures.excalidraw(),
            "excalidraw, 400 KB font" to SvgFixtures.excalidraw(400_000),
            "excalidraw with scene" to SvgFixtures.excalidrawWithScene(),
            "excalidraw dark" to SvgFixtures.excalidrawDark(),
            "inkscape" to SvgFixtures.inkscape,
            "inkscape with DOCTYPE and BOM" to SvgFixtures.inkscapeWithDoctype,
            "figma" to SvgFixtures.figma,
            "illustrator with entities" to SvgFixtures.illustrator,
            "illustrator modern" to SvgFixtures.illustratorModern,
        )
        for ((name, svg) in accepted) assertIs<ImageCheck.Ok>(clientCheck(svg), name)
        assertEquals(ImageInfo(ImageFormat.Svg, 120, 80), ImageSniffer.sniff(SvgFixtures.inkscapeWithDoctype.encodeToByteArray()))
        // Raw, its root's `&ns_svg;` hides the size (still an SVG); normalized, the size is read.
        assertEquals(ImageInfo(ImageFormat.Svg, 0, 0), ImageSniffer.sniff(SvgFixtures.illustrator.encodeToByteArray()))
        assertEquals(ImageInfo(ImageFormat.Svg, 100, 50), ImageSniffer.sniff(ImageRules.normalized(SvgFixtures.illustrator.encodeToByteArray())))
        // Illustrator's namespace entities are written out.
        val illustrator = ImageRules.normalized(SvgFixtures.illustrator.encodeToByteArray()).decodeToString()
        assertTrue("""xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink"""" in illustrator)
    }

    @Test
    fun theServerStillRefusesADoctypeItIsSent() {
        // Only clients normalize: sent as-is, the DOCTYPE is refused (as a markup reason, never "unsupported").
        val check = ImageRules.check(SvgFixtures.excalidrawReported().encodeToByteArray())
        val unsafe = assertIs<ImageCheck.UnsafeSvg>(check)
        assertEquals(UnsafeKind.Markup, unsafe.kind)
    }

    @Test
    fun dataFontsAndImagesOnlyInStyles() {
        assertEquals(SvgVerdict.Safe, SvgSafety.check("""<svg><style>@font-face { src: url('data:font/woff;base64,AAAA') }</style></svg>"""))
        assertEquals(SvgVerdict.Safe, SvgSafety.check("""<svg><rect style="fill: url(#g); background: url(data:image/png;base64,AAAA)"/></svg>"""))
        val refused = listOf(
            """<svg><style>@font-face { src: url(https://fonts.example/a.woff2) }</style></svg>""",
            """<svg><style>@font-face { src: url(data:font/woff2;base64,AA) } a { b: url(//x.example/y) }</style></svg>""",
            """<svg><style>a { b: url(data:image/svg+xml;base64,PHN2Zz4=) }</style></svg>""",
            """<svg><style>a { b: url(data:text/html,hi) }</style></svg>""",
            """<svg><rect fill="url(data:font/woff2;base64,AA)"/></svg>""", // outside a style: still only url(#…)
        )
        for (svg in refused) assertEquals(UnsafeKind.External, assertIs<SvgVerdict.Unsafe>(SvgSafety.check(svg), svg).kind, svg)
    }

    @Test
    fun activeContentIsStillRefusedAfterNormalizing() {
        val withScript = SvgFixtures.excalidrawReported().replace("<mask></mask>", "<script>alert(1)</script><mask></mask>")
        assertEquals(UnsafeKind.Active, assertIs<ImageCheck.UnsafeSvg>(clientCheck(withScript)).kind)
        val withHandler = SvgFixtures.inkscapeWithDoctype.replace("<circle ", "<circle onclick=\"x()\" ")
        assertEquals(UnsafeKind.Active, assertIs<ImageCheck.UnsafeSvg>(clientCheck(withHandler)).kind)
        val withLink = SvgFixtures.figma.replace("<path ", "<image href=\"https://x.example/p.png\"/><path ")
        assertEquals(UnsafeKind.External, assertIs<ImageCheck.UnsafeSvg>(clientCheck(withLink)).kind)
    }

    @Test
    fun doctypesItMayNotDropStayAndAreRefused() {
        val kept = listOf(
            // Parameter entity, external entity, entity values with markup or references, a non-svg doctype.
            """<!DOCTYPE svg [<!ENTITY % p "x">]><svg/>""",
            """<!DOCTYPE svg [<!ENTITY e SYSTEM "file:///etc/passwd">]><svg>&e;</svg>""",
            """<!DOCTYPE svg [<!ENTITY e "<script>alert(1)</script>">]><svg>&e;</svg>""",
            """<!DOCTYPE svg [<!ENTITY a "x"><!ENTITY b "&a;&a;">]><svg>&b;</svg>""",
            """<!DOCTYPE html><svg/>""",
            """<!DOCTYPE svg [<!ELEMENT svg ANY>]><svg/>""",
        )
        for (svg in kept) {
            val bytes = svg.encodeToByteArray()
            assertSame(bytes, SvgSafety.normalize(bytes), svg)
            assertEquals(ImageFormat.Svg, ImageSniffer.sniff(bytes)?.format, svg)
            assertEquals(UnsafeKind.Markup, assertIs<ImageCheck.UnsafeSvg>(ImageRules.check(bytes), svg).kind, svg)
        }
        // A plain entity expands into what is then checked like any other markup.
        val sneaky = """<!DOCTYPE svg [<!ENTITY js "javascript:alert(1)">]><svg><a href="&js;"><rect/></a></svg>"""
        assertEquals(UnsafeKind.Active, assertIs<ImageCheck.UnsafeSvg>(clientCheck(sneaky)).kind)
    }

    @Test
    fun entityExpansionIsCapped() {
        val value = "x".repeat(2048)
        val references = "&big;".repeat(ImageRules.MAX_UPLOAD_BYTES.toInt() / 2048 + 2)
        val bomb = """<!DOCTYPE svg [<!ENTITY big "$value">]><svg><text>$references</text></svg>"""
        assertNull(SvgSafety.normalize(bomb))
    }

    @Test
    fun anythingThatStartsLikeAnSvgIsSniffedAsOne() {
        // Recognised as SVG (so the user hears the real reason), refused by the safety check.
        val strays = listOf(
            """<?xml-stylesheet href="x.css"?><svg/>""",
            """<svg xmlns="&undeclared;"><rect/></svg>""",
        )
        for (svg in strays) assertEquals(ImageFormat.Svg, ImageSniffer.sniff(svg.encodeToByteArray())?.format, svg)
        assertNull(ImageSniffer.sniff("""<!DOCTYPE html><html></html>""".encodeToByteArray()))
        assertNull(ImageSniffer.sniff("""<!DOCTYPE svg PUBLIC "unclosed""".encodeToByteArray()))
    }
}
