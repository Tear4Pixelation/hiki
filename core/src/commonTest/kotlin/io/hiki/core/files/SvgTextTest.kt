package io.hiki.core.files

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [SvgText]: the embedded fonts and plain `<text>` elements the desktop turns into outlines (docs/images.md §9.1). */
@OptIn(ExperimentalEncodingApi::class)
class SvgTextTest {
    private val woff2Bytes = byteArrayOf(0x77, 0x4F, 0x46, 0x32, 1, 2, 3, 4)
    private val ttfBytes = byteArrayOf(0, 1, 0, 0, 5, 6, 7, 8)

    private fun svgWithStyle(css: String): String =
        """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 10 10"><defs><style class="style-fonts">$css</style></defs><rect width="1" height="1"/></svg>"""

    @Test
    fun readsEveryFontFaceWithItsFamilyWoff2AndTtf() {
        val svg = svgWithStyle(
            "\n  @font-face { font-family: Excalifont; src: url(data:font/woff2;base64,${Base64.encode(woff2Bytes)}); }" +
                "\n  @font-face { font-family: \"Lilita One\"; src: url('data:font/ttf;base64,${Base64.encode(ttfBytes)}') format('truetype'); }" +
                "\n  @font-face { font-family: 'Xiaolai'; src: url(\"data:application/font-woff2;charset=utf-8;base64,${Base64.encode(woff2Bytes)}\"); unicode-range: U+4E00-9FFF; }",
        )
        val fonts = SvgText.embeddedFonts(svg)
        assertEquals(listOf("Excalifont", "Lilita One", "Xiaolai"), fonts.map { it.family })
        assertContentEquals(woff2Bytes, fonts[0].bytes)
        assertContentEquals(ttfBytes, fonts[1].bytes)
        assertContentEquals(woff2Bytes, fonts[2].bytes)
    }

    @Test
    fun theExcalidrawFixtureHasItsFonts() {
        val fonts = SvgText.embeddedFonts(SvgFixtures.excalidraw())
        assertEquals(listOf("Excalifont", "Nunito"), fonts.map { it.family })
    }

    @Test
    fun malformedOrNonBase64FontsAreSkipped() {
        val svg = svgWithStyle(
            "@font-face { font-family: Broken; src: url(data:font/woff2;base64,@@not*base64@@); }" +
                "@font-face { font-family: Plain; src: url(data:font/ttf,abc); }" +
                "@font-face { font-family: Empty; src: url(data:font/ttf;base64,); }" +
                "@font-face { src: url(data:font/ttf;base64,${Base64.encode(ttfBytes)}); }" + // no family
                "/* @font-face { font-family: Commented; src: url(data:font/ttf;base64,${Base64.encode(ttfBytes)}); } */" +
                "@font-face { font-family: Good; src: url(data:font/ttf;base64,${Base64.encode(ttfBytes)}); }",
        )
        assertEquals(listOf("Good"), SvgText.embeddedFonts(svg).map { it.family })
    }

    @Test
    fun aFontOverTheCapIsSkipped() {
        val tooLarge = "A".repeat((SvgText.MAX_FONT_BYTES / 3 + 2) * 4)
        val svg = svgWithStyle(
            "@font-face { font-family: Huge; src: url(data:font/ttf;base64,$tooLarge); }" +
                "@font-face { font-family: Small; src: url(data:font/ttf;base64,${Base64.encode(ttfBytes)}); }",
        )
        assertEquals(listOf("Small"), SvgText.embeddedFonts(svg).map { it.family })
    }

    @Test
    fun atMostMaxFontsAreRead() {
        val face = "@font-face { font-family: Many; src: url(data:font/ttf;base64,${Base64.encode(ttfBytes)}); }"
        assertEquals(SvgText.MAX_FONTS, SvgText.embeddedFonts(svgWithStyle(face.repeat(SvgText.MAX_FONTS + 5))).size)
    }

