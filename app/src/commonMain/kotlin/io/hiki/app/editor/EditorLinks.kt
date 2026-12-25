package io.hiki.app.editor

import io.hiki.core.embeds.InlineFormulas
import io.hiki.core.markdown.BlockKind
import io.hiki.core.markdown.InlineParser
import io.hiki.core.markdown.InlineStyle
import io.hiki.core.markdown.PageLinkInfo
import io.hiki.core.markdown.PageLinkSyntax
import io.hiki.core.markdown.TextRange
import io.hiki.core.model.PageId

/** What a link in a block's text is (docs/links.md): a page link, a web link `[text](https://…)` or a bare URL. */
enum class EditorLinkKind { Page, Web, Bare }

/**
 * One link of a block's text as the editor treats it: an atomic item ([raw] is its whole Markdown). A page link has
 * [page]; a web link and a bare URL have [url] (a bare `www.` link as written; [openUrl] adds `https://`). [label] is
 * the stored label (unescaped) of a page or web link, the URL itself for a bare one.
 */
data class EditorLink(
    val kind: EditorLinkKind,
    val raw: TextRange,
    val label: String,
    val page: PageId? = null,
    val url: String? = null,
    val custom: Boolean = false,
) {
    /** The address a web link or bare URL opens (`www.` links as `https://www.…`). */
    val openUrl: String? get() = url?.let { if (it.startsWith("www.", ignoreCase = true)) "https://$it" else it }

    fun pageLinkInfo(): PageLinkInfo? = page?.let { PageLinkInfo(it, label, custom, raw) }
}

/**
 * **Links as atomic items in the editor** (docs/links.md; the approved mockup Protiki/links/links.html): where links
 * are in a block's text, what they show, and the text edits the link UI makes (pure, tested).
 */
object EditorLinks {
    /** Every link of [text] in order: page links, web links and bare URLs (none in code, math or divider blocks). */
    fun of(text: String): List<EditorLink> {
        if (!mayHoldLinks(text)) return emptyList()
        val parsed = InlineParser.parse(text)
        if (parsed.kind.isFenced || parsed.kind == BlockKind.Divider || parsed.kind.isAtomic) return emptyList()
        val pageLinks = PageLinkSyntax.linksIn(text).map { link ->
            EditorLink(EditorLinkKind.Page, link.raw, link.label, page = link.target, custom = link.custom)
        }
        val opaque = parsed.spans.filter { it.style == InlineStyle.Code || it.style == InlineStyle.Formula || it.style == InlineStyle.Math || it.style == InlineStyle.PageLink }
            .map { it.raw }
        val webLinks = webLinksIn(text, opaque)
        val bare = bareUrlsIn(text, opaque + webLinks.map { it.raw } + imageRanges(text))
        return (pageLinks + webLinks + bare).sortedBy { it.raw.start }
    }

    /** Web links and bare URLs in [text] outside the [excluded] ranges (an inactive block's display text). */
    fun webLinksAndBareUrls(text: String, excluded: List<TextRange>): List<EditorLink> {
        if (!text.contains("http", ignoreCase = true) && !text.contains("www.", ignoreCase = true)) return emptyList()
        val webLinks = webLinksIn(text, excluded)
        return (webLinks + bareUrlsIn(text, excluded + webLinks.map { it.raw } + imageRanges(text))).sortedBy { it.raw.start }
    }

    private fun mayHoldLinks(text: String): Boolean =
        text.contains("hiki:page/") || text.contains("http", ignoreCase = true) || text.contains("www.", ignoreCase = true)

    /** The link whose raw range holds [offset] strictly inside, or null. */
    fun inside(text: String, offset: Int): EditorLink? = of(text).firstOrNull { offset > it.raw.start && offset < it.raw.end }

