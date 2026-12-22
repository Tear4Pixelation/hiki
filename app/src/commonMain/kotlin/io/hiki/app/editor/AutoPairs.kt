package io.hiki.app.editor

import io.hiki.core.markdown.InlineParser
import io.hiki.core.markdown.InlineStyle

/**
 * Settings → Editing → "Close brackets and quotes" (ui-settings.md §2.3, approved 2026-11-17), as common editors do it
 * (VS Code, IntelliJ, Obsidian):
 *
 * - **Pairs:** typing `(`, `[` or `{` inserts its closer after the caret; so do `"` (only where smart quotes don't turn it
 *   curly: they are off, or inside code) and `` ` `` (not in code blocks, where backticks are fences). Only before
 *   the end of the text, whitespace or closing punctuation, never after `\` (an escaped character), and a quote or
 *   backtick only when it opens: not after a letter or digit, not after the same character, and not when an odd number
 *   of them already stands before it on its line (it closes one).
 * - **Type-over:** typing a closer that is already right after the caret moves past it instead of inserting another,
 *   when the text stays balanced (as many of its openers as closers; an even number of quotes or backticks).
 * - **Closing markers** (2026-11-17): typing `*`, `_`, `~` or `` ` `` right before (or inside) the closing marker of
 *   a run the inline parser recognises there (italic, bold, strikethrough, inline code) moves past one marker
 *   character instead of inserting another, so typing `**` at the end of `**bold|**` steps out of the run. Not in
 *   code blocks, after `\`, or inside code, links and formulas (opaque to the parser: no runs inside them).
 * - **Backspace** right after an opener whose closer follows the caret (an empty pair) deletes both.
 * - **Menu triggers stay as before:** the second `[` of `[[` (the page picker) and the `=` of `{=` (a formula) take the
 *   first one's closer away again, so the trigger is typed exactly as without pairs.
 */
object AutoPairs {
    private val Closers = mapOf('(' to ')', '[' to ']', '{' to '}', '"' to '"', '`' to '`')
    private val BracketOpeners = mapOf(')' to '(', ']' to '[', '}' to '{')

    /** Characters that close a styled run ([closesStyledRun]). */
    private const val MARKER_CHARACTERS = "*_~`"
    private val MarkerStyles = setOf(InlineStyle.Bold, InlineStyle.Italic, InlineStyle.Strikethrough, InlineStyle.Code)

    /** Characters a pair may be inserted in front of (besides whitespace and the end). */
    private const val CLOSING_CONTEXT = ")]}.,;:!?\"'`”’»"

    /** What typing one character does. */
    sealed interface Typing {
        /** Insert it as typed. */
        data object Plain : Typing

        /** Insert it and [closer] after the caret (the caret stays between them). */
        data class Pair(val closer: Char) : Typing

        /** Don't insert it: move past the same character after the caret (a closer, or a run's closing marker). */
        data object TypeOver : Typing

        /** Insert it and take away the auto-closer after the caret (`[[`, `{=`: the menu triggers). */
        data object DropCloser : Typing
    }

    /** Where the caret is typing, for the rules that differ in code. */
    data class Context(
        /** The block is a code block (``` fence). */
        val inCodeBlock: Boolean = false,
        /** Smart quotes are on (outside code they turn `"` curly, so `"` doesn't pair there). */
        val smartQuotes: Boolean = false,
        /** `[[` opens the page picker ("Slash and link menus" on). */
        val pageLinkMenu: Boolean = false,
        /** `{=` opens the formula field (the page has databases). */
        val formulaField: Boolean = false,
    )

    /**
     * What typing [typed] at [caret] in [text] (before the character is inserted) does. [insideInlineCode] tells
     * whether the caret is inside an inline code span (or an unclosed one), where smart quotes stay straight.
     */
    fun typing(text: String, caret: Int, typed: Char, context: Context, insideInlineCode: Boolean = false): Typing {
        if (caret !in 0..text.length) return Typing.Plain
        val previous = text.getOrNull(caret - 1)
        val next = text.getOrNull(caret)
        if (previous == '\\') return Typing.Plain
        // The menu triggers: `[[` and `{=` drop the closer the first character brought.
        if (typed == '[' && previous == '[' && next == ']' && context.pageLinkMenu && !context.inCodeBlock) return Typing.DropCloser
        if (typed == '=' && previous == '{' && next == '}' && context.formulaField && !context.inCodeBlock) return Typing.DropCloser
        if (next == typed && typesOver(text, caret, typed)) return Typing.TypeOver
        if (next == typed && !context.inCodeBlock && closesStyledRun(text, caret, typed)) return Typing.TypeOver
        val closer = Closers[typed] ?: return Typing.Plain
        if (next != null && !next.isWhitespace() && next !in CLOSING_CONTEXT) return Typing.Plain
        return when (typed) {
            '"' -> if (context.smartQuotes && !context.inCodeBlock && !insideInlineCode) Typing.Plain else quotePair(text, caret, typed)
            '`' -> if (context.inCodeBlock) Typing.Plain else quotePair(text, caret, typed)
            else -> Typing.Pair(closer)
        }
    }

    /** A quote or backtick pairs only when it opens (see the class). */
    private fun quotePair(text: String, caret: Int, typed: Char): Typing {
        val previous = text.getOrNull(caret - 1)
        if (previous != null && (previous.isLetterOrDigit() || previous == typed)) return Typing.Plain
        // In front of an unmatched twin (the same character, which [typesOver] didn't take): a new one, not a pair.
        if (text.getOrNull(caret) == typed) return Typing.Plain
        val lineStart = text.lastIndexOf('\n', caret - 1) + 1
        val before = text.substring(lineStart, caret).count { it == typed }
        return if (before % 2 == 0) Typing.Pair(typed) else Typing.Plain
    }

    /** Typing [typed] over the same character after the caret keeps the text balanced. */
    private fun typesOver(text: String, caret: Int, typed: Char): Boolean {
        val opener = BracketOpeners[typed]
        if (opener != null) return text.count { it == opener } == text.count { it == typed }
        if (typed == '"' || typed == '`') {
            val lineStart = text.lastIndexOf('\n', caret - 1) + 1
            val lineEnd = text.indexOf('\n', caret).let { if (it < 0) text.length else it }
            return text.substring(lineStart, lineEnd).count { it == typed } % 2 == 0
        }
        return false
    }

    /**
     * True when [typed] equals the character at [caret] and that character is part of the closing marker of a
     * non-empty italic, bold, strikethrough or inline code run, as [InlineParser] reads [text].
     */
    private fun closesStyledRun(text: String, caret: Int, typed: Char): Boolean {
        if (typed !in MARKER_CHARACTERS || text.getOrNull(caret) != typed) return false
        // As the field shows it: `*foo |*` is still italic while the caret is there, so `*` steps out of it.
        return InlineParser.parse(text, caret).spans.any { span ->
            span.style in MarkerStyles && !span.content.isEmpty && caret in span.closingMarker
        }
    }

    /**
     * True when Backspace deleting the character before [caret] in [text] (the text before the deletion) should also
     * delete the one after it: the two are an empty pair.
     */
    fun deletesPair(text: String, caret: Int): Boolean {
        val opener = text.getOrNull(caret - 1) ?: return false
        val closer = Closers[opener] ?: return false
        if (text.getOrNull(caret - 2) == '\\') return false
        return text.getOrNull(caret) == closer
    }
}
