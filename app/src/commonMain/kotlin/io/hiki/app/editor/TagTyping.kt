package io.hiki.app.editor

import io.hiki.app.properties.WorkspaceTag
import io.hiki.core.editing.InlineMenus
import io.hiki.core.embeds.InlineFormulas
import io.hiki.core.markdown.BlockKind
import io.hiki.core.markdown.BlockSyntax
import io.hiki.core.properties.normalizeTag

/*
 * Typing `#tag` in the page text (VISION.md §3, user decision 2026-11-15; docs/editor.md §12): the rules of the tag
 * trigger in a block's raw text, pure and tested. The editor ([PageEditorState]) opens the tag menu with them and moves
 * the tag to the page's tags line.
 */

/** Where a typed tag word stands, as [TagTyping.state] sees it after an edit. */
sealed interface TagWordState {
    /** `#word` with the caret right after the word: the menu stays open with [query]. */
    data class Typing(val query: String) : TagWordState

    /** `#word ` with the caret after the space: the word ended and becomes a tag (if [TagTyping.isTag]). */
    data class Ended(val word: String) : TagWordState

    /** Anything else (the `#` deleted, another character typed, the caret moved): the menu closes, the text stays. */
    data object Gone : TagWordState
}

/** The block's text after the tag's `#word` was taken out, with the caret where it stood. */
data class TagRemoval(val text: String, val caret: Int)

object TagTyping {
    /** A tag word longer than this is not a tag (the menu closes), as the other menus' query limit. */
    const val MAX_WORD_LENGTH = InlineMenus.MAX_QUERY_LENGTH

    /**
     * Characters a `#` may follow (proposed): start of the content, whitespace, or an opening bracket or quote. Not a
     * word character, so `C#`, `issue#4` and `page#anchor` stay text; not `/` or `&` (URLs, `&#123;`) or `\` (an
     * escaped `\#`); not `#` (`##x`).
     */
    private const val OPENING_PUNCTUATION = "([{\"'“‘«"

    /** Characters of a tag word: letters, digits, `_` and `-` (proposed). The first one must not be `-`. */
    fun isWordChar(character: Char): Boolean = character.isLetterOrDigit() || character == '_' || character == '-'

    private fun isWordStart(character: Char): Boolean = character.isLetterOrDigit() || character == '_'

    /**
     * True if [word] becomes a tag when it ends (proposed, as Obsidian): it holds at least one character that is not a
     * digit, so `#1` or `#2024` stay text ("we are #1", "issue #4").
     */
    fun isTag(word: String): Boolean = word.isNotEmpty() && word.any { !it.isDigit() }

    /**
     * The offset of the `#` of a tag word that the edit from [before] to [after] (caret at [caret]) just started, or
     * null. Only pure insertions ending at the caret count (typing, not paste over a selection or Backspace), and the
     * word's first character must be among the inserted ones: `#` followed by a word character opens the menu, also
     * mid-text; `# ` (the heading shortcut) never does. Not in a code block or a divider, inside inline code, inside a
     * link (label or target, `[[`), inside an inline formula `{= … }` (G41: its code is opaque), or after a word
     * character.
     */
    fun openedBy(before: String, after: String, caret: Int): Int? {
        val insertedLength = after.length - before.length
        if (insertedLength <= 0 || caret !in insertedLength..after.length) return null
        val insertStart = caret - insertedLength
        val isPureInsertion = after.regionMatches(0, before, 0, insertStart) &&
            after.regionMatches(caret, before, insertStart, before.length - insertStart)
        if (!isPureInsertion) return null
        val syntax = BlockSyntax.of(after)
        if (syntax.kind.isFenced || syntax.kind == BlockKind.Divider) return null
        for (start in caret - 1 downTo maxOf(syntax.prefixEnd, insertStart - 1)) {
            if (after[start] != '#' || start + 1 < insertStart || start + 1 >= after.length) continue
            if (!isWordStart(after[start + 1])) continue
            if (!isBoundary(after, start, syntax.prefixEnd)) continue
            if (isInsideCodeOrLink(after, start, syntax.prefixEnd)) continue
            if (InlineFormulas.isInside(after, start)) continue
            if (state(start, after, caret) is TagWordState.Gone) continue
            return start
        }
        return null
    }