    @Test
    fun onlyStyleElementsAreRead() {
        val svg = """<svg xmlns="http://www.w3.org/2000/svg"><!-- <style>@font-face { font-family: Hidden; src: url(data:font/ttf;base64,${Base64.encode(ttfBytes)}); }</style> -->""" +
            """<text x="1" y="2">@font-face { font-family: Text; src: url(data:font/ttf;base64,${Base64.encode(ttfBytes)}); }</text></svg>"""
        assertEquals(emptyList(), SvgText.embeddedFonts(svg))
    }

    @Test
    fun familyListsAreSplitAndUnquoted() {
        assertEquals(listOf("Excalifont", "Xiaolai", "Segoe UI Emoji"), SvgText.familyNames("Excalifont, Xiaolai, Segoe UI Emoji"))
        assertEquals(listOf("Lilita One", "sans-serif"), SvgText.familyNames(" \"Lilita One\" ,'sans-serif', "))
    }

    @Test
    fun findsPlainTextElementsWithDecodedContent() {
        val svg = """<svg xmlns="http://www.w3.org/2000/svg"><g transform="translate(1 2)">""" +
            """<text x="0" y="17.62" font-family="Excalifont, Xiaolai" fill="#1e1e1e" style="white-space: pre;">  Fish &amp; chips  </text></g>""" +
            """<text x="5">Two
               lines   here</text>""" +
            """<text x="6"><tspan>one</tspan><tspan>two</tspan></text><text x="6"><textPath href="#p">on a path</textPath></text>""" +
            """<!-- <text>commented</text> --><svg:text xml:space="preserve" x="7">a&#x2192;b</svg:text><text/></svg>"""
        val elements = SvgText.textElements(svg)
        assertEquals(listOf("  Fish & chips  ", "Two lines here", "a→b"), elements.map { it.content })
        assertEquals("Excalifont, Xiaolai", elements[0].attributes["font-family"])
        assertTrue(svg.substring(elements[0].start, elements[0].end).startsWith("<text x=\"0\""))
        assertTrue(svg.substring(elements[0].start, elements[0].end).endsWith("</text>"))
        assertTrue(svg.substring(elements[2].start, elements[2].end).endsWith("</svg:text>"))
    }

    @Test
    fun replacesOnlyWhatTheReplacementGives() {
        val svg = """<svg><text x="1">a</text><rect/><text x="2">b</text></svg>"""
        val replaced = SvgText.replace(svg, SvgText.textElements(svg)) { element -> if (element.content == "a") "<g id=\"${SvgText.escapeAttribute("\"&")}\"/>" else null }
        assertEquals("""<svg><g id="&quot;&amp;"/><rect/><text x="2">b</text></svg>""", replaced)
    }

    @Test
    fun inkscapesOneLineTspanIsMergedIntoItsText() {
        val svg = """<svg xmlns="http://www.w3.org/2000/svg" xmlns:sodipodi="http://sodipodi.sourceforge.net/DTD/sodipodi-0.dtd">""" +
            """<text xml:space="preserve" style="font-size:66.3px;font-family:Inter;fill:#000000" x="236.5" y="550" id="text13">""" +
            """<tspan sodipodi:role="line" id="tspan13" x="236.51" y="550.05" style="fill:#ff0000;stroke-width:2.8">N</tspan></text></svg>"""
        val element = SvgText.textElements(svg).single()
        assertEquals("N", element.content)
        assertEquals("236.51", element.attributes["x"])
        assertEquals("550.05", element.attributes["y"])
        assertEquals("text13", element.attributes["id"])
        assertEquals(null, element.attributes["sodipodi:role"])
        assertEquals("font-size:66.3px;font-family:Inter;fill:#000000;fill:#ff0000;stroke-width:2.8", element.attributes["style"])
        assertTrue(svg.substring(element.start, element.end).endsWith("</tspan></text>"))
    }
}