    /**
     * The text a link shows: a page link its target's current title ([titleOf]; blank titles "Untitled") unless it has
     * custom text, else (broken) its stored label; a web link its text (its address when the text is empty); a bare URL
     * its address without `https://` and the trailing slash.
     */
    fun shownText(link: EditorLink, titleOf: (PageId) -> String?): String = when (link.kind) {
        EditorLinkKind.Page -> {
            val info = link.pageLinkInfo()!!
            PageLinkSyntax.shownText(info, titleOf(info.target)?.ifBlank { "Untitled" }).ifEmpty { "Untitled" }
        }
        EditorLinkKind.Web -> link.label.ifBlank { displayUrl(link.url.orEmpty()) }
        EditorLinkKind.Bare -> displayUrl(link.url.orEmpty())
    }

    /** True for a page link whose target is unknown, unreadable or in the trash. */
    fun isBroken(link: EditorLink, titleOf: (PageId) -> String?): Boolean = link.page != null && titleOf(link.page) == null

    /** A URL as shown: without `https://` / `http://` and without one trailing slash. */
    fun displayUrl(url: String): String {
        val withoutScheme = when {
            url.startsWith("https://", ignoreCase = true) -> url.substring(8)
            url.startsWith("http://", ignoreCase = true) -> url.substring(7)
            else -> url
        }
        return withoutScheme.removeSuffix("/").ifEmpty { url }
    }

