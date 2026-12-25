package io.hiki.core.markdown

import io.hiki.core.lang.inlineFormulaClose
import io.hiki.core.model.PageId
import io.hiki.core.model.isValidUuid

/** Half-open range `[start, end)` of character offsets. */
data class TextRange(val start: Int, val end: Int) {
    init {
        require(start in 0..end) { "Invalid range [$start, $end)" }
    }

    val length: Int get() = end - start
    val isEmpty: Boolean get() = start == end

    operator fun contains(offset: Int): Boolean = offset in start until end

    companion object {
        val Empty = TextRange(0, 0)
    }
}

enum class InlineStyle {
    Bold, Italic, Strikethrough, Code, PageLink,

    /** An inline formula `{= code }` (docs/databases.md D9): [InlineSpan.content] is its code; shown as a chip. */
    Formula,

    /** Inline math `$…$` (LaTeX, Pandoc rules, see [InlineParser]): [InlineSpan.content] is the LaTeX source. */
    Math,

    /**
     * An @mention `[@Name](hiki:user/<uuid>)` (docs/comments.md §6): [InlineSpan.content] is the stored label ("@Name"),
     * [InlineSpan.mentionTarget] the person. Atomic like a formula: the editor draws a chip over the whole raw text.
     */
    Mention,

    /**
     * A date chip `[label](hiki:date/<date>…)` (docs/scheduler.md §2.2): [InlineSpan.content] is the stored label,
     * [InlineSpan.dateTarget] the target after `hiki:date/` ([io.hiki.core.reminders.DateLink]). Atomic like a mention.
     */
    Date,

    /**
     * A file chip `[name](hiki:file/<id>)` (docs/files.md §3): [InlineSpan.content] is the stored name, a snapshot,
     * [InlineSpan.fileTarget] the file. Atomic like a mention. (`![…](hiki:file/…)` is an image, not a chip.)
     */
    File,
}

/**
 * One formatted span. [raw] includes the markers, [content] excludes them.
 * For [InlineStyle.PageLink], [content] is the stored label, [linkTarget] the target page and [customLabel] whether the
 * label is custom text (`[Text](hiki:page/<id> "custom")`, shown as written) rather than a title snapshot (shown as the
 * target's current title); docs/links.md §1.
 * For [InlineStyle.Formula], the markers are `{=` and `}` and [content] is the code as written (spaces included).
 * For [InlineStyle.Math], the markers are the two `$` and [content] is the LaTeX source.
 */
data class InlineSpan(
    val style: InlineStyle,
    val raw: TextRange,
    val content: TextRange,
    val linkTarget: PageId? = null,
    val customLabel: Boolean = false,
    /** The person an [InlineStyle.Mention] names. */
    val mentionTarget: io.hiki.core.access.UserId? = null,
    /** An [InlineStyle.Date]'s target after `hiki:date/` (parse it with [io.hiki.core.reminders.DateLink.parse]). */
    val dateTarget: String? = null,
    /** The file an [InlineStyle.File] names. */
    val fileTarget: io.hiki.core.files.FileId? = null,
) {
    val openingMarker: TextRange get() = TextRange(raw.start, content.start)
    val closingMarker: TextRange get() = TextRange(content.end, raw.end)
}

data class ParsedBlock(
    val text: String,
    val kind: BlockKind,
    /** The block prefix (`# `, `  - `, the opening fence line, …), empty for paragraphs. See [BlockSyntax]. */
    val prefix: TextRange,
    /** Spans ordered by [InlineSpan.raw] start; outer spans come before nested ones. */
    val spans: List<InlineSpan>,
    /** Offsets of backslashes that escape the following character. */
    val escapes: List<Int>,
    /** The block-level syntax (kind, list indentation, checkbox state, code fences). */
    val syntax: BlockSyntax = BlockSyntax.of(text),
    /** The closing fence of a code or math block (with the line break before it); empty at the end otherwise. */
    val suffix: TextRange = TextRange(text.length, text.length),
)

