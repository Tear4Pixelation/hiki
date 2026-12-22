package io.hiki.core.files

/**
 * [SvgSafety.check]'s answer. [Unsafe.reason] names the part that was refused (for logs, and shortened in the user's
 * message); [Unsafe.kind] picks the message the user sees ("has scripts", "loads from outside", "markup can't be checked").
 */
sealed interface SvgVerdict {
    data object Safe : SvgVerdict

    data class Unsafe(val reason: String, val kind: UnsafeKind = UnsafeKind.Markup) : SvgVerdict
}

/** Why an SVG was refused, for the user's message. */
enum class UnsafeKind {
    /** Something that could run: a script, an event handler, a `javascript:` URL, an embedding element. */
    Active,

    /** Something loaded from elsewhere: a link, a `url(…)` or `@import` that is not inside the file. */
    External,

    /** Markup the checker can't vouch for: malformed, not UTF-8, a declaration it doesn't drop, a stray instruction. */
    Markup,
}

/**
 * The SVG allowlist checker (docs/images.md §9), run by the clients before an upload (to explain) and by the server on
 * it (to enforce). An SVG is only ever an image: anything that could run, load from elsewhere or blow up a parser is
 * **refused**. The one rewrite is the client's [normalize] before the check: it drops a `<!DOCTYPE` (which editors such
 * as Excalidraw, Illustrator and older Inkscape write) so the file the server checks and stores has none.
 *
 * Refused: `<script>`, `<foreignObject>` and other embedding elements; `<animate>`/`<set>` aimed at `href`; any `on…`
 * attribute; `javascript:` anywhere in an attribute; a `href` that is not `#…` or a raster `data:image/…`; `url(…)`
 * other than `url(#…)` and any `@import` in styles (in a `style` element or attribute, `url(data:…)` of a font or a
 * raster image is allowed: it is inside the file, as Excalidraw's embedded fonts are); `<!DOCTYPE`, `<!ENTITY` and
 * other declarations; processing instructions besides the leading XML declaration; an encoding other than UTF-8;
 * malformed or unbalanced markup.
 *
 * A small tokenizer of its own (no XML library): linear in the input, no entity expansion beyond the five predefined
 * entities and numeric references (which are decoded before the checks, so `&#106;avascript:` is caught).
 */
object SvgSafety {
    private val FORBIDDEN_ELEMENTS = setOf(
        "script", "foreignobject", "iframe", "embed", "object", "audio", "video", "canvas", "handler", "listener",
        "frame", "frameset", "applet", "base", "link", "meta",
    )
    private val ANIMATION_ELEMENTS = setOf("animate", "set", "animatemotion", "animatetransform", "animatecolor")
    private val SAFE_DATA_IMAGE = Regex("^data:image/(png|jpeg|jpg|gif|webp)[;,]", RegexOption.IGNORE_CASE)
    private val SAFE_DATA_IN_STYLE = Regex(
        "^data:(font/(woff2?|ttf|otf|sfnt|collection)|application/(font-woff2?|x-font-(woff|ttf|otf)|font-sfnt|vnd\\.ms-opentype)|image/(png|jpeg|jpg|gif|webp))[;,]",
        RegexOption.IGNORE_CASE,
    )
    private val URL_REFERENCE = Regex("url\\s*\\(\\s*['\"]?\\s*([^)'\"\\s]*)", RegexOption.IGNORE_CASE)
    private val ATTRIBUTE = Regex("([^\\s=/>\"']+)(?:\\s*=\\s*(\"[^\"]*\"|'[^']*'|[^\\s\"'=<>`]+))?")

    /** Checks the SVG [bytes] (UTF-8). */
    fun check(bytes: ByteArray): SvgVerdict {
        val text = try {
            bytes.decodeToString(throwOnInvalidSequence = true)
        } catch (failure: CharacterCodingException) {
            return SvgVerdict.Unsafe("not UTF-8", UnsafeKind.Markup)
        } catch (failure: IllegalArgumentException) {
            return SvgVerdict.Unsafe("not UTF-8", UnsafeKind.Markup)
        }
        return check(text)
    }

