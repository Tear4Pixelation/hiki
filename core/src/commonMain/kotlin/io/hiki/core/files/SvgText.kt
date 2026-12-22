package io.hiki.core.files

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * A font an SVG carries inside itself: an `@font-face` of a `<style>` whose `src` is a base64 `data:` URL (as
 * Excalidraw's export writes them). [family] is the `font-family` name without quotes; [bytes] the decoded file
 * (TrueType, OpenType, WOFF or WOFF2: the caller tells them apart by their header).
 */
class SvgEmbeddedFont(val family: String, val bytes: ByteArray)

/**
 * A `<text>` element of an SVG: its place in the source ([start] up to [end], exclusive), its [attributes] (entities
 * decoded) and its [content] (entities decoded, white space handled as SVG does: kept with `white-space: pre` or
 * `xml:space="preserve"`, else collapsed and trimmed). Only plain text elements are found, and Inkscape's one-line
 * text (a single plain `<tspan>`, its attributes merged in); one with other child elements (several `<tspan>`s, a
 * `<textPath>`) isn't.
 */
class SvgTextElement(val start: Int, val end: Int, val attributes: Map<String, String>, val content: String)

/**
 * What Skia's SVG renderer can't do for text (docs/images.md §9.1): it has no CSS, so it ignores `@font-face`, and it
 * gets no font manager, so a `<text>` draws nothing at all. The desktop turns each `<text>` into a `<path>` of its glyph
 * outlines before handing the drawing to Skia; these are the parts of that which need no fonts.
 *
 * Reads only what [SvgSafety.check] already allowed (it runs on files that passed it): `data:` fonts inside the file,
 * never anything from elsewhere. Bounded: at most [MAX_FONTS] fonts, [MAX_FONT_BYTES] each and [MAX_TOTAL_FONT_BYTES]
 * in all; base64 that doesn't decode is skipped.
 */
object SvgText {
    const val MAX_FONTS = 64
    const val MAX_FONT_BYTES = 8 * 1024 * 1024
    const val MAX_TOTAL_FONT_BYTES = 24 * 1024 * 1024

    /** At most this many `<text>` elements are turned into outlines (a drawing with more keeps the rest as text). */
    const val MAX_TEXT_ELEMENTS = 10_000

    private val FONT_FACE = Regex("@font-face\\s*\\{([^}]*)\\}", RegexOption.IGNORE_CASE)
    private val FONT_FAMILY_DECLARATION = Regex("(?:^|[;{\\s])font-family\\s*:\\s*([^;]+)", RegexOption.IGNORE_CASE)
    private val DATA_URL = Regex("url\\(\\s*(['\"]?)\\s*data:([^,)'\"]*),([^)'\"]*)\\1\\s*\\)", RegexOption.IGNORE_CASE)
    private val TEXT_END = Regex("</\\s*(?:[A-Za-z_][\\w.-]*:)?text\\s*>")
    private val STYLE_END = Regex("</\\s*(?:[A-Za-z_][\\w.-]*:)?style\\s*>")
    private val CSS_COMMENT = Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL)
    private val SINGLE_TSPAN = Regex("\\s*<(?:[A-Za-z_][\\w.-]*:)?tspan((?:\\s[^<>]*)?)>([^<]*)</\\s*(?:[A-Za-z_][\\w.-]*:)?tspan\\s*>\\s*")

    /** Span attributes Inkscape writes that say nothing about drawing (`sodipodi:role="line"`), or must stay unique (`id`). */
    private val SPAN_ATTRIBUTES_DROPPED = setOf("id", "sodipodi:role")
    private val WHITE_SPACE_PRE = Regex("white-space\\s*:\\s*(pre|pre-wrap|break-spaces|pre-line)", RegexOption.IGNORE_CASE)

    /** The `data:` fonts of [svg]'s `<style>` elements, in source order (several may share a family). */
    fun embeddedFonts(svg: String): List<SvgEmbeddedFont> {
        val fonts = ArrayList<SvgEmbeddedFont>()
        var totalBytes = 0L
        for (css in styleContents(svg)) {
            for (face in FONT_FACE.findAll(css.replace(CSS_COMMENT, " "))) {
                if (fonts.size >= MAX_FONTS) return fonts
                val declarations = face.groupValues[1]
                val family = FONT_FAMILY_DECLARATION.find(declarations)?.groupValues?.get(1)?.let(::familyNames)?.firstOrNull() ?: continue
                val bytes = DATA_URL.findAll(declarations).firstNotNullOfOrNull { url -> fontBytes(url.groupValues[2], url.groupValues[3]) } ?: continue
                if (totalBytes + bytes.size > MAX_TOTAL_FONT_BYTES) return fonts
                totalBytes += bytes.size
                fonts += SvgEmbeddedFont(family, bytes)
            }
        }
        return fonts
    }

    /** `Excalifont, "Xiaolai", 'Segoe UI Emoji'` → its names, unquoted, in order. */
    fun familyNames(value: String): List<String> = value.split(',')
        .map { name -> name.trim().removeSurrounding("\"").removeSurrounding("'").trim() }
        .filter { it.isNotEmpty() }

    /** A `data:` URL's bytes when it is base64 and within [MAX_FONT_BYTES]; null otherwise. */
    @OptIn(ExperimentalEncodingApi::class)
    private fun fontBytes(mediaType: String, payload: String): ByteArray? {
        if (!mediaType.split(';').any { it.trim().equals("base64", ignoreCase = true) }) return null
        val compact = payload.filterNot { it.isWhitespace() }
        if (compact.isEmpty() || compact.length / 4L * 3 > MAX_FONT_BYTES + 3) return null
        val bytes = try {
            Base64.Default.decode(compact)
        } catch (failure: IllegalArgumentException) {
            return null
        }
        return bytes.takeIf { it.isNotEmpty() && it.size <= MAX_FONT_BYTES }
    }

    /** The text of each `<style>` element (CDATA unwrapped, entities decoded). */
    private fun styleContents(svg: String): List<String> {
        val styles = ArrayList<String>()
        scan(svg) { name, _, _, contentStart, contentEnd, _ ->
            if (name == "style" && contentEnd != null) {
                val raw = svg.substring(contentStart, contentEnd)
                val unwrapped = raw.replace("<![CDATA[", "").replace("]]>", "")
                styles += SvgSafety.decodeEntities(unwrapped) ?: unwrapped
            }
        }
        return styles
    }

    /** The plain `<text>` elements of [svg] (at most [MAX_TEXT_ELEMENTS]). */
    fun textElements(svg: String): List<SvgTextElement> {
        val elements = ArrayList<SvgTextElement>()
        scan(svg) { name, attributes, elementStart, contentStart, contentEnd, elementEnd ->
            if (name != "text" || contentEnd == null || elements.size >= MAX_TEXT_ELEMENTS) return@scan
            var raw = svg.substring(contentStart, contentEnd)
            var merged = attributes
            if ('<' in raw) {
                // Inkscape's one-line text: a single plain <tspan> whose position and style go over the text's. Other
                // child elements (several <tspan>s, <textPath>) are left to Skia.
                val single = SINGLE_TSPAN.matchEntire(raw) ?: return@scan
                val spanAttributes = SvgSafety.attributesOf(single.groupValues[1]) ?: return@scan
                merged = mergedSpan(attributes, spanAttributes)
                raw = single.groupValues[2]
            }
            val decoded = SvgSafety.decodeEntities(raw) ?: return@scan
            val preserve = merged["xml:space"] == "preserve" || WHITE_SPACE_PRE.containsMatchIn(merged["style"].orEmpty()) ||
                merged["white-space"]?.trim()?.startsWith("pre") == true
            val content = if (preserve) decoded.map { if (it == '\n' || it == '\r' || it == '\t') ' ' else it }.joinToString("") else collapse(decoded)
            elements += SvgTextElement(elementStart, elementEnd, merged, content)
        }
        return elements
    }

    /** A `<text>`'s [attributes] with its single `<tspan>`'s over them: the span's own win, its `style` after the text's. */
    private fun mergedSpan(attributes: Map<String, String>, span: Map<String, String>): Map<String, String> {
        val merged = LinkedHashMap(attributes)
        for ((name, value) in span) {
            if (name in SPAN_ATTRIBUTES_DROPPED) continue
            merged[name] = if (name == "style" && !attributes["style"].isNullOrBlank()) "${attributes["style"]!!.trimEnd().trimEnd(';')};$value" else value
        }
        return merged
    }

    /** [svg] with each of [elements] replaced by what [replacement] gives (null keeps it). */
    fun replace(svg: String, elements: List<SvgTextElement>, replacement: (SvgTextElement) -> String?): String {
        if (elements.isEmpty()) return svg
        val builder = StringBuilder(svg.length)
        var offset = 0
        for (element in elements.sortedBy { it.start }) {
            if (element.start < offset) continue
            val replaced = replacement(element) ?: continue
            builder.append(svg, offset, element.start).append(replaced)
            offset = element.end
        }
        builder.append(svg, offset, svg.length)
        return builder.toString()
    }

    /** `"` `&` `<` `>` escaped for an attribute value in double quotes. */
    fun escapeAttribute(value: String): String = buildString(value.length) {
        for (character in value) when (character) {
            '&' -> append("&amp;")
            '"' -> append("&quot;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            else -> append(character)
        }
    }

    private fun collapse(text: String): String = text.replace('\n', ' ').replace('\r', ' ').replace('\t', ' ')
        .replace(Regex(" {2,}"), " ").trim()

    /**
     * Walks [svg]'s elements (skipping comments, CDATA and instructions) and calls [visit] for each `<text>` and
     * `<style>` with its local name, attributes, where the element starts (its `<`), where its content starts, where its
     * content ends (its end tag; null for a self-closing one) and where the whole element ends.
     */
    private fun scan(
        svg: String,
        visit: (name: String, attributes: Map<String, String>, elementStart: Int, contentStart: Int, contentEnd: Int?, elementEnd: Int) -> Unit,
    ) {
        var offset = 0
        while (offset < svg.length) {
            val tagStart = svg.indexOf('<', offset)
            if (tagStart < 0) return
            when {
                svg.startsWith("<!--", tagStart) -> offset = svg.indexOf("-->", tagStart + 4).let { if (it < 0) return else it + 3 }
                svg.startsWith("<![CDATA[", tagStart) -> offset = svg.indexOf("]]>", tagStart + 9).let { if (it < 0) return else it + 3 }
                svg.startsWith("<!", tagStart) || svg.startsWith("<?", tagStart) || svg.startsWith("</", tagStart) ->
                    offset = svg.indexOf('>', tagStart).let { if (it < 0) return else it + 1 }
                else -> {
                    val tagEnd = SvgSafety.tagEnd(svg, tagStart) ?: return
                    var inner = svg.substring(tagStart + 1, tagEnd)
                    val selfClosing = inner.endsWith("/")
                    if (selfClosing) inner = inner.dropLast(1)
                    val nameEnd = inner.indexOfFirst { it.isWhitespace() }.let { if (it < 0) inner.length else it }
                    val name = SvgSafety.localName(inner.substring(0, nameEnd))
                    val attributes = SvgSafety.attributesOf(inner.substring(nameEnd))
                    offset = tagEnd + 1
                    if (attributes == null || name.isEmpty()) continue
                    if (name != "text" && name != "style") continue
                    if (selfClosing) {
                        visit(name, attributes, tagStart, tagEnd + 1, null, tagEnd + 1)
                        continue
                    }
                    val closing = (if (name == "text") TEXT_END else STYLE_END).find(svg, tagEnd + 1) ?: continue
                    visit(name, attributes, tagStart, tagEnd + 1, closing.range.first, closing.range.last + 1)
                    // A <style>'s CSS isn't markup; a <text>'s children are skipped with it.
                    offset = closing.range.last + 1
                }
            }
        }
    }
}
