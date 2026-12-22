package io.hiki.core.files

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** SVG roots sized in absolute units (2026-12-21: an Inkscape A4 drawing, `210mm` × `297mm` without a viewBox). */
class SvgRootSizeTest {
    private val inkscapeA4 = """<?xml version="1.0" encoding="UTF-8" standalone="no"?>
<svg
   width="210mm"
   height="297mm"
   version="1.1"
   xmlns="http://www.w3.org/2000/svg">
  <rect x="42" y="300" width="664" height="466" stroke-width="17" fill="#f55" />
</svg>
"""

    @Test
    fun lengthsConvertAtNinetySixPixelsPerInch() {
        assertEquals(96.0, SvgRootSize.pixels("1in"))
        assertEquals(480.0, SvgRootSize.pixels("480"))
        assertEquals(480.0, SvgRootSize.pixels(" 480px "))
        assertEquals(16.0, SvgRootSize.pixels("12pt")!!, 1e-9)
        assertEquals(793.7, SvgRootSize.pixels("210mm")!!, 0.01)
        assertEquals(37.795, SvgRootSize.pixels("1cm")!!, 0.001)
        assertNull(SvgRootSize.pixels("100%"))
        assertNull(SvgRootSize.pixels("2em"))
        assertNull(SvgRootSize.pixels("0mm"))
    }

    @Test
    fun anInkscapeA4PageIsSniffedInPixels() {
        assertEquals(ImageInfo(ImageFormat.Svg, 793, 1122), ImageSniffer.sniff(inkscapeA4.encodeToByteArray()))
    }

    @Test
    fun withoutViewBoxTheImpliedOneIsAdded() {
        val sized = SvgRootSize.withPixelSize(inkscapeA4)
        assertTrue("width=\"793.701\"" in sized, sized)
        assertTrue("height=\"1122.52\"" in sized, sized)
        assertTrue("viewBox=\"0 0 793.701 1122.52\"" in sized, sized)
        assertTrue("<rect x=\"42\" y=\"300\" width=\"664\" height=\"466\" stroke-width=\"17\"" in sized, "children untouched: $sized")
        assertEquals(SvgVerdict.Safe, SvgSafety.check(sized))
    }

    @Test
    fun anExistingViewBoxIsKept() {
        val svg = """<svg xmlns="http://www.w3.org/2000/svg" width='10cm' height="5cm" viewBox="0 0 100 50"><path d="M0 0h100"/></svg>"""
        val sized = SvgRootSize.withPixelSize(svg)
        assertEquals(
            """<svg xmlns="http://www.w3.org/2000/svg" width="377.953" height="188.976" viewBox="0 0 100 50"><path d="M0 0h100"/></svg>""",
            sized,
        )
    }

    @Test
    fun pixelAndRelativeSizesAreLeftAlone() {
        val pixels = """<svg xmlns="http://www.w3.org/2000/svg" width="400" height="300px"><path d="M0 0h1"/></svg>"""
        assertSame(pixels, SvgRootSize.withPixelSize(pixels))
        val relative = """<svg xmlns="http://www.w3.org/2000/svg" width="100%" height="20mm"><path d="M0 0h1"/></svg>"""
        assertSame(relative, SvgRootSize.withPixelSize(relative))
        val noSize = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 4 4"><path d="M0 0h1"/></svg>"""
        assertSame(noSize, SvgRootSize.withPixelSize(noSize))
    }
}
