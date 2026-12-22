package io.hiki.core.comments

import io.hiki.core.markdown.PageLinkSyntax
import io.hiki.core.model.PageId
import io.hiki.core.notifications.NotificationEvent

/** One page link in a comment body or an excerpt: the target, the stored label (unescaped), and its raw offsets. */
data class CommentPageLink(val target: PageId, val label: String, val custom: Boolean, val start: Int, val endExclusive: Int)

/**
 * Page links in comments (roadmap "Link Pages from Comments"): the same `[Title](hiki:page/<id>)` Markdown as page text
 * (docs/links.md §1.3), so they follow renames. The stored label is only a snapshot: whoever shows a comment shows the
 * target's current title to a reader who can see the target, and **no title at all** to one who can't (comments.md §6's
 * rule for people, applied to pages): [forViewer] does that for the server's readers (Inbox, MCP), the app does it with
 * the pages it has.
 */
object CommentLinks {
    private const val TARGET = "hiki:page/"

    /** The page links in [markdown] (a comment body, several lines), in text order; none inside code fences or spans. */
    fun pageLinksIn(markdown: String): List<CommentPageLink> {
        if (!markdown.contains(TARGET)) return emptyList()
        // Line by line like Mentions.spansIn: a fence on one line never hides links of another.
        val links = ArrayList<CommentPageLink>()
        var lineStart = 0
        var inFence = false
        for (line in markdown.split('\n')) {
            if (line.trimStart().startsWith("```")) inFence = !inFence
            if (!inFence && line.contains(TARGET)) {
                for (link in PageLinkSyntax.linksIn(line)) {
                    links += CommentPageLink(link.target, link.label, link.custom, lineStart + link.raw.start, lineStart + link.raw.end)
                }
            }
            lineStart += line.length + 1
        }
        return links
    }

    /** The distinct pages [markdown] links to. */
    fun targetsIn(markdown: String): Set<PageId> = pageLinksIn(markdown).mapTo(LinkedHashSet()) { it.target }

    /** [markdown] with each page link replaced by [replacement]'s Markdown; everything else byte for byte. */
    fun rewrite(markdown: String, replacement: (CommentPageLink) -> String): String {
        val links = pageLinksIn(markdown)
        if (links.isEmpty()) return markdown
        return buildString {
            var position = 0
            for (link in links) {
                append(markdown, position, link.start)
                append(replacement(link))
                position = link.endExclusive
            }
            append(markdown, position, markdown.length)
        }
    }

    /**
     * [markdown] as a reader sees it: a link to a page they can see ([titleOf] not null; blank titles read "Untitled")
     * carries its current title (a custom link its own text); a link to a page they can't see carries [hiddenLabel]
     * instead of any stored text, so neither its title snapshot nor custom text leaks. The target id stays: it says
     * nothing about the page to someone who can't open it.
     */
    fun forViewer(markdown: String, titleOf: (PageId) -> String?, hiddenLabel: String = ""): String = rewrite(markdown) { link ->
        val title = titleOf(link.target)
        when {
            title == null -> PageLinkSyntax.write(link.target, hiddenLabel, custom = false)
            link.custom -> PageLinkSyntax.write(link.target, link.label, custom = true)
            else -> PageLinkSyntax.write(link.target, title.ifBlank { UNTITLED }, custom = false)
        }
    }

    /**
     * [markdown] with each **default** link whose target title [titleOf] knows relabelled with that title (the writer's
     * fresh snapshot, docs/links.md "Snapshot labels"); custom links and links to unknown pages stay as written.
     */
    fun refreshSnapshots(markdown: String, titleOf: (PageId) -> String?): String = rewrite(markdown) { link ->
        val title = titleOf(link.target)
        if (link.custom || title == null) markdown.substring(link.start, link.endExclusive) else PageLinkSyntax.write(link.target, title.ifBlank { UNTITLED }, custom = false)
    }

    /**
     * A notification's excerpt of [markdown] (stored once for every recipient): mentions as "@Name", default page links
     * without their title snapshot (`[](hiki:page/<id>)`; each reader gets the title they may see when the Inbox is read,
     * [forViewer]), cut to [max] characters like [NotificationEvent.clip] but never inside a link. Null for blank text.
     */
    fun excerpt(markdown: String, max: Int = NotificationEvent.MAX_TEXT): String? {
        val plain = Mentions.plain(markdown)
        val stripped = rewrite(plain) { link -> PageLinkSyntax.write(link.target, if (link.custom) link.label else "", link.custom) }
        val trimmed = stripped.trim().takeIf { it.isNotEmpty() } ?: return null
        if (trimmed.length <= max) return trimmed
        var cut = max - 1
        pageLinksIn(trimmed).firstOrNull { cut > it.start && cut < it.endExclusive }?.let { cut = it.start }
        return trimmed.take(cut).trimEnd() + "…"
    }

    private const val UNTITLED = "Untitled"
}