    /** Checks SVG [text]. */
    fun check(text: String): SvgVerdict {
        val openElements = ArrayList<String>()
        var sawRoot = false
        var offset = if (text.startsWith('\uFEFF')) 1 else 0
        var sawContent = false
        while (offset < text.length) {
            val tagStart = text.indexOf('<', offset)
            if (tagStart < 0) {
                textContent(text.substring(offset), openElements)?.let { return it }
                break
            }
            if (tagStart > offset) {
                val content = text.substring(offset, tagStart)
                if (openElements.isEmpty() && content.isNotBlank()) return SvgVerdict.Unsafe("text outside the root", UnsafeKind.Markup)
                textContent(content, openElements)?.let { return it }
            }
            when {
                text.startsWith("<!--", tagStart) -> {
                    val end = text.indexOf("-->", tagStart + 4)
                    if (end < 0) return SvgVerdict.Unsafe("unclosed comment", UnsafeKind.Markup)
                    offset = end + 3
                }
                text.startsWith("<![CDATA[", tagStart) -> {
                    val end = text.indexOf("]]>", tagStart + 9)
                    if (end < 0) return SvgVerdict.Unsafe("unclosed CDATA", UnsafeKind.Markup)
                    if (openElements.isEmpty()) return SvgVerdict.Unsafe("CDATA outside the root", UnsafeKind.Markup)
                    textContent(text.substring(tagStart + 9, end), openElements)?.let { return it }
                    offset = end + 3
                }
                text.startsWith("<!", tagStart) -> return SvgVerdict.Unsafe("declaration (DOCTYPE or ENTITY)", UnsafeKind.Markup)
                text.startsWith("<?", tagStart) -> {
                    val end = text.indexOf("?>", tagStart + 2)
                    if (end < 0) return SvgVerdict.Unsafe("unclosed processing instruction", UnsafeKind.Markup)
                    val instruction = text.substring(tagStart + 2, end)
                    if (sawContent || !instruction.startsWith("xml") || !(instruction.getOrNull(3)?.isWhitespace() ?: true)) {
                        return SvgVerdict.Unsafe("processing instruction", UnsafeKind.Markup)
                    }
                    val encoding = Regex("encoding\\s*=\\s*[\"']([^\"']*)[\"']").find(instruction)?.groupValues?.get(1)
                    if (encoding != null && !encoding.equals("utf-8", ignoreCase = true)) return SvgVerdict.Unsafe("encoding $encoding", UnsafeKind.Markup)
                    offset = end + 2
                }
                text.startsWith("</", tagStart) -> {
                    val end = text.indexOf('>', tagStart)
                    if (end < 0) return SvgVerdict.Unsafe("unclosed end tag", UnsafeKind.Markup)
                    val name = localName(text.substring(tagStart + 2, end).trim())
                    if (openElements.isEmpty() || openElements.last() != name) return SvgVerdict.Unsafe("unbalanced </$name>", UnsafeKind.Markup)
                    openElements.removeAt(openElements.lastIndex)
                    offset = end + 1
                }
                else -> {
                    val end = tagEnd(text, tagStart) ?: return SvgVerdict.Unsafe("unclosed tag", UnsafeKind.Markup)
                    var inner = text.substring(tagStart + 1, end)
                    val selfClosing = inner.endsWith("/")
                    if (selfClosing) inner = inner.dropLast(1)
                    val nameEnd = inner.indexOfFirst { it.isWhitespace() }.let { if (it < 0) inner.length else it }
                    val rawName = inner.substring(0, nameEnd)
                    if (rawName.isEmpty()) return SvgVerdict.Unsafe("empty tag", UnsafeKind.Markup)
                    val name = localName(rawName)
                    if (openElements.isEmpty()) {
                        if (sawRoot) return SvgVerdict.Unsafe("second root element", UnsafeKind.Markup)
                        if (name != "svg") return SvgVerdict.Unsafe("root is not svg", UnsafeKind.Markup)
                        sawRoot = true
                    }
                    if (name in FORBIDDEN_ELEMENTS) return SvgVerdict.Unsafe("element <$name>", UnsafeKind.Active)
                    val attributes = attributesOf(inner.substring(nameEnd)) ?: return SvgVerdict.Unsafe("malformed attributes of <$name>", UnsafeKind.Markup)
                    checkAttributes(name, attributes)?.let { return it }
                    if (!selfClosing) openElements += name
                    offset = end + 1
                }
            }
            sawContent = true
        }
        if (!sawRoot) return SvgVerdict.Unsafe("no svg element", UnsafeKind.Markup)
        if (openElements.isNotEmpty()) return SvgVerdict.Unsafe("unclosed <${openElements.last()}>", UnsafeKind.Markup)
        return SvgVerdict.Safe
    }