/**
 * Parser for the inline Markdown subset of a block (see PROTOTYPE.md §4.2); block-level syntax is [BlockSyntax].
 *
 * Formatting is derived from the text only. Unclosed markers stay literal.
 * Code spans, page links and inline formulas are opaque: markers inside them are ignored. Of overlapping opaque
 * spans the one that starts first wins (`` `{= x }` `` is code; `{= "`" }` is a formula). An inline formula (D9) is
 * `{=`, code the language tokenises up to the `}` that closes it ([inlineFormulaClose]), so text literals and blocks
 * inside may hold braces; code that is blank or never closed leaves `{=` as text, and `\{=` is always text.
 *
 * Inline math `$…$` follows Pandoc's `tex_math_dollars`: the opening `$` is not followed by whitespace, the closing `$`
 * is not preceded by whitespace nor followed by a digit, and the LaTeX between is not empty ("costs $5 and $10" stays
 * text). A `$` next to another `$` neither opens nor closes (`$$` is display math, a block of its own: [BlockKind.MathBlock]),
 * `\$` is a literal dollar, and inside the math a backslash pair is skipped (`$a\$b$` is one span). Math is opaque
 * like code: no markers or escapes inside, and of overlapping opaque spans the one that starts first wins. With the
 * caret, whitespace just typed at it does not stop a `$` from opening or closing, as for emphasis runs ([parse]).
 */
object InlineParser {
    private const val ESCAPABLE = "\\*_~`[]()#->+.{$"

    /** The opening marker of an inline formula (D9). */
    const val FORMULA_OPEN = "{="

    /** Failed `{=` or `$` searches per parse before the rest stay text (each scans to the end: F3, 2026-11-28). */
    private const val MAX_FAILED_SEARCHES = 64

    /** The closing marker of an inline formula. */
    const val FORMULA_CLOSE = "}"
    /** The marker on both sides of inline math. */
    const val MATH_MARKER = '$'
    private const val LINK_TARGET_PREFIX = "(hiki:page/"
    private const val MENTION_TARGET_PREFIX = "(hiki:user/"
    private const val DATE_TARGET_PREFIX = "(hiki:date/"
    private const val FILE_TARGET_PREFIX = "(" + io.hiki.core.files.HikiFileUrl.PREFIX

    /**
     * Parses [text]. [caret] (the active field's collapsed caret, else null) keeps a run being typed formatted
     * (docs/editor.md §1, "Typing at the edge of a run"): whitespace that ends at the caret does not stop the delimiter
     * run right after it from closing (`*foo |*`), nor the run right before it from opening (`* |foo*`). Only the editor's
     * rendering and typing aids pass it; the stored Markdown and everything else is read without it.
     */
    fun parse(text: String, caret: Int? = null): ParsedBlock {
        val syntax = BlockSyntax.of(text)
        val kind = syntax.kind
        val prefixEnd = syntax.prefixEnd
        if (kind.isFenced || kind == BlockKind.Divider || kind.isAtomic) {
            // Code and math are literal and a divider has no content: no inline formatting. A table's cells are
            // parsed one by one by its UI.
            return ParsedBlock(text, kind, syntax.prefix, emptyList(), emptyList(), syntax, syntax.suffix)
        }
        val spans = ArrayList<InlineSpan>()
        val escapes = ArrayList<Int>()
        val delimiterRuns = ArrayList<DelimiterRun>()
        var formulaFailures = 0
        var mathFailures = 0
        var mathFailedFrom = -1

        var index = prefixEnd
        while (index < text.length) {
            val character = text[index]
            when {
                character == '\\' && index + 1 < text.length && text[index + 1] in ESCAPABLE -> {
                    escapes.add(index)
                    index += 2
                }
                character == '`' -> {
                    val closing = text.indexOf('`', startIndex = index + 1)
                    if (closing > index + 1) {
                        spans.add(InlineSpan(InlineStyle.Code, TextRange(index, closing + 1), TextRange(index + 1, closing)))
                        index = closing + 1
                    } else {
                        index++
                    }
                }
                character == '{' && text.startsWith(FORMULA_OPEN, index) -> {
                    val formula = if (formulaFailures < MAX_FAILED_SEARCHES) parseFormula(text, index) else null
                    if (formula != null) {
                        spans.add(formula)
                        index = formula.raw.end
                    } else {
                        formulaFailures++
                        index++
                    }
                }
                character == MATH_MARKER -> {
                    // Each failed search scans to the end of the text, so many unpaired `$` were quadratic (security
                    // review 2026-11-28 F3). Without a backslash after a failed opener every later search fails too
                    // (it visits a subset of the same positions); with one, searching stops after a few failures.
                    val next = text.getOrNull(index + 1)
                    val searches = next != null && !next.isWhitespace() && next != MATH_MARKER
                    val hopeless = searches && (
                        mathFailures >= MAX_FAILED_SEARCHES || (mathFailedFrom >= 0 && text.indexOf('\\', mathFailedFrom) < 0)
                        )
                    val math = if (hopeless) null else parseMath(text, index, caret)
                    if (math != null) {
                        spans.add(math)
                        index = math.raw.end
                    } else {
                        if (searches && !hopeless) {
                            mathFailures++
                            if (mathFailedFrom < 0) mathFailedFrom = index
                        }
                        // A run of several `$` stays literal as a whole.
                        index++
                        while (index < text.length && text[index] == MATH_MARKER) index++
                    }
                }
                character == '[' -> {
                    val link = parsePageLink(text, index)
                    if (link != null) {
                        spans.add(link)
                        index = link.raw.end
                    } else {
                        index++
                    }
                }
                character == '*' || character == '_' || character == '~' -> {
                    var runEnd = index
                    while (runEnd < text.length && text[runEnd] == character) runEnd++
                    val runLength = runEnd - index
                    val qualifies = character != '~' || runLength == 2
                    if (qualifies) {
                        delimiterRuns.add(createRun(text, character, index, runLength, prefixEnd, caret))
                    }
                    index = runEnd
                }
                else -> index++
            }
        }

        spans.addAll(matchDelimiters(delimiterRuns))
        spans.sortWith(compareBy<InlineSpan> { it.raw.start }.thenByDescending { it.raw.end })
        return ParsedBlock(text, kind, TextRange(0, prefixEnd), spans, escapes, syntax)
    }

