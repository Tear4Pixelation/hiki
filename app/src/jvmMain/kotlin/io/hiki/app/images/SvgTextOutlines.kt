package io.hiki.app.images

import io.hiki.core.files.SvgText
import io.hiki.core.files.SvgTextElement
import org.jetbrains.skia.Data
import org.jetbrains.skia.Font
import org.jetbrains.skia.FontMgr
import org.jetbrains.skia.FontStyle
import org.jetbrains.skia.Path
import org.jetbrains.skia.PathVerb
import org.jetbrains.skia.Typeface
import kotlin.math.roundToLong

/**
 * Skia's SVG renderer draws no `<text>` at all (it builds its SVG DOM without a font manager, so text has no typeface;
 * measured on the desktop: not even `font-family="sans-serif"` draws), and it ignores `@font-face` (no CSS). So before
 * an SVG goes to Skia, each plain `<text>` becomes a `<path>` of its glyph outlines (docs/images.md §9.1):
 *
 * - **Fonts**, per character, from the first of: the `font-family` list's fonts embedded in the SVG
 *   ([SvgText.embeddedFonts]; WOFF2 unpacked by [Woff2]), the list's installed fonts, [fallback] (the app's Inter),
 *   then any installed font that has the character (emoji, CJK). Excalidraw's `Excalifont, Xiaolai, Segoe UI Emoji`
 *   thus draws with the Excalifont it embedded.
 * - **Layout**: one line from `x`/`y` (and `dx`/`dy`), `font-size`, `letter-spacing`, `text-anchor` (start, middle,
 *   end; flipped for `direction="rtl"`) and `dominant-baseline`; glyph advances without kerning.
 * - **Everything else** stays: the `<path>` sits in a `<g>` with the text's other attributes (`transform`, `fill`,
 *   `stroke`, `opacity`, `style`, `class`…), so it paints and inherits as the text did.
 *
 * A `<text>` with child elements (`<tspan>`) is left as it was.
 */
internal class SvgTextOutlines(private val fallback: Typeface?) {
    private val systemFonts = FontMgr.default
    private val systemMatches = HashMap<String, Typeface?>()
    private val characterMatches = HashMap<Int, Typeface?>()

    /** [svg] with its text as outlines; [svg] itself when it has no `<text>`. */
    fun outline(svg: String): String {
        if (!TEXT_START.containsMatchIn(svg)) return svg
        val elements = SvgText.textElements(svg)
        if (elements.isEmpty()) return svg
        val embedded = embeddedTypefaces(svg)
        return SvgText.replace(svg, elements) { element -> outlined(element, embedded) }
    }

    private fun embeddedTypefaces(svg: String): Map<String, List<Typeface>> {
        val typefaces = LinkedHashMap<String, MutableList<Typeface>>()
        for (font in SvgText.embeddedFonts(svg)) {
            val sfnt = if (Woff2.isWoff2(font.bytes)) Woff2.decode(font.bytes) ?: continue else font.bytes
            val typeface = try {
                systemFonts.makeFromData(Data.makeFromBytes(sfnt))
            } catch (failure: Throwable) {
                null
            } ?: continue
            typefaces.getOrPut(font.family.lowercase()) { ArrayList() } += typeface
        }
        return typefaces
    }

