package io.hiki.core.files

/**
 * Small synthetic SVGs shaped like what real editors export (the bug of 2026-12-01: an Excalidraw export was called
 * "not an image"). Each keeps the parts that matter to the sniffer and the safety check: the prologue before `<svg`,
 * namespaces, `<metadata>`, `<style>` with `@font-face` and `data:` fonts, comments with large payloads.
 */
object SvgFixtures {
    /** A base64 run standing in for an embedded font or scene: [length] characters, no `-->`, no `<`. */
    fun base64(length: Int): String {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        return buildString(length) { for (i in 0 until length) append(alphabet[(i * 7 + i / 64) % alphabet.length]) }
    }

    /** Excalidraw (0.17+ web app, "Export image" → SVG): `@font-face` with a `data:` woff2 font, theme filter off. */
    fun excalidraw(fontLength: Int = 2_000): String =
        """<svg version="1.1" xmlns="http://www.w3.org/2000/svg" viewBox="0 0 230.5 110" width="461" height="220">""" +
            """<!-- svg-source:excalidraw --><metadata></metadata><defs><style class="style-fonts">""" +
            "\n      @font-face { font-family: Excalifont; src: url(data:font/woff2;base64,${base64(fontLength)}); }" +
            "\n      @font-face { font-family: Nunito; src: url(\"data:font/woff2;base64,${base64(64)}\"); }" +
            "\n    </style></defs>" +
            """<rect x="0" y="0" width="230.5" height="110" fill="#ffffff"></rect>""" +
            """<g stroke-linecap="round" transform="translate(10 10) rotate(0 105.25 45)">""" +
            """<path d="M22.5 0 C80.33 0, 138.17 0, 188 0 M22.5 0 C78 0, 133.5 0, 188 0" stroke="#1e1e1e" stroke-width="1" fill="none"></path></g>""" +
            """<g transform="translate(70 42.5) rotate(0 45.25 12.5)"><text x="0" y="17.62" font-family="Excalifont, Xiaolai, Segoe UI Emoji" """ +
            """font-size="20px" fill="#1e1e1e" text-anchor="start" style="white-space: pre;" direction="ltr" dominant-baseline="alphabetic">Hello &amp; bye</text></g>""" +
            """<mask id="mask-1"><rect x="0" y="0" fill="#fff" width="10" height="10"></rect></mask><g mask="url(#mask-1)"><rect width="1" height="1"/></g></svg>"""

    /**
     * The file of the 2026-12-01 report, structure kept exactly (iPad web, excalidraw.com, "Embed scene" off): XML
     * declaration, a DOCTYPE with the external SVG 1.1 DTD, fractional width/height, a `data:` woff2 font in `<style>`,
     * dashed strokes, nested groups, text with a trailing space, and an empty `<mask></mask>` last.
     */
    fun excalidrawReported(fontLength: Int = 5_000): String =
        "<?xml version=\"1.0\" standalone=\"no\"?>\n" +
            "<!DOCTYPE svg PUBLIC \"-//W3C//DTD SVG 1.1//EN\" \"http://www.w3.org/Graphics/SVG/1.1/DTD/svg11.dtd\">\n" +
            """<svg version="1.1" xmlns="http://www.w3.org/2000/svg" viewBox="0 0 407.13999938964844 436" width="814.2799987792969" height="872">""" +
            """<!-- svg-source:excalidraw --><metadata></metadata><defs><style class="style-fonts">""" +
            "\n      @font-face { font-family: Excalifont; src: url(data:font/woff2;base64,${base64(fontLength)}); }</style></defs>" +
            """<rect x="0" y="0" width="407.13999938964844" height="436" fill="#ffffff"></rect>""" +
            """<g stroke-linecap="round" transform="translate(10 10) rotate(0 193.57 208)"><path d="M0 0 C64.52 0.5, 129.05 1, 387.14 0" stroke="#1e1e1e" stroke-width="2" fill="none"></path></g>""" +
            """<g stroke-linecap="round" transform="translate(40.5 120) rotate(0 80 0)"><path d="M0 0 C26.67 0, 53.33 0, 160 0" stroke="#1e1e1e" stroke-width="2" fill="none" stroke-dasharray="8 10"></path></g>""" +
            """<g transform="translate(60 200) rotate(0 85.4 12.5)"><text x="0" y="17.62" font-family="Excalifont, Xiaolai, sans-serif, Segoe UI Emoji" font-size="20px" fill="#1e1e1e" """ +
            """text-anchor="start" style="white-space: pre;" direction="ltr" dominant-baseline="alphabetic">Positiv geladene </text></g>""" +
            """<g><g transform="translate(200 300) rotate(0 20 20)"><path d="M0 0 C13.33 13.33, 26.67 26.67, 40 40" stroke="#1e1e1e" stroke-width="2" fill="none"></path></g>""" +
            """<g transform="translate(200 300) rotate(0 20 20)"><path d="M40 40 L30 38 L38 30" stroke="#1e1e1e" stroke-width="2" fill="none"></path></g></g>""" +
            "<mask></mask></svg>"