    fun blockKindOf(text: String): BlockKind = BlockSyntax.of(text).kind

    /**
     * Markdown for a link to [pageId] with the given [label]: a default link (the label is a title snapshot) or, with
     * [custom], `[label](hiki:page/<id> "custom")` (docs/links.md §1.3).
     */
    fun pageLink(label: String, pageId: PageId, custom: Boolean = false): String =
        "[${escapeLinkLabel(label)}](hiki:page/${pageId.value}${if (custom) CUSTOM_LABEL_TITLE else ""})"

    /** What follows the UUID of a custom page link, before `)`: exactly one space and the title `"custom"`. */
    const val CUSTOM_LABEL_TITLE = " \"custom\""

    fun escapeLinkLabel(label: String): String =
        buildString { label.forEach { character -> if (character in "[]\\") append('\\'); append(character) } }

    /** The inline formula `{= … }` starting at [open], or null if it is never closed or its code is blank. */
    private fun parseFormula(text: String, open: Int): InlineSpan? {
        val codeStart = open + FORMULA_OPEN.length
        val close = inlineFormulaClose(text, codeStart) ?: return null
        if (text.substring(codeStart, close).isBlank()) return null
        return InlineSpan(InlineStyle.Formula, raw = TextRange(open, close + FORMULA_CLOSE.length), content = TextRange(codeStart, close))
    }

    /**
     * The inline math `$…$` opening at [open] (Pandoc rules, see the class comment), or null. With [caret], whitespace
     * just typed at the caret is read as for emphasis runs ([createRun]): it does not stop the `$` before it from opening
     * (`$ |x$`) nor the `$` right after it from closing (`$x |$`), so the math stays while it is being typed.
     */
    private fun parseMath(text: String, open: Int, caret: Int?): InlineSpan? {
        val sourceStart = open + 1
        if (sourceStart >= text.length || text[sourceStart] == MATH_MARKER) return null
        if (text[sourceStart].isWhitespace() && (caret == null || !isTypedWhitespace(text, sourceStart, caret))) return null
        var index = sourceStart
        while (index < text.length) {
            val character = text[index]
            when {
                character == '\\' -> index += 2
                character != MATH_MARKER -> index++
                text.getOrNull(index + 1) == MATH_MARKER -> {
                    // A `$$` run inside neither closes nor ends the search.
                    while (index < text.length && text[index] == MATH_MARKER) index++
                }
                text.getOrNull(index + 1)?.isDigit() == true -> index++
                text[index - 1].isWhitespace() && !closesAtCaret(text, sourceStart, index, caret) -> index++
                else -> return InlineSpan(InlineStyle.Math, raw = TextRange(open, index + 1), content = TextRange(sourceStart, index))
            }
        }
        return null
    }

