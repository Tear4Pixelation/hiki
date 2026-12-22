package io.hiki.core.markdown

import io.hiki.core.files.FileId
import io.hiki.core.files.HikiFileUrl
import io.hiki.core.files.ImageRules

/** Where an image block's picture comes from (docs/images.md §2, §8). */
sealed interface ImageTarget {
    /** The Markdown target as written. */
    val raw: String

    /** An uploaded file, `hiki:file/<id>`. */
    data class File(val id: FileId) : ImageTarget {
        override val raw: String get() = HikiFileUrl.of(id)
    }

    /** An `http(s)` URL: shown as a placeholder with the link, **never loaded** (privacy). */
    data class External(val url: String) : ImageTarget {
        override val raw: String get() = url
    }

    /** Anything else (a relative path, `data:`, `file:`, a malformed `hiki:file/`): a placeholder without a link. */
    data class Other(override val raw: String) : ImageTarget

    companion object {
        fun of(raw: String): ImageTarget {
            HikiFileUrl.parse(raw)?.let { return File(it) }
            val lower = raw.lowercase()
            return if (lower.startsWith("https://") || lower.startsWith("http://")) External(raw) else Other(raw)
        }
    }
}

/**
 * One image block: `![alt](target "title"){height=480 …}` (docs/images.md §2). [height] is in dp; the width follows
 * from the aspect ratio, and an image that would be wider than the column scales down to fit, keeping the ratio. Null:
 * the natural size, capped to the column. [otherAttributes] keeps every other attribute token verbatim and in order, so a round
 * trip through [ImageMarkdown.format] loses nothing another tool wrote.
 */
data class ImageBlock(
    val alt: String,
    val target: ImageTarget,
    val title: String? = null,
    val height: Int? = null,
    val otherAttributes: List<String> = emptyList(),
)

/**
 * Parsing and writing image blocks ([BlockKind.Image]). A block is an image only when its **whole text** is one image:
 * `![alt](target)`, an optional title inside the parentheses, and an optional Pandoc/kramdown attribute list `{…}`
 * right after; no line break anywhere. Anything else is a paragraph shown as written.
 */
object ImageMarkdown {
    /** The block's image, or null if [text] isn't exactly one image. */
    fun parse(text: String): ImageBlock? {
        if (!text.startsWith("![") || text.contains('\n') || text.contains('\r')) return null
        // Alt text: up to the first unescaped `]`.
        val alt = StringBuilder()
        var offset = 2
        while (true) {
            if (offset >= text.length) return null
            val character = text[offset]
            if (character == '\\' && offset + 1 < text.length && text[offset + 1] in ESCAPABLE_IN_ALT) {
                alt.append(text[offset + 1])
                offset += 2
                continue
            }
            if (character == '[') return null
            if (character == ']') break
            alt.append(character)
            offset++
        }
        offset++ // `]`
        if (text.getOrNull(offset) != '(') return null
        offset++
        offset = skipSpaces(text, offset)
        val target: String
        if (text.getOrNull(offset) == '<') {
            val end = text.indexOf('>', offset + 1)
            if (end < 0) return null
            target = text.substring(offset + 1, end)
            if (target.contains('<')) return null
            offset = end + 1
        } else {
            val start = offset
            var depth = 0
            while (offset < text.length) {
                val character = text[offset]
                if (character.isWhitespace()) break
                if (character == '(') depth++
                if (character == ')') {
                    if (depth == 0) break
                    depth--
                }
                offset++
            }
            if (depth != 0) return null
            target = text.substring(start, offset)
        }
        if (target.isEmpty()) return null
        val afterTarget = skipSpaces(text, offset)
        var title: String? = null
        if (afterTarget > offset || text.getOrNull(afterTarget) != ')') {
            val quote = text.getOrNull(afterTarget)
            if (quote == '"' || quote == '\'') {
                val parsedTitle = StringBuilder()
                var at = afterTarget + 1
                while (true) {
                    if (at >= text.length) return null
                    val character = text[at]
                    if (character == '\\' && at + 1 < text.length && (text[at + 1] == quote || text[at + 1] == '\\')) {
                        parsedTitle.append(text[at + 1])
                        at += 2
                        continue
                    }
                    if (character == quote) break
                    parsedTitle.append(character)
                    at++
                }
                title = parsedTitle.toString()
                offset = skipSpaces(text, at + 1)
            } else {
                offset = afterTarget
            }
        }
        if (text.getOrNull(offset) != ')') return null
        offset++
        var height: Int? = null
        val others = ArrayList<String>()
        if (offset < text.length) {
            if (text[offset] != '{' || !text.endsWith("}")) return null
            val inside = text.substring(offset + 1, text.length - 1)
            if (inside.contains('{') || inside.contains('}')) return null
            for (token in inside.split(' ', '\t').filter { it.isNotEmpty() }) {
                val parsedHeight = heightOf(token)
                if (parsedHeight != null && height == null) height = parsedHeight else others += token
            }
        }
        return ImageBlock(alt.toString(), ImageTarget.of(target), title, height, others)
    }