    private fun outlined(element: SvgTextElement, embedded: Map<String, List<Typeface>>): String {
        val attributes = element.attributes
        val style = styleDeclarations(attributes["style"])
        fun property(name: String): String? = style[name] ?: attributes[name]

        val fontSize = length(property("font-size")) ?: DEFAULT_FONT_SIZE
        val bold = property("font-weight")?.trim()?.let { it == "bold" || it == "bolder" || (it.toIntOrNull() ?: 400) >= 600 } == true
        val italic = property("font-style")?.trim()?.let { it == "italic" || it == "oblique" } == true
        val fontStyle = when {
            bold && italic -> FontStyle.BOLD_ITALIC
            bold -> FontStyle.BOLD
            italic -> FontStyle.ITALIC
            else -> FontStyle.NORMAL
        }
        val chain = typefaceChain(SvgText.familyNames(property("font-family") ?: ""), embedded, fontStyle)
        val letterSpacing = length(property("letter-spacing")) ?: 0f
        val runs = layout(element.content, chain, fontStyle, fontSize, letterSpacing)
        val width = runs.lastOrNull()?.let { it.end } ?: 0f

        val rightToLeft = property("direction")?.trim() == "rtl"
        val anchorShift = when (property("text-anchor")?.trim()) {
            "middle" -> -width / 2
            "end" -> if (rightToLeft) 0f else -width
            else -> if (rightToLeft) -width else 0f
        }
        val primary = Font(chain.firstOrNull() ?: fallback, fontSize)
        val metrics = primary.metrics
        val baselineShift = when (property("dominant-baseline")?.trim() ?: property("alignment-baseline")?.trim()) {
            "middle" -> metrics.xHeight / 2
            "central" -> -(metrics.ascent + metrics.descent) / 2
            "hanging", "text-before-edge", "text-top" -> -metrics.ascent
            "text-after-edge", "ideographic", "text-bottom" -> -metrics.descent
            "mathematical" -> metrics.xHeight / 2
            else -> 0f
        }
        val originX = (firstNumber(attributes["x"]) ?: 0f) + (firstNumber(attributes["dx"]) ?: 0f) + anchorShift
        val originY = (firstNumber(attributes["y"]) ?: 0f) + (firstNumber(attributes["dy"]) ?: 0f) + baselineShift

        val pathData = StringBuilder()
        for (run in runs) {
            val font = Font(run.typeface, fontSize)
            for (index in run.glyphs.indices) {
                val glyphPath = font.getPath(run.glyphs[index]) ?: continue
                appendPath(pathData, glyphPath, originX + run.positions[index], originY)
                glyphPath.close()
            }
        }
        val kept = attributes.filterKeys { name -> name.lowercase() !in TEXT_ATTRIBUTES }
        return buildString {
            append("<g")
            for ((name, value) in kept) append(' ').append(name).append("=\"").append(SvgText.escapeAttribute(value)).append('"')
            if (pathData.isEmpty()) {
                append("/>")
            } else {
                append("><path d=\"").append(pathData).append("\"/></g>")
            }
        }
    }

    /** The `font-family` list's typefaces (embedded first, else installed), then [fallback]. */
    private fun typefaceChain(families: List<String>, embedded: Map<String, List<Typeface>>, style: FontStyle): List<Typeface> {
        val chain = ArrayList<Typeface>()
        for (family in families) {
            val inside = embedded[family.lowercase()]
            if (inside != null) {
                chain += inside
                continue
            }
            systemMatch(family, style)?.let { chain += it }
        }
        fallback?.let { chain += it }
        return chain
    }

    private fun systemMatch(family: String, style: FontStyle): Typeface? = systemMatches.getOrPut("${family.lowercase()}/${style}") {
        try {
            systemFonts.matchFamilyStyle(family, style)
        } catch (failure: Throwable) {
            null
        }
    }

    private class Run(val typeface: Typeface, val glyphs: ShortArray, val positions: FloatArray, val end: Float)

    /** [text] split into runs of one typeface each, with each glyph's x (from 0) and the pen's position after the run. */
    private fun layout(text: String, chain: List<Typeface>, style: FontStyle, fontSize: Float, letterSpacing: Float): List<Run> {
        val runs = ArrayList<Run>()
        var pen = 0f
        val fonts = HashMap<Typeface, Font>()
        var currentTypeface: Typeface? = null
        val glyphs = ArrayList<Short>()
        val positions = ArrayList<Float>()
        fun flush() {
            val typeface = currentTypeface ?: return
            if (glyphs.isNotEmpty()) runs += Run(typeface, glyphs.toShortArray(), positions.toFloatArray(), pen)
            glyphs.clear()
            positions.clear()
        }
        var offset = 0
        while (offset < text.length) {
            val codePoint = codePointAt(text, offset)
            offset += if (codePoint >= 0x10000) 2 else 1
            val (typeface, glyph) = glyphFor(codePoint, chain, style) ?: continue
            if (typeface != currentTypeface) {
                flush()
                currentTypeface = typeface
            }
            val font = fonts.getOrPut(typeface) { Font(typeface, fontSize) }
            glyphs += glyph
            positions += pen
            pen += font.getWidths(shortArrayOf(glyph)).firstOrNull() ?: 0f
            pen += letterSpacing
        }
        flush()
        if (runs.isNotEmpty()) {
            val last = runs.removeAt(runs.lastIndex)
            runs += Run(last.typeface, last.glyphs, last.positions, pen - letterSpacing)
        }
        return runs
    }

    /** The typeface and glyph that draw [codePoint]: the chain's first with it, else an installed font, else tofu. */
    private fun glyphFor(codePoint: Int, chain: List<Typeface>, style: FontStyle): Pair<Typeface, Short>? {
        for (typeface in chain) {
            val glyph = typeface.getUTF32Glyph(codePoint)
            if (glyph.toInt() != 0) return typeface to glyph
        }
        if (codePoint < 0x20 || codePoint in 0x200B..0x200F || codePoint == 0xFEFF) return null
        val installed = characterMatches.getOrPut(codePoint) {
            try {
                systemFonts.matchFamilyStyleCharacter(null, style, null, codePoint)
            } catch (failure: Throwable) {
                null
            }
        }
        if (installed != null) {
            val glyph = installed.getUTF32Glyph(codePoint)
            if (glyph.toInt() != 0) return installed to glyph
        }
        val tofu = chain.firstOrNull() ?: return null
        return tofu to 0.toShort()
    }

