package io.hiki.core.editing

import io.hiki.core.embeds.InlineFormulas
import io.hiki.core.markdown.BlockKind
import io.hiki.core.markdown.BlockSyntax
import io.hiki.core.markdown.InlineParser
import io.hiki.core.markdown.InlineStyle

/** The two menus the editor opens while typing (docs/editor.md, "Slash menu" and "`[[` links"). */
enum class InlineMenuKind {
    /** `/` at the start of a block or after whitespace: block kinds and inserts. */
    Slash,

    /** `[[`: a page picker that inserts a link to the chosen page. */
    PageLink,
}

/**
 * The trigger of an open inline menu in the raw text of the active block: [start] is the offset of the `/` or of the
 * first `[` of `[[`. The query is the text between the trigger and the caret ([InlineMenus.query]).
 */
data class InlineTrigger(val kind: InlineMenuKind, val start: Int) {
    /** Characters of the trigger itself (`/` or `[[`). */
    val triggerLength: Int get() = if (kind == InlineMenuKind.Slash) 1 else InlineMenus.PAGE_LINK_TRIGGER.length

    /** Offset of the query's first character. */
    val queryStart: Int get() = start + triggerLength
}

/**
 * Detecting and tracking the inline menus' triggers in a block's raw text. Pure functions on text and caret
 * offsets; the editor calls [openedBy] after each typed change and [query] while a menu is open.
 */
object InlineMenus {
    const val PAGE_LINK_TRIGGER = "[["
    const val PAGE_LINK_CLOSE = "]]"

    /** A query longer than this closes the menu (the user is just typing text). */
    const val MAX_QUERY_LENGTH = 80

    /**
     * The trigger opened by typing that changed [before] into [after], with the caret at [caret] after the edit; null
     * if the edit opened none. Only pure insertions that end at the caret count (typing, not paste over a selection or
     * Backspace). Of several triggers in the inserted text (keys batched into one change) the last one wins.
     *
     * - `/` opens the slash menu at the start of the block's content or after whitespace.
     * - `[[` opens the page picker when its second `[` was typed.
     * - Neither opens in a code or math block, a divider, or inside inline math.
     */
    fun openedBy(before: String, after: String, caret: Int): InlineTrigger? {
        val insertedLength = after.length - before.length
        if (insertedLength <= 0 || caret !in insertedLength..after.length) return null
        val insertStart = caret - insertedLength
        val isPureInsertion = after.regionMatches(0, before, 0, insertStart) &&
            after.regionMatches(caret, before, insertStart, before.length - insertStart)
        if (!isPureInsertion) return null
        val syntax = BlockSyntax.of(after)
        if (syntax.kind.isFenced || syntax.kind == BlockKind.Divider) return null
        // Inside inline math `/` is division, not the menu.
        if (after.contains(InlineParser.MATH_MARKER) && InlineParser.parse(after).spans.any { it.style == InlineStyle.Math && caret - 1 in it.raw }) {
            return null
        }
        // Inside an inline formula's raw text (D9; reachable by paste only, chips are atomic) no menu opens.
        if (after.contains(InlineParser.FORMULA_OPEN) && InlineFormulas.isInside(after, caret - 1)) return null
        // The latest trigger whose last character was inserted by this edit.
        for (start in caret - 1 downTo maxOf(0, insertStart - 1)) {
            val slash = InlineTrigger(InlineMenuKind.Slash, start)
            if (start >= insertStart && after[start] == '/' && isSlashBoundary(after, start, syntax) && query(slash, after, caret) != null) {
                return slash
            }
            val pageLink = InlineTrigger(InlineMenuKind.PageLink, start)
            if (start + 1 >= insertStart && after.startsWith(PAGE_LINK_TRIGGER, start) && query(pageLink, after, caret) != null) {
                return pageLink
            }
        }
        return null
    }

    /**
     * The query of the open [trigger] in [text] with the caret at [caret], or null if the menu should close: the
     * trigger was deleted (Backspace past `/` or `[[`), the caret moved before it, or the query holds a line break,
     * grew longer than [MAX_QUERY_LENGTH] or, for `[[`, contains `]]` (typed by hand: the user writes the link).
     */
    fun query(trigger: InlineTrigger, text: String, caret: Int): String? {
        val queryStart = trigger.queryStart
        if (caret < queryStart || caret > text.length) return null
        val triggerPresent = when (trigger.kind) {
            InlineMenuKind.Slash -> trigger.start < text.length && text[trigger.start] == '/'
            InlineMenuKind.PageLink -> text.startsWith(PAGE_LINK_TRIGGER, trigger.start)
        }
        if (!triggerPresent) return null
        val query = text.substring(queryStart, caret)
        if ('\n' in query || query.length > MAX_QUERY_LENGTH) return null
        if (trigger.kind == InlineMenuKind.PageLink && (PAGE_LINK_CLOSE in query || PAGE_LINK_TRIGGER in query)) return null
        return query
    }

    /** `/` opens the menu at the start of the content (after a list marker, `# `…) or after whitespace. */
    private fun isSlashBoundary(text: String, offset: Int, syntax: BlockSyntax): Boolean =
        offset == 0 || offset == syntax.prefixEnd || text[offset - 1].isWhitespace()
}