    /**
     * The attributes of a tag's inside after its name (`width="1" height='2'`), values with their entities decoded; null
     * if one is malformed. Names keep their case and prefix (`xlink:href`).
     */
    fun attributesOf(source: String): Map<String, String>? {
        val attributes = LinkedHashMap<String, String>()
        var offset = 0
        while (offset < source.length) {
            if (source[offset].isWhitespace()) {
                offset++
                continue
            }
            val match = ATTRIBUTE.matchAt(source, offset) ?: return null
            val rawValue = match.groupValues[2]
            val value = when {
                rawValue.length >= 2 && (rawValue.first() == '"' || rawValue.first() == '\'') -> rawValue.substring(1, rawValue.length - 1)
                else -> rawValue
            }
            attributes[match.groupValues[1]] = decodeEntities(value) ?: return null
            offset = match.range.last + 1
        }
        return attributes
    }

    private fun checkAttributes(element: String, attributes: Map<String, String>): SvgVerdict? {
        for ((rawName, value) in attributes) {
            val name = localName(rawName)
            val compact = value.filterNot { it.isWhitespace() || it.isISOControl() }.lowercase()
            if (name.startsWith("on")) return SvgVerdict.Unsafe("event attribute $rawName", UnsafeKind.Active)
            if ("javascript:" in compact || "vbscript:" in compact) return SvgVerdict.Unsafe("script URL in $rawName", UnsafeKind.Active)
            if (name == "href" || name == "src") {
                val target = value.trim()
                if (!target.startsWith("#") && !SAFE_DATA_IMAGE.containsMatchIn(target)) return SvgVerdict.Unsafe("external reference in $rawName", UnsafeKind.External)
            }
            if (element in ANIMATION_ELEMENTS && name == "attributename") {
                val animated = localName(value.trim())
                if (animated == "href" || animated == "src" || animated.startsWith("on")) return SvgVerdict.Unsafe("animation of $value", UnsafeKind.Active)
            }
            if (name == "style") styles(value)?.let { return it }
            else urls(value)?.let { return it }
        }
        return null
    }

    /** Text inside an element: only a `<style>`'s matters. */
    private fun textContent(content: String, openElements: List<String>): SvgVerdict? {
        if (openElements.lastOrNull() != "style") return null
        return styles(decodeEntities(content) ?: return SvgVerdict.Unsafe("malformed entity in style", UnsafeKind.Markup))
    }

    private fun styles(css: String): SvgVerdict? {
        val compact = css.lowercase()
        if ("@import" in compact) return SvgVerdict.Unsafe("@import in a style", UnsafeKind.External)
        if ("expression(" in compact.filterNot { it.isWhitespace() }) return SvgVerdict.Unsafe("expression() in a style", UnsafeKind.Active)
        if ("\\" in css) return SvgVerdict.Unsafe("escape in a style", UnsafeKind.Markup)
        return urls(css, inStyle = true)
    }

    /** The `url(…)`s of [value]: `#…` only, plus (in a style, [inStyle]) a `data:` font or raster image. */
    private fun urls(value: String, inStyle: Boolean = false): SvgVerdict? {
        for (match in URL_REFERENCE.findAll(value)) {
            val target = match.groupValues[1]
            if (target.startsWith("#") || (inStyle && SAFE_DATA_IN_STYLE.containsMatchIn(target))) continue
            val shown = if (target.length > 48) target.take(48) + "…" else target
            return SvgVerdict.Unsafe("url($shown)", UnsafeKind.External)
        }
        return null
    }

    /**
     * The SVG [bytes] without their `<!DOCTYPE` (the client runs this before [check]; the server never rewrites). An
     * external DTD (`PUBLIC "…" "…svg11.dtd"`, never fetched) is just dropped; an internal subset may only declare
     * plain general entities (`<!ENTITY ns_svg "http://…">`, as Illustrator writes), whose references are written out.
     * Anything else (parameter or external entities, values with `&`, `%`, `<` or quotes, too many or too long) leaves the bytes
     * unchanged, so [check] refuses them. Bytes without a DOCTYPE, or not UTF-8, come back unchanged.
     */
    fun normalize(bytes: ByteArray): ByteArray {
        val text = try {
            bytes.decodeToString(throwOnInvalidSequence = true)
        } catch (failure: CharacterCodingException) {
            return bytes
        } catch (failure: IllegalArgumentException) {
            return bytes
        }
        return normalize(text)?.encodeToByteArray() ?: bytes
    }