    /**
     * [text] when it is one web address (pasted over a selection, typed in a link field): `http(s)://…` or `www.…`
     * with a valid host and no whitespace, normalised (`www.` gets `https://`). Null otherwise.
     */
    fun urlOf(text: String): String? {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) return null
        // A copied app route (Copy link of a block) pasted over text links it too.
        if (PageRoutes.parse(trimmed)?.hasTarget == true) return trimmed
        val bare = bareUrlsIn(trimmed, emptyList()).singleOrNull() ?: return null
        if (bare.raw.start != 0 || bare.raw.end != trimmed.length) return null
        return bare.openUrl
    }

    // ---- Writing ----

    /** The Markdown of a web link to [url] showing [text] (blank: a bare URL, the address alone). */
    fun webLinkMarkdown(url: String, text: String): String {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || trimmed == displayUrl(url) || trimmed == url) return url
        return "[${escapeLabel(trimmed)}]($url)"
    }

    /**
     * The selection [start]–[end] of [text] made a link (Ctrl/Cmd+K, the link picker, a URL pasted over it): a page
     * link to [page] (current title [pageTitle]) or a web link to [url]. The selected text becomes the link's text: a
     * page link whose text is the page's title (any case) is a default link. Surrounding whitespace stays outside; a
     * selection of only whitespace links with the title or address. The caret goes after the link.
     */
    fun linkSelection(text: String, start: Int, end: Int, page: PageId? = null, pageTitle: String = "", url: String? = null): TextWithCaret {
        var trimmedStart = start
        var trimmedEnd = end
        while (trimmedStart < trimmedEnd && text[trimmedStart].isWhitespace()) trimmedStart++
        while (trimmedEnd > trimmedStart && text[trimmedEnd - 1].isWhitespace()) trimmedEnd--
        if (trimmedStart == trimmedEnd) {
            trimmedStart = start
            trimmedEnd = end
        }
        // Links inside the selection give their shown text (no nested links).
        val selected = plainText(text.substring(trimmedStart, trimmedEnd))
        val markdown = when {
            page != null -> when {
                selected.isBlank() || selected.equals(pageTitle, ignoreCase = true) -> PageLinkSyntax.write(page, pageTitle, custom = false)
                else -> PageLinkSyntax.write(page, selected, custom = true)
            }
            url != null -> webLinkMarkdown(url, selected)
            else -> return TextWithCaret(text, end)
        }
        val newText = text.substring(0, trimmedStart) + markdown + text.substring(trimmedEnd)
        return TextWithCaret(newText, trimmedStart + markdown.length)
    }

    /**
     * What the popover's "Copy link" copies for a link to [page] (current title [pageTitle], null if unknown) with the
     * entered [enteredText]: the same Markdown Done would write (`[Title](hiki:page/<id>)`, `"custom"` for custom text),
     * so it pastes back into Hiki as a link and reads as a link in any Markdown editor (docs/links.md).
     */
    fun copiedPageLink(page: PageId, enteredText: String, pageTitle: String?, fallbackLabel: String): String =
        PageLinkSyntax.edit(page, enteredText, pageTitle, fallbackLabel = fallbackLabel)

    /**
     * The popover's Done: [link] in [text] gets target [page] (title [pageTitle], null if unknown) or [url], and the
     * entered [enteredText] (docs/links.md "Writing links": blank or exactly the title is a default link).
     */
    fun edit(text: String, link: EditorLink, enteredText: String, page: PageId? = null, pageTitle: String? = null, url: String? = null): TextWithCaret {
        val markdown = when {
            page != null -> {
                val fallback = if (page == link.page) link.label else enteredText.trim()
                PageLinkSyntax.edit(page, enteredText, pageTitle, fallbackLabel = fallback)
            }
            url != null -> webLinkMarkdown(url, enteredText)
            else -> return TextWithCaret(text, link.raw.end)
        }
        val newText = text.substring(0, link.raw.start) + markdown + text.substring(link.raw.end)
        return TextWithCaret(newText, link.raw.start + markdown.length)
    }

    /** Remove link: [link] becomes its shown text [shown] as plain text (escaped); the caret goes after it. */
    fun unlink(text: String, link: EditorLink, shown: String): TextWithCaret {
        val plain = if (link.kind == EditorLinkKind.Bare) text.substring(link.raw.start, link.raw.end) else escapePlain(shown)
        val newText = text.substring(0, link.raw.start) + plain + text.substring(link.raw.end)
        return TextWithCaret(newText, link.raw.start + plain.length)
    }

    // ---- Atomic items: links and inline formula chips ----

    /** The raw ranges of every atomic item of [text]: links and inline formulas, in order. */
    fun atomicRanges(text: String): List<TextRange> {
        val links = of(text).map { it.raw }
        val formulas = if (text.contains(InlineParser.FORMULA_OPEN)) InlineFormulas.of(text).map { it.raw } else emptyList()
        // @mentions are atomic too (docs/comments.md §6: Backspace right after one removes it whole).
        val mentions = if (text.contains("hiki:user/")) {
            InlineParser.parse(text).spans.filter { it.style == io.hiki.core.markdown.InlineStyle.Mention }.map { TextRange(it.raw.start, it.raw.end) }
        } else {
            emptyList()
        }
        // Date and reminder chips too (docs/scheduler.md §2: Backspace on the chip removes the date).
        val dates = if (text.contains("hiki:date/")) io.hiki.core.reminders.DateLinks.spansIn(text).map { (span) -> TextRange(span.raw.start, span.raw.end) } else emptyList()
        // File chips (docs/ui-files.md).
        val files = io.hiki.core.markdown.FileLinkSyntax.linksIn(text).map { TextRange(it.raw.start, it.raw.end) }
        if (formulas.isEmpty() && mentions.isEmpty() && dates.isEmpty() && files.isEmpty()) return links
        return (links + formulas + mentions + dates + files).sortedBy { it.start }
    }

    /** A caret inside an atomic item moves to its end when moving [forward], else to its start. */
    fun snapCaret(ranges: List<TextRange>, offset: Int, forward: Boolean): Int {
        val range = ranges.firstOrNull { offset > it.start && offset < it.end } ?: return offset
        return if (forward) range.end else range.start
    }

    /** A selection [start]–[end] (start ≤ end) that cuts into an atomic item grows to take it whole. */
    fun snapSelection(ranges: List<TextRange>, start: Int, end: Int): Pair<Int, Int> {
        var from = start
        var to = end
        for (range in ranges) {
            if (from > range.start && from < range.end) from = range.start
            if (to > range.start && to < range.end) to = range.end
        }
        return from to to
    }

    /**
     * Backspace ([backward]) or Delete with a collapsed caret at [caret] next to an atomic item: the item to select
     * first (the second press deletes the selection). Null: an ordinary key.
     */
    fun itemToSelect(ranges: List<TextRange>, caret: Int, backward: Boolean): TextRange? =
        ranges.firstOrNull { if (backward) it.end == caret else it.start == caret }

    // ---- Parsing ----

    /** Inline images `![alt](…)`: their addresses are never bare URLs. */
    private fun imageRanges(text: String): List<TextRange> =
        if (!text.contains("![")) emptyList() else IMAGE.findAll(text).map { TextRange(it.range.first, it.range.last + 1) }.toList()

    private val IMAGE = Regex("""!\[[^\]\n]*]\([^)\s]*(\s+"[^"]*")?\)""")

    private fun isInside(ranges: List<TextRange>, start: Int, end: Int): Boolean = ranges.any { start < it.end && it.start < end }

    /** `[label](http(s)://… "title"?)`, not an image (`![…]`), outside [excluded]. */
    private fun webLinksIn(text: String, excluded: List<TextRange>): List<EditorLink> {
        if (!text.contains("](")) return emptyList()
        val links = ArrayList<EditorLink>()
        var index = 0
        while (index < text.length) {
            val open = text.indexOf('[', index)
            if (open < 0) break
            index = open + 1
            if (open > 0 && (text[open - 1] == '\\' || text[open - 1] == '!')) continue
            val close = closingBracket(text, open) ?: continue
            if (close + 1 >= text.length || text[close + 1] != '(') continue
            val destinationStart = close + 2
            val rest = text.substring(destinationStart)
            // An app route to a place on a page (`hiki:page/<id>?block=<id>`, the block menu's Copy link) is a link
            // like a web one; a plain page link (`hiki:page/<id>`) is the parser's page link instead.
            val route = rest.startsWith(PageRoutes.PREFIX) && rest.substring(PageRoutes.PREFIX.length).substringBefore(')').contains('?')
            if (!route && !rest.startsWith("https://", ignoreCase = true) && !rest.startsWith("http://", ignoreCase = true)) continue
            var position = destinationStart
            var depth = 0
            while (position < text.length) {
                val character = text[position]
                if (character.isWhitespace() || character.code < 32) break
                if (character == '(') depth++
                if (character == ')') {
                    if (depth == 0) break
                    depth--
                }
                position++
            }
            val url = text.substring(destinationStart, position)
            if (route) {
                if (PageRoutes.parse(url) == null) continue
            } else {
                val schemeLength = if (url.startsWith("https://", ignoreCase = true)) 8 else 7
                if (!hasValidHost(url.substring(schemeLength), hasScheme = true)) continue
            }
            // An optional title: one or more spaces, a quoted string.
            var end = position
            if (end < text.length && text[end] == ' ') {
                var titleStart = end
                while (titleStart < text.length && text[titleStart] == ' ') titleStart++
                val quote = text.getOrNull(titleStart)
                if (quote == '"' || quote == '\'') {
                    val titleEnd = text.indexOf(quote, titleStart + 1)
                    if (titleEnd < 0) continue
                    end = titleEnd + 1
                    while (end < text.length && text[end] == ' ') end++
                }
            }
            if (end >= text.length || text[end] != ')') continue
            val raw = TextRange(open, end + 1)
            if (isInside(excluded, raw.start, raw.end)) continue
            links += EditorLink(EditorLinkKind.Web, raw, unescape(text.substring(open + 1, close)), url = url)
            index = raw.end
        }
        return links
    }

    private fun closingBracket(text: String, open: Int): Int? {
        var depth = 0
        var position = open
        while (position < text.length) {
            when (text[position]) {
                '\\' -> position++
                '[' -> depth++
                ']' -> {
                    depth--
                    if (depth == 0) return position
                }
                '\n' -> if (position + 1 < text.length && text[position + 1] == '\n') return null
            }
            position++
        }
        return null
    }

    /** Bare URLs by docs/links.md §2.2. */
    private fun bareUrlsIn(text: String, excluded: List<TextRange>): List<EditorLink> {
        val links = ArrayList<EditorLink>()
        var index = 0
        while (index < text.length) {
            val schemeLength = when {
                text.startsWith("https://", index, ignoreCase = true) -> 8
                text.startsWith("http://", index, ignoreCase = true) -> 7
                text.startsWith("www.", index, ignoreCase = true) -> 0
                else -> -1
            }
            if (schemeLength < 0 || (index > 0 && !isBoundary(text[index - 1]))) {
                index++
                continue
            }
            var end = index + schemeLength
            while (end < text.length && !endsUrl(text[end])) end++
            end = trimTrailing(text, index, end)
            val hostStart = index + schemeLength
            if (end > hostStart && hasValidHost(text.substring(hostStart, end), hasScheme = schemeLength > 0) && !isInside(excluded, index, end)) {
                val url = text.substring(index, end)
                links += EditorLink(EditorLinkKind.Bare, TextRange(index, end), url, url = url)
                index = end
            } else {
                index += maxOf(1, schemeLength)
            }
        }
        return links
    }

    private val ENTITY_TAIL = Regex("&[A-Za-z0-9]+;$")

    private fun isBoundary(character: Char): Boolean = character.isWhitespace() || character in "([{<\"'*_~"

    private fun endsUrl(character: Char): Boolean = character.isWhitespace() || character == '<' || character == '"' || character == '\'' || character == '`' || character.code < 32

    private fun trimTrailing(text: String, start: Int, initialEnd: Int): Int {
        var end = initialEnd
        while (end > start) {
            val last = text[end - 1]
            val url = text.substring(start, end)
            val entity = if (last == ';') ENTITY_TAIL.find(url) else null
            end = when {
                entity != null -> start + entity.range.first
                last in "?!.,:;*_~'\"" -> end - 1
                last == ')' && url.count { it == ')' } > url.count { it == '(' } -> end - 1
                last == ']' && url.count { it == ']' } > url.count { it == '[' } -> end - 1
                last == '}' && url.count { it == '}' } > url.count { it == '{' } -> end - 1
                else -> return end
            }
        }
        return end
    }

    /** The host part of what follows the scheme (`www.` included) by §2.2 rule 3; [rest] runs to the URL's end. */
    private fun hasValidHost(rest: String, hasScheme: Boolean): Boolean {
        val authority = rest.substringBefore('/').substringBefore('?').substringBefore('#')
        if (authority.startsWith("[")) return hasScheme && authority.contains(']') && authority.indexOf(']') > 1
        val host = authority.substringBefore(':')
        val port = authority.substringAfter(':', "")
        if (authority.contains(':') && (port.isEmpty() || port.length > 5 || !port.all { it.isDigit() })) return false
        if (host.isEmpty()) return false
        if (host.equals("localhost", ignoreCase = true)) return hasScheme
        val labels = host.split('.')
        if (labels.size < 2 || labels.any { it.isEmpty() }) return false
        if (labels.all { label -> label.all { it.isDigit() } }) return labels.size == 4
        if (labels.any { label -> !label.all { it.isLetterOrDigit() || it == '-' || it == '_' } }) return false
        if (labels.takeLast(2).any { it.contains('_') }) return false
        // `www.` alone, or `www.x` with no further label, is not a link.
        if (!hasScheme && labels.size < 3 && labels.first().equals("www", ignoreCase = true)) return false
        return true
    }

    /** [markdown] with links replaced by their labels and escapes removed (the text of a selection made a link). */
    private fun plainText(markdown: String): String {
        val links = of(markdown)
        if (links.isEmpty()) return markdown
        return buildString {
            var position = 0
            for (link in links) {
                append(markdown, position, link.raw.start)
                append(link.label)
                position = link.raw.end
            }
            append(markdown, position, markdown.length)
        }
    }

    private fun escapeLabel(label: String): String = buildString {
        for (character in label) {
            if (character == '[' || character == ']' || character == '\\') append('\\')
            append(character)
        }
    }

    /** Text that must stay plain text where a link was: brackets escaped so it never turns into a link again. */
    private fun escapePlain(text: String): String = escapeLabel(text)

    private fun unescape(label: String): String = buildString {
        var index = 0
        while (index < label.length) {
            val character = label[index]
            if (character == '\\' && index + 1 < label.length && !label[index + 1].isLetterOrDigit()) {
                append(label[index + 1])
                index += 2
            } else {
                append(character)
                index++
            }
        }
    }
}

/** A text and a collapsed caret in it. */
data class TextWithCaret(val text: String, val caret: Int)