    /** The tag word of the `#` at [start] in [text] with the caret at [caret] (see [TagWordState]). */
    fun state(start: Int, text: String, caret: Int): TagWordState {
        if (start !in text.indices || text[start] != '#' || caret <= start + 1 || caret > text.length) return TagWordState.Gone
        val raw = text.substring(start + 1, caret)
        if (raw.length > MAX_WORD_LENGTH + 1 || !isWordStart(raw[0])) return TagWordState.Gone
        if (raw.all(::isWordChar)) return if (raw.length <= MAX_WORD_LENGTH) TagWordState.Typing(raw) else TagWordState.Gone
        val word = raw.dropLast(1)
        return if (raw.last() == ' ' && word.isNotEmpty() && word.all(::isWordChar)) TagWordState.Ended(word) else TagWordState.Gone
    }

    /** The end of the word that continues right after [caret] (a `#` typed in front of letters: `#ca|ts`). */
    fun wordEnd(text: String, caret: Int): Int {
        var end = caret
        while (end < text.length && isWordChar(text[end])) end++
        return end
    }

    /**
     * Takes `text[start, end)` (the `#word`, and the space typed after it if any) out of [text], so the rest reads
     * naturally: a space left on both sides of the gap (or at the start of the content) loses one, so no double space
     * remains. The caret stays where the `#` was.
     */
    fun remove(text: String, start: Int, end: Int): TagRemoval {
        val contentStart = BlockSyntax.of(text).prefixEnd.coerceAtMost(start)
        val head = text.substring(0, start)
        var tail = text.substring(end)
        val gapAtSpace = head.length == contentStart || head.last().isWhitespace()
        if (gapAtSpace && tail.startsWith(' ')) tail = tail.substring(1)
        return TagRemoval(head + tail, start)
    }

    private fun isBoundary(text: String, start: Int, contentStart: Int): Boolean {
        if (start == contentStart) return true
        val previous = text[start - 1]
        return previous.isWhitespace() || previous in OPENING_PUNCTUATION
    }

    /**
     * True if [offset] lies in inline code (an odd number of backticks before it), in an unclosed link label `[…` or
     * page link `[[…`, or in a link target `](…` (proposed: the simple scan, not the full inline parser).
     */
    private fun isInsideCodeOrLink(text: String, offset: Int, contentStart: Int): Boolean {
        val head = text.substring(contentStart, offset)
        if (head.count { it == '`' } % 2 == 1) return true
        val openTarget = head.lastIndexOf("](")
        if (openTarget >= 0 && head.indexOf(')', openTarget) < 0) return true
        val openLabel = head.lastIndexOf('[')
        return openLabel >= 0 && head.indexOf(']', openLabel) < 0
    }
}

/** The tag menu's entries (pure; tested). */
object TagSuggestions {
    /** At most this many existing tags are listed (plus "Create"). */
    const val MAX_TAGS = 8

    /**
     * Existing tags whose name starts with [query] (case-insensitive), most used first, then by name; then
     * `Create “#query”` when no tag has exactly that name (any case) and the query is a tag ([TagTyping.isTag]).
     */
    fun entries(tags: List<WorkspaceTag>, query: String): List<InlineMenuEntry> {
        val wanted = normalizeTag(query)
        val matches = tags
            .filter { it.name.startsWith(wanted, ignoreCase = true) }
            .sortedWith(compareByDescending<WorkspaceTag> { it.pageCount }.thenBy { it.name.lowercase() })
            .take(MAX_TAGS)
            .map { InlineMenuEntry.Tag(it.name) }
        val exists = tags.any { it.name.equals(wanted, ignoreCase = true) }
        return if (wanted.isNotEmpty() && !exists && TagTyping.isTag(wanted)) matches + InlineMenuEntry.CreateTag(wanted) else matches
    }

    /** The name an ended word gets: an existing tag's spelling when one matches (any case), else the word itself. */
    fun spelling(tags: List<WorkspaceTag>, word: String): String {
        val normalized = normalizeTag(word)
        return tags.firstOrNull { it.name.equals(normalized, ignoreCase = true) }?.name ?: normalized
    }
}