    /** The canonical Markdown of [image]. */
    fun format(image: ImageBlock): String = buildString {
        append("![")
        for (character in image.alt.replace('\n', ' ').replace('\r', ' ')) {
            if (character in ESCAPABLE_IN_ALT) append('\\')
            append(character)
        }
        append("](")
        append(formatTarget(image.target.raw))
        image.title?.let { title ->
            append(" \"")
            append(title.replace("\\", "\\\\").replace("\"", "\\\"").replace('\n', ' '))
            append('"')
        }
        append(')')
        val attributes = buildList {
            image.height?.let { add("height=$it") }
            addAll(image.otherAttributes)
        }
        if (attributes.isNotEmpty()) append(attributes.joinToString(" ", prefix = "{", postfix = "}"))
    }

    /** A new image block of uploaded file [fileId]. */
    fun of(fileId: FileId, alt: String = "", height: Int? = null): String = format(ImageBlock(alt, ImageTarget.File(fileId), height = height))

    /** [text] with its height set to [height] dp (null: the natural size, "Reset size"); null if [text] isn't an image block. */
    fun withHeight(text: String, height: Int?): String? {
        val image = parse(text) ?: return null
        val clamped = height?.coerceIn(1, ImageRules.MAX_HEIGHT_ATTRIBUTE)
        return format(image.copy(height = clamped, otherAttributes = image.otherAttributes.filterNot { it.startsWith("height=") }))
    }

    /** [text] with its alt text replaced; null if [text] isn't an image block. */
    fun withAlt(text: String, alt: String): String? = parse(text)?.let { format(it.copy(alt = alt)) }

    /** [text] pointing at [target] instead (a replaced image, an external one attached); null if not an image block. */
    fun withTarget(text: String, target: ImageTarget): String? = parse(text)?.let { format(it.copy(target = target)) }

    private const val ESCAPABLE_IN_ALT = "\\[]"

    /** `height=480`, `height="480"` or `height=480px` within 1..[ImageRules.MAX_HEIGHT_ATTRIBUTE]; null otherwise. */
    private fun heightOf(token: String): Int? {
        if (!token.startsWith("height=")) return null
        val value = token.removePrefix("height=").removeSurrounding("\"").removeSuffix("px")
        if (value.isEmpty() || !value.all { it in '0'..'9' } || value.length > 6) return null
        return value.toInt().takeIf { it in 1..ImageRules.MAX_HEIGHT_ATTRIBUTE }
    }

    private fun formatTarget(raw: String): String {
        var depth = 0
        var balanced = true
        for (character in raw) {
            if (character == '(') depth++
            if (character == ')') {
                depth--
                if (depth < 0) balanced = false
            }
        }
        val plain = balanced && depth == 0 && raw.none { it.isWhitespace() || it == '<' || it == '>' }
        return if (plain) raw else "<${raw.replace("<", "%3C").replace(">", "%3E").replace('\n', ' ')}>"
    }

    private fun skipSpaces(text: String, from: Int): Int {
        var offset = from
        while (offset < text.length && (text[offset] == ' ' || text[offset] == '\t')) offset++
        return offset
    }
}