    /** [normalize] on text; null when there is nothing to drop or the DOCTYPE isn't one it may drop. */
    fun normalize(text: String): String? {
        val start = prologueEnd(text) ?: return null
        if (!text.startsWith("<!DOCTYPE", start)) return null
        val doctype = parseDoctype(text, start) ?: return null
        var rest = text.substring(doctype.end)
        if (doctype.entities.isNotEmpty()) rest = expandEntities(rest, doctype.entities) ?: return null
        // Keep the XML declaration and comments before it; drop the line break the DOCTYPE stood on.
        return text.substring(0, start) + rest.trimStart()
    }

    /** Where the prologue (a BOM, processing instructions, comments, whitespace) ends: the next `<!`/`<x`; null if cut short. */
    internal fun prologueEnd(text: String, from: Int = 0): Int? {
        var offset = if (from == 0 && text.startsWith('﻿')) 1 else from
        while (true) {
            while (offset < text.length && text[offset].isWhitespace()) offset++
            offset = when {
                text.startsWith("<?", offset) -> text.indexOf("?>", offset + 2).takeIf { it >= 0 }?.plus(2) ?: return null
                text.startsWith("<!--", offset) -> text.indexOf("-->", offset + 4).takeIf { it >= 0 }?.plus(3) ?: return null
                else -> return offset
            }
        }
    }

    /**
     * The end (after `>`) of the `<!DOCTYPE` at [start], skipping quoted ids, an internal subset `[…]` and comments in
     * it; null if unclosed. Only finds the end: whether it may be dropped is [parseDoctype]'s question.
     */
    internal fun doctypeEnd(text: String, start: Int): Int? {
        var quote: Char? = null
        var inSubset = false
        var i = start + 9
        while (i < text.length) {
            val character = text[i]
            when {
                quote != null -> if (character == quote) quote = null
                inSubset && text.startsWith("<!--", i) -> i = text.indexOf("-->", i + 4).takeIf { it >= 0 }?.plus(2) ?: return null
                character == '"' || character == '\'' -> quote = character
                character == '[' -> inSubset = true
                character == ']' -> inSubset = false
                character == '>' && !inSubset -> return i + 1
            }
            i++
        }
        return null
    }

    private class Doctype(val end: Int, val entities: Map<String, String>)

    private const val MAX_ENTITIES = 64
    private const val MAX_ENTITY_LENGTH = 2048
    private val PREDEFINED_ENTITIES = setOf("amp", "lt", "gt", "quot", "apos")
    private val ENTITY_NAME = Regex("[A-Za-z_][A-Za-z0-9._:-]*")

    /** The DOCTYPE at [start] if it is one [normalize] may drop: an optional external id, plain entities only. */
    private fun parseDoctype(text: String, start: Int): Doctype? {
        var offset = start + 9
        if (offset >= text.length || !text[offset].isWhitespace()) return null
        val entities = LinkedHashMap<String, String>()
        fun skipWhitespace() {
            while (offset < text.length && text[offset].isWhitespace()) offset++
        }
        fun quoted(): String? {
            val quote = text.getOrNull(offset)?.takeIf { it == '"' || it == '\'' } ?: return null
            val end = text.indexOf(quote, offset + 1).takeIf { it >= 0 } ?: return null
            return text.substring(offset + 1, end).also { offset = end + 1 }
        }
        skipWhitespace()
        val name = ENTITY_NAME.matchAt(text, offset) ?: return null
        if (name.value.substringAfter(':') != "svg") return null
        offset = name.range.last + 1
        skipWhitespace()
        when {
            text.startsWith("PUBLIC", offset) -> {
                offset += 6
                skipWhitespace()
                quoted() ?: return null
                skipWhitespace()
                quoted() ?: return null
            }
            text.startsWith("SYSTEM", offset) -> {
                offset += 6
                skipWhitespace()
                quoted() ?: return null
            }
        }
        skipWhitespace()
        if (text.getOrNull(offset) == '[') {
            offset++
            while (true) {
                skipWhitespace()
                when {
                    text.startsWith("]", offset) -> {
                        offset++
                        break
                    }
                    text.startsWith("<!--", offset) -> offset = text.indexOf("-->", offset + 4).takeIf { it >= 0 }?.plus(3) ?: return null
                    text.startsWith("<!ENTITY", offset) -> {
                        offset += 8
                        if (offset >= text.length || !text[offset].isWhitespace()) return null
                        skipWhitespace()
                        val entity = ENTITY_NAME.matchAt(text, offset) ?: return null // `%`: a parameter entity
                        offset = entity.range.last + 1
                        skipWhitespace()
                        val value = quoted() ?: return null // SYSTEM/PUBLIC: an external entity
                        skipWhitespace()
                        if (text.getOrNull(offset) != '>') return null
                        offset++
                        if (value.length > MAX_ENTITY_LENGTH || value.any { it == '&' || it == '%' || it == '<' || it == '"' || it == '\'' }) return null
                        if (entity.value !in PREDEFINED_ENTITIES) entities[entity.value] = value
                        if (entities.size > MAX_ENTITIES) return null
                    }
                    else -> return null
                }
            }
            skipWhitespace()
        }
        if (text.getOrNull(offset) != '>') return null
        return Doctype(offset + 1, entities)
    }