    private companion object {
        const val DEFAULT_FONT_SIZE = 16f
        val TEXT_START = Regex("<(?:[A-Za-z_][\\w.-]*:)?text[\\s>/]")
        val NUMBER = Regex("^[+-]?(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][+-]?\\d+)?")

        /** What only means something to text: dropped from the `<g>` that replaces it. */
        val TEXT_ATTRIBUTES = setOf(
            "x", "y", "dx", "dy", "rotate", "textlength", "lengthadjust", "font-family", "font-size", "font-weight",
            "font-style", "font-variant", "font-stretch", "font", "text-anchor", "dominant-baseline", "alignment-baseline",
            "baseline-shift", "direction", "unicode-bidi", "writing-mode", "letter-spacing", "word-spacing", "xml:space",
            "white-space", "text-decoration", "text-rendering", "font-size-adjust", "font-kerning",
        )

        fun styleDeclarations(style: String?): Map<String, String> {
            if (style.isNullOrBlank()) return emptyMap()
            return style.split(';').mapNotNull { declaration ->
                val colon = declaration.indexOf(':')
                if (colon <= 0) null else declaration.substring(0, colon).trim().lowercase() to declaration.substring(colon + 1).trim()
            }.toMap()
        }

        /** A length in user units: `20`, `20px`, `15pt` (×4/3); null for others (`em`, `%`) or none. */
        fun length(value: String?): Float? {
            val trimmed = value?.trim() ?: return null
            val number = NUMBER.find(trimmed)?.value?.toFloatOrNull() ?: return null
            return when (trimmed.substring(NUMBER.find(trimmed)!!.value.length).trim().lowercase()) {
                "", "px" -> number
                "pt" -> number * 4f / 3f
                else -> null
            }
        }

        /** The first number of a list attribute (`x="10 20 30"` → 10). */
        fun firstNumber(value: String?): Float? = value?.trim()?.split(Regex("[\\s,]+"))?.firstOrNull()?.let { length(it) }

        fun codePointAt(text: String, offset: Int): Int {
            val high = text[offset]
            if (high.isHighSurrogate() && offset + 1 < text.length && text[offset + 1].isLowSurrogate()) {
                return 0x10000 + ((high.code - 0xD800) shl 10) + (text[offset + 1].code - 0xDC00)
            }
            return high.code
        }

        /** [path]'s segments as SVG path commands, moved by ([offsetX], [offsetY]). */
        fun appendPath(builder: StringBuilder, path: Path, offsetX: Float, offsetY: Float) {
            fun point(x: Float, y: Float) {
                builder.append(number(x + offsetX)).append(' ').append(number(y + offsetY))
            }
            for (maybeSegment in path) {
                val segment = maybeSegment ?: continue
                when (segment.verb) {
                    PathVerb.MOVE -> segment.p0?.let { builder.append('M'); point(it.x, it.y) }
                    PathVerb.LINE -> segment.p1?.let { builder.append('L'); point(it.x, it.y) }
                    PathVerb.QUAD, PathVerb.CONIC -> {
                        val control = segment.p1 ?: continue
                        val end = segment.p2 ?: continue
                        builder.append('Q'); point(control.x, control.y); builder.append(' '); point(end.x, end.y)
                    }
                    PathVerb.CUBIC -> {
                        val first = segment.p1 ?: continue
                        val second = segment.p2 ?: continue
                        val end = segment.p3 ?: continue
                        builder.append('C'); point(first.x, first.y); builder.append(' '); point(second.x, second.y); builder.append(' '); point(end.x, end.y)
                    }
                    PathVerb.CLOSE -> builder.append('Z')
                    PathVerb.DONE -> Unit
                }
            }
        }

        /** [value] with at most two decimals, no trailing zeros (`12.5`, `-3`). */
        fun number(value: Float): String {
            val hundredths = (value * 100.0).roundToLong()
            val sign = if (hundredths < 0) "-" else ""
            val magnitude = kotlin.math.abs(hundredths)
            val whole = magnitude / 100
            val fraction = magnitude % 100
            return when {
                fraction == 0L -> "$sign$whole"
                fraction % 10 == 0L -> "$sign$whole.${fraction / 10}"
                else -> "$sign$whole.${fraction.toString().padStart(2, '0')}"
            }
        }
    }
}