    private fun parsePageLink(text: String, openBracket: Int): InlineSpan? {
        var index = openBracket + 1
        while (index < text.length) {
            val character = text[index]
            when (character) {
                '\\' -> index += 2
                '[' -> return null
                ']' -> break
                else -> index++
            }
        }
        if (index >= text.length) return null
        val closeBracket = index
        if (text.startsWith(MENTION_TARGET_PREFIX, startIndex = closeBracket + 1)) return parseMention(text, openBracket, closeBracket)
        if (text.startsWith(DATE_TARGET_PREFIX, startIndex = closeBracket + 1)) return parseDate(text, openBracket, closeBracket)
        if (text.startsWith(FILE_TARGET_PREFIX, startIndex = closeBracket + 1)) return parseFile(text, openBracket, closeBracket)
        if (!text.startsWith(LINK_TARGET_PREFIX, startIndex = closeBracket + 1)) return null
        val targetStart = closeBracket + 1 + LINK_TARGET_PREFIX.length
        val closeParen = text.indexOf(')', startIndex = targetStart)
        if (closeParen < 0) return null
        var target = text.substring(targetStart, closeParen)
        // `[Text](hiki:page/<id> "custom")`: exactly this spelling; any other title leaves the text as it is.
        val custom = target.endsWith(CUSTOM_LABEL_TITLE)
        if (custom) target = target.removeSuffix(CUSTOM_LABEL_TITLE)
        if (!isValidUuid(target)) return null
        return InlineSpan(
            style = InlineStyle.PageLink,
            raw = TextRange(openBracket, closeParen + 1),
            content = TextRange(openBracket + 1, closeBracket),
            linkTarget = PageId(target),
            customLabel = custom,
        )
    }

    /** `[label](hiki:user/<uuid>)`, exactly: the UUID and `)` right after it (docs/comments.md §6). */
    private fun parseMention(text: String, openBracket: Int, closeBracket: Int): InlineSpan? {
        val targetStart = closeBracket + 1 + MENTION_TARGET_PREFIX.length
        val closeParen = targetStart + UUID_LENGTH
        if (closeParen >= text.length || text[closeParen] != ')') return null
        val target = text.substring(targetStart, closeParen)
        if (!isValidUuid(target) || closeBracket == openBracket + 1) return null
        return InlineSpan(
            style = InlineStyle.Mention,
            raw = TextRange(openBracket, closeParen + 1),
            content = TextRange(openBracket + 1, closeBracket),
            mentionTarget = io.hiki.core.access.UserId(target),
        )
    }

    /** `[label](hiki:date/<target>)`: a valid [io.hiki.core.reminders.DateLink] target and `)` right after it. */
    private fun parseDate(text: String, openBracket: Int, closeBracket: Int): InlineSpan? {
        val targetStart = closeBracket + 1 + DATE_TARGET_PREFIX.length
        var closeParen = targetStart
        while (closeParen < text.length && closeParen - targetStart <= MAX_DATE_TARGET && io.hiki.core.reminders.DateLink.isTargetChar(text[closeParen])) closeParen++
        if (closeParen >= text.length || text[closeParen] != ')' || closeBracket == openBracket + 1) return null
        val target = text.substring(targetStart, closeParen)
        if (io.hiki.core.reminders.DateLink.parse(target) == null) return null
        return InlineSpan(
            style = InlineStyle.Date,
            raw = TextRange(openBracket, closeParen + 1),
            content = TextRange(openBracket + 1, closeBracket),
            dateTarget = target,
        )
    }

    private const val MAX_DATE_TARGET = 200

    /** `[name](hiki:file/<id>)`, exactly; not after a `!`, which makes it an image. */
    private fun parseFile(text: String, openBracket: Int, closeBracket: Int): InlineSpan? {
        if (closeBracket == openBracket + 1 || text.getOrNull(openBracket - 1) == '!') return null
        val targetStart = closeBracket + 1 + FILE_TARGET_PREFIX.length
        val closeParen = targetStart + io.hiki.core.files.FileId.LENGTH
        if (text.getOrNull(closeParen) != ')') return null
        val fileId = io.hiki.core.files.FileId.parse(text.substring(targetStart, closeParen)) ?: return null
        return InlineSpan(
            style = InlineStyle.File,
            raw = TextRange(openBracket, closeParen + 1),
            content = TextRange(openBracket + 1, closeBracket),
            fileTarget = fileId,
        )
    }

    /**
     * Markdown for an @mention of [userId] labelled [displayName] (docs/comments.md §6): `[@Name](hiki:user/<id>)`.
     * The label is a snapshot; the editor shows the person's current name.
     */
    fun mention(displayName: String, userId: io.hiki.core.access.UserId): String =
        "[" + escapeLinkLabel("@" + displayName.removePrefix("@")) + "](hiki:user/" + userId.value + ")"

    private const val UUID_LENGTH = 36

    private class DelimiterRun(
        val character: Char,
        val start: Int,
        val length: Int,
        val canOpen: Boolean,
        val canClose: Boolean,
    )

    /** An opener on the stack; its unused characters are `[start, start + available)`. */
    private class Opener(val character: Char, val start: Int, var available: Int)