    /** [text] with `&name;` of [entities] written out; null if the result would pass the upload limit. */
    private fun expandEntities(text: String, entities: Map<String, String>): String? {
        val builder = StringBuilder(text.length)
        var offset = 0
        while (offset < text.length) {
            val ampersand = text.indexOf('&', offset)
            if (ampersand < 0) {
                builder.append(text, offset, text.length)
                break
            }
            builder.append(text, offset, ampersand)
            val semicolon = text.indexOf(';', ampersand)
            val value = if (semicolon > ampersand && semicolon - ampersand <= 64) entities[text.substring(ampersand + 1, semicolon)] else null
            if (value != null) {
                builder.append(value)
                offset = semicolon + 1
            } else {
                builder.append('&')
                offset = ampersand + 1
            }
            if (builder.length > ImageRules.MAX_UPLOAD_BYTES) return null
        }
        return builder.toString()
    }

    /** The end (`>`) of the tag starting at [start], skipping `>` inside quoted values; null if unclosed. */
    internal fun tagEnd(text: String, start: Int): Int? {
        var quote: Char? = null
        for (i in start + 1 until text.length) {
            val character = text[i]
            when {
                quote != null -> if (character == quote) quote = null
                character == '"' || character == '\'' -> quote = character
                character == '<' -> return null
                character == '>' -> return i
            }
        }
        return null
    }

    /** `svg:Script` → `script`: the name without its prefix, lowercase (SVG is case-sensitive; refusing is not). */
    internal fun localName(name: String): String = name.substringAfter(':').lowercase()

    /** The five predefined entities and numeric references decoded; null for any other `&…;` or a broken one. */
    internal fun decodeEntities(value: String): String? {
        if ('&' !in value) return value
        val builder = StringBuilder(value.length)
        var offset = 0
        while (offset < value.length) {
            val character = value[offset]
            if (character != '&') {
                builder.append(character)
                offset++
                continue
            }
            val end = value.indexOf(';', offset)
            if (end < 0 || end - offset > 12) return null
            val entity = value.substring(offset + 1, end)
            val decoded: String = when {
                entity == "amp" -> "&"
                entity == "lt" -> "<"
                entity == "gt" -> ">"
                entity == "quot" -> "\""
                entity == "apos" -> "'"
                entity.startsWith("#x") || entity.startsWith("#X") -> entity.substring(2).toIntOrNull(16)?.let(::codePointString) ?: return null
                entity.startsWith("#") -> entity.substring(1).toIntOrNull()?.let(::codePointString) ?: return null
                else -> return null
            }
            builder.append(decoded)
            offset = end + 1
        }
        return builder.toString()
    }

    private fun codePointString(codePoint: Int): String? {
        if (codePoint < 0 || codePoint > 0x10FFFF || codePoint in 0xD800..0xDFFF) return null
        if (codePoint < 0x10000) return codePoint.toChar().toString()
        val shifted = codePoint - 0x10000
        return charArrayOf((0xD800 + (shifted shr 10)).toChar(), (0xDC00 + (shifted and 0x3FF)).toChar()).concatToString()
    }
}