    /** Excalidraw with "Embed scene": the scene as a base64 payload between comments in `<metadata>`; a leading XML declaration. */
    fun excalidrawWithScene(payloadLength: Int = 300_000): String =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" + excalidraw().replace(
            "<metadata></metadata>",
            "<metadata><!-- payload-type:application/vnd.excalidraw+json --><!-- payload-version:2 --><!-- payload-start -->" +
                base64(payloadLength) + "<!-- payload-end --></metadata>",
        )

    /** Excalidraw in dark mode: the theme filter on the root. */
    fun excalidrawDark(): String =
        excalidraw().replace("""height="220">""", """height="220" filter="invert(93%) hue-rotate(180deg)">""")

    /** Inkscape (1.x "Inkscape SVG"): XML declaration, a generator comment, sodipodi/inkscape namespaces and elements. */
    val inkscape: String = """<?xml version="1.0" encoding="UTF-8" standalone="no"?>
<!-- Created with Inkscape (http://www.inkscape.org/) -->

<svg
   width="210mm"
   height="297mm"
   viewBox="0 0 210 297"
   version="1.1"
   id="svg5"
   inkscape:version="1.3 (0e150ed6c4, 2023-07-21)"
   sodipodi:docname="drawing.svg"
   xmlns:inkscape="http://www.inkscape.org/namespaces/inkscape"
   xmlns:sodipodi="http://sodipodi.sourceforge.net/DTD/sodipodi-0.dtd"
   xmlns="http://www.w3.org/2000/svg"
   xmlns:svg="http://www.w3.org/2000/svg">
  <sodipodi:namedview
     id="namedview7"
     pagecolor="#ffffff"
     inkscape:document-units="mm" />
  <defs
     id="defs2" />
  <g
     inkscape:label="Layer 1"
     inkscape:groupmode="layer"
     id="layer1">
    <rect
       style="fill:#ff0000;stroke-width:0.264583"
       id="rect1"
       width="50"
       height="30"
       x="20"
       y="20" />
  </g>
</svg>
"""

    /** Inkscape 0.92 / older tools: a DOCTYPE with an external DTD (and a BOM, as some Windows tools write). */
    val inkscapeWithDoctype: String = "﻿<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"no\"?>\n" +
        "<!DOCTYPE svg PUBLIC \"-//W3C//DTD SVG 1.1//EN\" \"http://www.w3.org/Graphics/SVG/1.1/DTD/svg11.dtd\">\n" +
        "<svg xmlns=\"http://www.w3.org/2000/svg\" xmlns:sodipodi=\"http://sodipodi.sourceforge.net/DTD/sodipodi-0.dtd\" " +
        "width=\"120\" height=\"80\" sodipodi:docname=\"old.svg\"><sodipodi:namedview id=\"base\"/><circle cx=\"60\" cy=\"40\" r=\"30\" fill=\"#00f\"/></svg>\n"

    /** Figma ("Copy as SVG" / export): no prologue, `clipPath` and `url(#…)` references, `xlink`-free. */
    val figma: String = """<svg width="24" height="24" viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg">
<g clip-path="url(#clip0_1_2)">
<path d="M12 2L2 22H22L12 2Z" fill="#0D99FF"/>
</g>
<defs>
<clipPath id="clip0_1_2">
<rect width="24" height="24" fill="white"/>
</clipPath>
</defs>
</svg>
"""

    /**
     * Adobe Illustrator ("SVG 1.1", classic): a generator comment first, then a DOCTYPE whose internal subset declares
     * namespace entities the root refers to (`&ns_svg;`), `xml:space`, and a `<style>` with classes.
     */
    val illustrator: String = """<?xml version="1.0" encoding="utf-8"?>
<!-- Generator: Adobe Illustrator 24.0.0, SVG Export Plug-In . SVG Version: 6.00 Build 0)  -->
<!DOCTYPE svg PUBLIC "-//W3C//DTD SVG 1.1//EN" "http://www.w3.org/Graphics/SVG/1.1/DTD/svg11.dtd" [
	<!ENTITY ns_svg "http://www.w3.org/2000/svg">
	<!ENTITY ns_xlink "http://www.w3.org/1999/xlink">
]>
<svg version="1.1" id="Layer_1" xmlns="&ns_svg;" xmlns:xlink="&ns_xlink;" x="0px" y="0px"
	 width="100px" height="50px" viewBox="0 0 100 50" style="enable-background:new 0 0 100 50;" xml:space="preserve">
<style type="text/css">
	.st0{fill:#E30613;}
</style>
<rect x="10" y="10" class="st0" width="80" height="30"/>
</svg>
"""

    /** Illustrator 2020+ ("Export As" SVG): a comment before the root, no DOCTYPE. */
    val illustratorModern: String = """<!-- Generator: Adobe Illustrator 27.5.0, SVG Export Plug-In . SVG Version: 6.00 Build 0)  -->
<svg version="1.1" id="Layer_1" xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink" x="0px" y="0px"
	 viewBox="0 0 64 64" style="enable-background:new 0 0 64 64;" xml:space="preserve">
<circle cx="32" cy="32" r="20"/>
</svg>
"""
}