    private fun createRun(text: String, character: Char, start: Int, length: Int, prefixEnd: Int, caret: Int?): DelimiterRun {
        val before = if (start > prefixEnd) text[start - 1] else ' '
        val after = if (start + length < text.length) text[start + length] else ' '
        var canOpen = !after.isWhitespace() || (caret != null && isTypedWhitespace(text, start + length, caret))
        var canClose = !before.isWhitespace() || (caret == start && start > prefixEnd && isTypedWhitespace(text, beforeWhitespace(text, start, prefixEnd), caret))
        if (character == '_') {
            // Intraword underscores (snake_case) never format.
            canOpen = canOpen && !before.isLetterOrDigit()
            canClose = canClose && !after.isLetterOrDigit()
        }
        return DelimiterRun(character, start, length, canOpen, canClose)
    }

    /**
     * The whitespace that keeps a run formatted only because the caret is next to it ([parse] with `caret`), so the run
     * turns plain once the caret leaves: before a closing delimiter (`*foo |*`) or after an opening one (`* |foo*`).
     * Inline math alike (`$x |$`, `$ |x$`). Null when there is none. The editor shows it as a middle dot while the
     * block is edited (docs/editor.md §1).
     */
    fun breakingWhitespace(text: String, caret: Int?, parsed: ParsedBlock = parse(text, caret)): TextRange? {
        if (caret == null || caret <= 0 || caret > text.length || !text[caret - 1].isWhitespace()) return null
        val whitespace = TextRange(beforeWhitespace(text, caret, parsed.prefix.end), caret)
        if (whitespace.length == 0) return null
        val formatting = setOf(InlineStyle.Bold, InlineStyle.Italic, InlineStyle.Strikethrough, InlineStyle.Math)
        // Closing: the whitespace ends where the closer starts. Opening: it starts where the content starts.
        val touching = parsed.spans.filter { span ->
            span.style in formatting && (span.content.end == whitespace.end || span.content.start == whitespace.start)
        }
        if (touching.isEmpty()) return null
        val withoutCaret = parse(text).spans.toSet()
        return whitespace.takeIf { touching.any { it !in withoutCaret } }
    }

    /** Whether the `$` at [close], after whitespace, closes the math whose LaTeX starts at [sourceStart] only by [caret]. */
    private fun closesAtCaret(text: String, sourceStart: Int, close: Int, caret: Int?): Boolean {
        if (caret != close) return false
        val whitespaceStart = beforeWhitespace(text, close, sourceStart)
        return whitespaceStart > sourceStart && isTypedWhitespace(text, whitespaceStart, caret)
    }

    /** Whether `text[from, caret)` is non-empty whitespace on one line: just typed at the caret, as far as we can tell. */
    private fun isTypedWhitespace(text: String, from: Int, caret: Int): Boolean {
        if (caret <= from || caret > text.length) return false
        for (index in from until caret) if (!text[index].isWhitespace() || text[index] == '\n') return false
        return from > 0 && !text[from - 1].isWhitespace()
    }

    /** The start of the whitespace that ends at [end] (not before [prefixEnd]). */
    private fun beforeWhitespace(text: String, end: Int, prefixEnd: Int): Int {
        var index = end
        while (index > prefixEnd && text[index - 1].isWhitespace() && text[index - 1] != '\n') index--
        return index
    }

    private fun matchDelimiters(runs: List<DelimiterRun>): List<InlineSpan> {
        val spans = ArrayList<InlineSpan>()
        val openers = ArrayList<Opener>()
        for (run in runs) {
            var remaining = run.length
            var closeCursor = run.start
            if (run.canClose) {
                while (remaining > 0) {
                    val openerIndex = openers.indexOfLast { it.character == run.character && it.available > 0 }
                    if (openerIndex < 0) break
                    val opener = openers[openerIndex]
                    val used = when (run.character) {
                        '~' -> 2
                        '_' -> 1
                        else -> if (opener.available >= 2 && remaining >= 2) 2 else 1
                    }
                    val openerEnd = opener.start + opener.available
                    val style = when {
                        run.character == '~' -> InlineStyle.Strikethrough
                        used == 2 -> InlineStyle.Bold
                        else -> InlineStyle.Italic
                    }
                    spans.add(
                        InlineSpan(
                            style = style,
                            raw = TextRange(openerEnd - used, closeCursor + used),
                            content = TextRange(openerEnd, closeCursor),
                        ),
                    )
                    opener.available -= used
                    closeCursor += used
                    remaining -= used
                    // Openers between the matched pair can no longer be closed; they stay literal.
                    while (openers.size > openerIndex + 1) openers.removeAt(openers.size - 1)
                    if (opener.available == 0) openers.removeAt(openerIndex)
                }
            }
            if (run.canOpen && remaining > 0) {
                openers.add(Opener(run.character, closeCursor, remaining))
            }
        }
        return spans
    }
}
