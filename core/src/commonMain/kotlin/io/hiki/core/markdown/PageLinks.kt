package io.hiki.core.markdown

import io.hiki.core.model.PageId

/**
 * One page link in a block's text (docs/links.md §1.3). [label] is the stored label, unescaped: the custom text when
 * [custom], else the title snapshot. [raw] is the whole `[…](hiki:page/…)` in the block's text.
 */
data class PageLinkInfo(val target: PageId, val label: String, val custom: Boolean, val raw: TextRange)

/**
 * **Page links with custom text or the live title** (docs/links.md §1.3; user decision 2026-11-26): the model the link
 * UI (popup, atomic link) works with, over [InlineParser]'s syntax.
 *
 * - `[Title](hiki:page/<id>)` is a **default** link: it shows the target's current title; the label is a snapshot for
 *   broken links, export and tools without the page tree.
 * - `[Text](hiki:page/<id> "custom")` is a **custom** link: it shows its label.
 *
 * Titles come from the caller as `titleOf(target)`: the title to show (blank already shown as "Untitled" if the caller
 * wants that), or null when the target is unknown, unreadable or in the trash (a broken link).
 */
object PageLinkSyntax {
    /** The Markdown of a link to [target]: custom with [label] as written, or default with [label] as snapshot. */
    fun write(target: PageId, label: String, custom: Boolean): String = InlineParser.pageLink(label, target, custom)

    /** Every page link in [text] in order (none in code, math or divider blocks, nor inside code spans). */
    fun linksIn(text: String): List<PageLinkInfo> =
        InlineParser.parse(text).spans.filter { it.style == InlineStyle.PageLink && it.linkTarget != null }.map { span ->
            PageLinkInfo(span.linkTarget!!, unescape(text.substring(span.content.start, span.content.end)), span.customLabel, span.raw)
        }

    /** The link at [offset] (inside its raw Markdown, both ends included), or null. */
    fun linkAt(text: String, offset: Int): PageLinkInfo? = linksIn(text).firstOrNull { offset >= it.raw.start && offset <= it.raw.end }

    /** The text a link shows: a custom link its label; a default link the current title, else (broken) its snapshot. */
    fun shownText(link: PageLinkInfo, currentTitle: String?): String = if (link.custom) link.label else currentTitle ?: link.label

    /** True when the link's target is unknown, unreadable or in the trash ([currentTitle] null). */
    fun isBroken(currentTitle: String?): Boolean = currentTitle == null

    /**
     * The Markdown the link popup writes for target [target] and the text the person entered, [enteredText]
     * (docs/links.md "Writing links"): blank, or exactly the target's current title, is a **default** link with the
     * current title as snapshot (when the title is unknown, the entered text, else [fallbackLabel]); anything else is a
     * **custom** link with that text. Surrounding whitespace is trimmed.
     */
    fun edit(target: PageId, enteredText: String, currentTitle: String?, fallbackLabel: String = ""): String {
        val text = enteredText.trim()
        return when {
            text.isEmpty() -> write(target, currentTitle ?: fallbackLabel, custom = false)
            currentTitle != null && text == currentTitle -> write(target, currentTitle, custom = false)
            currentTitle == null && text == fallbackLabel -> write(target, fallbackLabel, custom = false)
            else -> write(target, text, custom = true)
        }
    }

    /** [text] with [link]'s Markdown replaced by [markdown] (for the popup's write). */
    fun replace(text: String, link: PageLinkInfo, markdown: String): String =
        text.substring(0, link.raw.start) + markdown + text.substring(link.raw.end)

    /**
     * [text] with every **default** link whose current title is known and differs from its snapshot relabelled with that
     * title (docs/links.md "Snapshot labels"). Custom links, broken links and everything else stay byte for byte. Used
     * by the editor when it writes a block anyway, by the export, and by MCP `read_page`.
     */
    fun refreshSnapshots(text: String, titleOf: (PageId) -> String?): String {
        if (!text.contains("hiki:page/")) return text
        val stale = linksIn(text).filter { link -> !link.custom && titleOf(link.target).let { it != null && it != link.label } }
        if (stale.isEmpty()) return text
        return buildString {
            var position = 0
            for (link in stale) {
                append(text, position, link.raw.start)
                append(write(link.target, titleOf(link.target)!!, custom = false))
                position = link.raw.end
            }
            append(text, position, text.length)
        }
    }

    /** The distinct targets of [text]'s **default** links (whose titles [refreshSnapshots] needs). */
    fun defaultLinkTargets(text: String): Set<PageId> =
        if (!text.contains("hiki:page/")) emptySet() else linksIn(text).filter { !it.custom }.mapTo(LinkedHashSet()) { it.target }

    private fun unescape(label: String): String = buildString {
        var index = 0
        while (index < label.length) {
            val character = label[index]
            if (character == '\\' && index + 1 < label.length) {
                append(label[index + 1])
                index += 2
            } else {
                append(character)
                index++
            }
        }
    }
}