/** The slash menu's groups, in display order. */
enum class SlashCommandGroup(val label: String) {
    BasicBlocks("Basic blocks"),
    Lists("Lists"),
    Insert("Insert"),
}

/**
 * The slash menu's entries (VISION.md §1: the first version's block kinds, `/page`, and a way to the `[[` picker).
 * [blockKind] is the kind a "turn into" entry gives the block; null for [Page] and [LinkToPage]. [aliases] are matched
 * like the label.
 */
enum class SlashCommand(
    val label: String,
    val group: SlashCommandGroup,
    val blockKind: BlockKind?,
    val aliases: List<String>,
) {
    Text("Text", SlashCommandGroup.BasicBlocks, BlockKind.Paragraph, listOf("paragraph", "plain", "normal")),
    Heading1("Heading 1", SlashCommandGroup.BasicBlocks, BlockKind.Heading1, listOf("h1", "#", "title", "big heading")),
    Heading2("Heading 2", SlashCommandGroup.BasicBlocks, BlockKind.Heading2, listOf("h2", "##", "subheading", "medium heading")),
    Heading3("Heading 3", SlashCommandGroup.BasicBlocks, BlockKind.Heading3, listOf("h3", "###", "small heading")),
    Quote("Quote", SlashCommandGroup.BasicBlocks, BlockKind.Quote, listOf(">", "blockquote", "citation")),
    CodeBlock("Code block", SlashCommandGroup.BasicBlocks, BlockKind.CodeBlock, listOf("```", "snippet", "pre")),
    MathBlock("Math block", SlashCommandGroup.BasicBlocks, BlockKind.MathBlock, listOf("$$", "latex", "equation", "tex")),
    BulletedList("Bulleted list", SlashCommandGroup.Lists, BlockKind.BulletItem, listOf("bullet", "ul", "unordered", "-")),
    NumberedList("Numbered list", SlashCommandGroup.Lists, BlockKind.NumberedItem, listOf("ol", "ordered", "1.")),
    Checkbox("Checkbox", SlashCommandGroup.Lists, BlockKind.Checkbox, listOf("to-do", "todo", "task", "checklist", "[]")),
    Divider("Divider", SlashCommandGroup.Insert, BlockKind.Divider, listOf("---", "hr", "line", "separator", "rule")),
    Table("Table", SlashCommandGroup.Insert, BlockKind.Table, listOf("grid", "|", "spreadsheet", "columns")),
    Page("Page", SlashCommandGroup.Insert, null, listOf("subpage", "new page", "document")),
    LinkToPage("Link to page", SlashCommandGroup.Insert, null, listOf("[[", "link", "mention", "reference")),
}

/** The slash menu's filter: fuzzy-ish matching of the query against labels and aliases. */
object SlashMenu {
    /**
     * A space right after the `/`, or after a query that matches nothing, closes the menu: the `/` was just text, as in
     * "a / b" or "/usr/bin ".
     */
    fun closesOn(query: String): Boolean =
        query.isNotEmpty() && query.last() == ' ' && (query.isBlank() || filter(query).isEmpty())

    /** The commands for [query], grouped: groups ordered by their best match, commands by match, then menu order. */
    fun filter(query: String): List<SlashCommand> {
        val scored = SlashCommand.entries.mapNotNull { command -> matchScore(command, query)?.let { command to it } }
        val bestByGroup = scored.groupBy { it.first.group }.mapValues { (_, matches) -> matches.minOf { it.second } }
        return scored.sortedWith(
            compareBy<Pair<SlashCommand, Int>>({ bestByGroup.getValue(it.first.group) }, { it.first.group.ordinal }, { it.second }, { it.first.ordinal }),
        ).map { it.first }
    }

    /**
     * How well [query] matches [command] (lower is better), or null for no match. Case-insensitive; leading and
     * trailing spaces are ignored. Label prefix, word prefix ("list" → "Bulleted list"), prefix without spaces
     * ("heading1"), alias prefix, then (two or more characters) substring and the query's letters in order
     * ("hd1" → "Heading 1").
     */
    fun matchScore(command: SlashCommand, query: String): Int? {
        val wanted = query.trim().lowercase()
        if (wanted.isEmpty()) return 0
        val label = command.label.lowercase()
        val aliases = command.aliases.map { it.lowercase() }
        val compactWanted = wanted.replace(" ", "")
        return when {
            label.startsWith(wanted) -> 0
            label.split(' ').any { it.startsWith(wanted) } -> 1
            label.replace(" ", "").startsWith(compactWanted) -> 1
            aliases.any { it.startsWith(wanted) } -> 2
            // One letter inside a word matches too much ("h" in "paragraph"): substrings need two characters.
            wanted.length >= 2 && label.contains(wanted) -> 3
            wanted.length >= 2 && aliases.any { it.contains(wanted) } -> 4
            compactWanted.length >= 2 && isSubsequence(compactWanted, label.replace(" ", "")) -> 5
            else -> null
        }
    }

    private fun isSubsequence(needle: String, haystack: String): Boolean {
        var found = 0
        for (character in haystack) {
            if (found < needle.length && needle[found] == character) found++
        }
        return found == needle.length
    }
}
